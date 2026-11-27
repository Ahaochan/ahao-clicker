import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from field_diagnostics import inspect, journal_lines


class FieldDiagnosticsTest(unittest.TestCase):
    def test_checks_records_and_ignores_partial_tail(self):
        prefix = b"1\t00000000-0000-0000-0000-000000000000\t123\t45\t"
        data = prefix + b"1\t1234\tcapture_start\t1\t2\t3\t0\t0\t0\n"
        data += prefix + b"2\t1235\tqueue_drop\t9\t0\t0\t0\t0\t0\n"
        data += prefix + b"3\t1236\tresource\t12\t"
        summary = inspect(iter(data.splitlines(keepends=True)))
        self.assertEqual({"capture_start": 1, "queue_drop": 1}, summary["eventCounts"])
        self.assertEqual(9, summary["queueDropsReported"])
        self.assertEqual(1, summary["invalidRows"])

    def test_streams_multiple_segments_and_skips_one_oversized_corrupt_line(self):
        prefix = b"1\t00000000-0000-0000-0000-000000000000\t123\t45\t"
        with TemporaryDirectory() as directory:
            prior = Path(directory) / "events.9.tsv"
            latest = Path(directory) / "events.tsv"
            prior.write_bytes(prefix + b"1\t1234\tcapture_start\t1\t2\t3\t0\t0\t0\n")
            latest.write_bytes(b"x" * (2 * 1024 * 1024) + b"\n" + prefix + b"3\t1235\tresource\t1\t2\t3\t4\t5\t6\n")
            summary = inspect(journal_lines([prior, latest]))
            self.assertEqual(2, summary["validRecords"])
            self.assertEqual(1, summary["invalidRows"])
            self.assertEqual(1, summary["sequenceDiscontinuities"])
            self.assertEqual("resource", summary["tailEvent"])
