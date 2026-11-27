"""Read a completed or live field capture without changing app or device settings."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import json
import re
import subprocess
import uuid

from overlay_diagnostics import ROOT, adb_path

PACKAGE = "com.ahao.clicker"
DEVICE_DIR = "no_backup/field-diagnostics"
LIMIT = 1024 * 1024
SEGMENT_LIMIT = 500 * LIMIT
JOURNALS = tuple(f"events.{index}.tsv" for index in range(9, 1, -1)) + ("events.previous.tsv", "events.tsv")
STREAM_TRAILER = re.compile(rb"\nAHAO_FIELD_STATUS=([0-9]{3})\n")
TRAILER_SIZE = len(b"\nAHAO_FIELD_STATUS=000\n")


def journal_lines(paths):
    for path in paths:
        with path.open("rb") as source:
            while line := source.readline(4096):
                if len(line) == 4096 and not line.endswith(b"\n"):
                    yield b""  # Oversized corrupt line: count once and skip the rest.
                    while line and not line.endswith(b"\n"):
                        line = source.readline(4096)
                else:
                    yield line


def inspect(lines):
    counts = Counter()
    invalid = valid = gaps = dropped = 0
    previous = tail = None
    sessions = set()
    for line in lines:
        parts = line.rstrip(b"\n").split(b"\t")
        if (not line.endswith(b"\n") or len(parts) != 13 or parts[0] != b"1"
                or not re.fullmatch(rb"[0-9a-f-]{36}", parts[1])
                or not re.fullmatch(rb"[a-z_]+", parts[6])):
            invalid += 1
            continue
        try:
            _pid, _start, sequence, _elapsed, *values = map(int, parts[2:6] + parts[7:])
        except ValueError:
            invalid += 1
            continue
        kind = parts[6].decode("ascii")
        session = parts[1].decode("ascii")
        counts[kind] += 1
        valid += 1
        key = (session, _pid, _start)
        if previous is not None and previous[0] == key and sequence != previous[1] + 1:
            gaps += 1
        previous = (key, sequence)
        sessions.add(session)
        if kind == "queue_drop":
            dropped += values[0]
        tail = kind
    return {"eventCounts": dict(counts), "validRecords": valid, "invalidRows": invalid,
            "sequenceDiscontinuities": gaps, "queueDropsReported": dropped,
            "seenSessions": sorted(sessions), "tailEvent": tail}


def collect(executable, serial, output):
    command = [executable, "-s", serial]

    def run(*args):
        return subprocess.run(command + list(args), capture_output=True, timeout=25)

    device = run("get-state")
    if device.returncode or device.stdout.strip() != b"device":
        raise ValueError("Selected device is not connected and authorized")
    output.mkdir(parents=True, exist_ok=False)
    summary = {"capturedAtUtc": datetime.now(timezone.utc).isoformat(), "files": {}, "missing": [], "errors": {}}

    def pull(name, *args, limit=LIMIT, optional=False):
        try:
            result = run(*args)
            if optional and result.returncode and b"No such file" in result.stderr:
                summary["missing"].append(name)
                return None
            if result.returncode or len(result.stdout) > limit:
                raise ValueError(result.stderr.decode(errors="replace").strip()[:500] or "Unavailable or larger than expected")
            (output / name).write_bytes(result.stdout)
            summary["files"][name] = len(result.stdout)
            return result.stdout
        except (ValueError, OSError, subprocess.TimeoutExpired) as error:
            summary["errors"][name] = str(error)
            return None

    def private_file(name, *, alias=None, optional=False):
        # shell -T returns the remote exit status and keeps stderr separate; exec-out may
        # return a diagnostic as stdout with status zero for a missing file.
        return pull(alias or name, "shell", "-T", "run-as", PACKAGE, "cat", f"{DEVICE_DIR}/{name}", optional=optional)

    def journal_catalog():
        try:
            result = run("shell", "-T", "run-as", PACKAGE, "stat", "-c", "%i:%n", *(f"{DEVICE_DIR}/{name}" for name in JOURNALS))
            return sorted(result.stdout.splitlines())
        except (OSError, subprocess.TimeoutExpired) as error:
            summary["errors"]["journal_catalog"] = str(error)
            return None

    def stream_journal(name):
        path = output / name
        partial = path.with_suffix(".tsv.partial")
        try:
            # exec-out preserves bytes on Windows. The trailer carries the remote exit
            # status that exec-out itself does not propagate.
            remote = f"head -c {SEGMENT_LIMIT + 1} {DEVICE_DIR}/{name}; printf '\\nAHAO_FIELD_STATUS=%03d\\n' \"$?\""
            with partial.open("xb") as sink:
                result = subprocess.run(command + ["exec-out", "run-as", PACKAGE, "sh", "-c", remote],
                                        stdout=sink, stderr=subprocess.PIPE, timeout=600)
            with partial.open("r+b") as sink:
                size = partial.stat().st_size - TRAILER_SIZE
                if result.returncode or size < 0:
                    raise ValueError(result.stderr.decode(errors="replace").strip()[:500] or "Incomplete streaming transfer")
                sink.seek(size)
                trailer = STREAM_TRAILER.fullmatch(sink.read(TRAILER_SIZE))
                if trailer is None:
                    raise ValueError("Missing remote transfer status")
                if int(trailer[1]):
                    sink.seek(0)
                    detail = result.stderr or sink.read(min(500, size))
                    if b"No such file" in detail and name != "events.tsv":
                        summary["missing"].append(name)
                        return None
                    raise ValueError(detail.decode(errors="replace").strip()[:500] or "Device read failed")
                if size > SEGMENT_LIMIT:
                    raise ValueError("Journal exceeds the segment limit")
                sink.truncate(size)
            partial.replace(path)
            summary["files"][name] = size
            return path
        except (ValueError, OSError, subprocess.TimeoutExpired) as error:
            summary["errors"][name] = str(error)
            return None
        finally:
            partial.unlink(missing_ok=True)

    active_before = private_file("active.tsv", alias="active-before.tsv", optional=True)
    before = journal_catalog()
    journals = [path for name in JOURNALS if (path := stream_journal(name)) is not None]
    after = journal_catalog()
    active_after = private_file("active.tsv", alias="active-after.tsv", optional=True)
    pull("exit-info.txt", "shell", "dumpsys", "activity", "exit-info", PACKAGE)
    pull("meminfo.txt", "shell", "dumpsys", "meminfo", PACKAGE)
    pull("capture-errors.log", "logcat", "-d", "-t", "200", "-s", "AhaoFieldDiag:W", "*:S")
    pull("apk-path.txt", "shell", "pm", "path", PACKAGE)
    pull("device-time.txt", "shell", "date", "+%s")
    summary.update(inspect(journal_lines(journals)))
    summary.update({"rotatedFilePresent": any(path.name != "events.tsv" for path in journals),
                    "journalLayoutChangedDuringExport": None if before is None or after is None else before != after,
                    "activeMarkerSeen": bool(active_before or active_after)})
    (output / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Verified device serial")
    parser.add_argument("--adb")
    args = parser.parse_args()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    path = ROOT / ".tools" / "field-diagnostics" / f"{stamp}-{uuid.uuid4().hex[:8]}"
    try:
        summary = collect(adb_path(args.adb), args.serial, path)
    except (ValueError, OSError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f"Capture export failed: {error}\n")
    print(f"{path}: {summary['validRecords']} valid records; {summary['invalidRows']} invalid rows")
    return 0 if summary["validRecords"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
