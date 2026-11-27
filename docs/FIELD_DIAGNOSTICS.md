# 真机离线诊断

用于平常使用时留存异常、进程退出和资源趋势。所有正式构建（普通 Debug、Release 与每日 APK）均已内置该功能，打开 App 后不会自动采集，需在“自动点击”页底部开启 **“记录离线诊断日志”** 开关（可随时关闭，开关状态持久化保存）。应用不上传记录、不需要电脑在场、不保持唤醒，也不会为了采集而启动点击任务。

1. 在“自动点击”页底部开启 **“记录离线诊断日志”** 开关。状态显示“正在记录离线诊断”时，`capture_start` 或 `capture_resume` 已写入手机私有文件；随时关闭开关则会停止新事件采样并刷出 `capture_stop`。
2. 像平常一样使用。如果出现异常，记一下手机时间、使用的是单点还是多点、是否已经按播放、当时使用的网络。保留现场，避免清数据或卸载。
3. 准备分析时直接接回电脑（需使用可调试的 Debug 或每日 APK 才能通过 `adb shell run-as` 读取；非调试 Release 包系统限制不支持 `run-as`）。接线和只读导出不会停止记录；如果异常后应用进不去，直接读取已有记录，优先保留现场。不需要继续收集时关闭页面开关即可停止采集。

“自动点击”页底部始终显示离线诊断开关与当前状态（“离线诊断已关闭” / “正在开启离线诊断…” / “正在记录离线诊断”）；只要手机私有目录中已留存日志文件，即便关闭开关，页面仍会显示已保留的文件份数、总用量和当前文件用量，并在只剩 1 份或达到 10 份时给出保留提示（页面只展示状态和容量文本，暂不提供导出或清空按钮）。

采集没有时长上限。开关保持开启时，进程下次启动自动续采，不会恢复旧点击任务，也不受日期或时钟回拨影响。诊断不让进程常驻，系统挂起或杀死进程时没有连续样本，不能据空白区间断定没有异常。应用被清数据或卸载时会丢失记录。

默认普通 Debug、Release 与每日 APK 均默认关闭开关；若用 `./scripts/build.ps1 -Action assemble -FieldDiagnostics` 构建专用 Debug 包，在尚未保存用户开关偏好前会默认开启，仍可通过页面开关手动关闭或重开。

## 记录内容与开销

- 服务连接、反馈中断、解绑、销毁、物理显示变化、熄屏及浮窗/标记附着和释放；状态字段包括服务身份、定时模式、任务阶段和窗口位掩码。
- 单点的启动、截止重算、准备、派发 API 返回、系统手势回调、超时及终态。多点只记录启动、终态、完成计数和活动时关闭，避免逐次点击采集。**系统手势回调不是目标页面接收证据。**
- 每分钟按来源汇总授时采纳、超时、其他失败、取消及采纳样本最大 RTT。跨汇总边界时计数与峰值可能分别落到相邻区间；RTT不表示校时误差。本地时间不联网。
- 每分钟采样 PSS、进程累计 CPU 时间、Java/原生堆、累计 GC 计数与阻塞 GC 时间；单个异步主线程探针记录排队时长，未回执不会累积请求。资源采样读取进程数据，PSS 与 CPU 分别采用 [Android Debug](https://developer.android.com/reference/android/os/Debug#getPss()) 和 [Process](https://developer.android.com/reference/android/os/Process#getElapsedCpuTime())。没有逐帧日志、截图、触点坐标、网址、响应内容或目标页面文本。
- 主/业务线程只提交保留事件的简短字段或增加计数。512项有界缓冲满后丢弃新记录并汇报计数；低优先级线程每约5秒批量写，尽量避开已知单点截止前500ms到后300ms。最多10份，每份500MiB，总上限约4.9GiB，按使用量增长，不预分配；写满后轮转并覆盖最旧一份。退出或被杀时还未写出的尾部可能丢失。异步设计和容量上限不等同于实机开销实测。

## 后续取证

手机重新连接并授权 USB 调试后，核实序列号；在仓库根目录运行：

```powershell
adb devices -l
python -B tools/profiling/field_diagnostics.py --serial SERIAL
```

脚本只读目标应用的滚动文件、包路径、进程退出历史、当下内存快照、最近的专用采集错误日志与设备时间，不触发点击或清日志。日志逐份直接传到电脑，再逐行汇总；结果存放在忽略目录 `.tools/field-diagnostics/`。关注 `journalLayoutChangedDuringExport`、序号和坏尾行：若读取期间发生轮转，保留这次副本，必要时另取一次。`activeMarkerSeen` 只表示保留过会话标记，不能单独证明进程仍在写。系统退出历史以设备保留和支持程度为准。进程与会话通过 UUID、PID 和进程开始 elapsed 区分；同一进程内用 elapsed 对齐，墙钟只辅助定位，重启或休眠不强行拼接时基。

TSV 无表头，列依次为 `schema, session, pid, processStartElapsedMs, sequence, eventElapsedMs, event, a, b, c, d, e, f`。字段约定：

| 事件 | 参数含义 |
| --- | --- |
| `capture_start` / `capture_resume` | 墙钟 epoch ms、uptime ms；第三个参数为预留字段，新版是0，初版记录过单调截止 ms |
| `resource` | PSS KiB、累计 CPU ms、Java 堆 KiB、累计阻塞 GC ms、原生堆 KiB、累计 GC 次数；运行时统计不可用为 -1 |
| `clock_anchor` | 墙钟 epoch ms、uptime ms、采样轮起点 elapsed ms |
| `main_probe` / `main_probe_pending` | 排队耗时或尚未回执的时长（uptime ms） |
| `sync_minute` | BuiltinTimeSource序号、采纳、超时、其他失败、取消、最大RTT ms |
| `timing` | 事件码与四个事件参数，见 [TimingObservation](../core/src/main/kotlin/com/ahao/clicker/core/TimingObservation.kt) 及其调用；以最终截止和实际派发边界区分迟到与回调 |
| `multi_start` / `multi_terminal` / `multi_closed` | 启动记录点数；后两者记录RunPhase序号及系统报告完成数 |
| `view_attached` / `view_detached` | 窗口实例哈希、窗口类型名称的Java字符串哈希；用于区分同一实例，解绑瞬间不表示最终窗口可见性 |
| 服务状态事件 | 服务实例哈希、TimedMode序号、RunPhase序号、窗口位掩码（1定时、2多点、4连接） |
| `queue_drop` | 本批队列容量不足丢弃数 |

分析应分别给出有样本的时段、资源趋势、异常/取消及证据缺口。遇到延迟可用单点截止与派发相关记录缩小范围；确认系统呈现、独立授时误差或真实目标收到点击，仍需[专门测量](PERFORMANCE_ANALYSIS_METHODS.md)。
