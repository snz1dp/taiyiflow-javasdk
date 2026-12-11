# 审查报告：execute() 驱动任务在断连时回报假失败（Worker Disconnect False-Failure Review）

- 日期：2026-12-03
- 审查人：智能体（逐行核查 + 最小取证测试复现）
- 对照基准：本仓 HEAD；后端 `../taiyiflow-dev`（协议权威）；Electron `../taiyiflow-electron`（恢复策略参照）
- 性质：审查报告；**整改已于 2026-12-03 经用户确认实施完成**（见 §5.1 实施记录）。
- 关联文档：
  - `.github/prompts/review-taiyiflowJavaSdk-schedule-security-gap.prompt.md`（S-12 断连恢复策略差距——本报告是其在**任务回报正确性**维度的深化，S-12 只覆盖恢复轮次策略，未覆盖回报语义）
  - `.github/prompts/plan-taiyiflowJavaSdk-tool-suspend-approval.prompt.md`（G6「冻结不得误判 DONE」同源原则：传输态不得误判任务终态）

## 1. 结论（一句话）

**execute() 驱动的平台任务在流断连（无 close 事件的 EOF / 传输错误）落入 DISCONNECTED 时，`SessionExecution.run()` 循环立即抛异常并经 `TaskExecutor.completeFailure` 向平台回报 `failed` 终态——而平台 run 可能仍在服务端执行。这是与 G6（冻结误判 DONE）同类的「传输态误判任务终态」缺陷，方向相反（断连误判 FAILED）。**

已通过最小取证测试复现（临时测试已删除，非交付物）：

```
[PROBE] execute() threw: IllegalStateException: Agent session ended in state DISCONNECTED
```

复现条件：`RecoveryPolicy.MANUAL`（worker.yml 可配，测试夹具默认值）+ SSE 首帧后 EOF 无 close 事件。

## 2. 缺陷链路（逐行证据）

1. **断连入口**：`AgentSessionImpl.beginDisconnect`（AgentSessionImpl.java:1254-1291）
   - MANUAL 策略：`completionLatch.countDown()`，状态停在 DISCONNECTED，等待外部显式恢复触发。
   - AUTO 策略：提交 `recover()` 异步恢复。
2. **run() 循环误判**：`AgentSessionTaskHandler.SessionExecution.run()`（AgentSessionTaskHandler.java:337-389）
   - `session.await(200ms)` 因 latch 已 countDown 立即返回；
   - 继续态白名单（:371-374）只含 CONNECTING/STREAMING/TOOL_CALLING/PAUSING/RESUMING/RESTARTING，**不含 DISCONNECTED**；
   - 落入 `state != DONE` 分支（:381）→ 抛 `IllegalStateException("Agent session ended in state DISCONNECTED")`。
3. **假失败回报**：`TaskExecutor.executePrepared`（TaskExecutor.java:168-172）catch Exception → `completeFailure`（:482-501）→ `reporter.failure(task, message)` → 平台任务被标 `failed` 终态。
4. **恢复被终态锁死**：
   - `connection.ready` 后 `recoverDisconnectedSessions()`（AgentSessionTaskHandler.java:145-163）仍会 `session.resume()` 把会话恢复到 DONE——但任务已 FAILED（终态），`completeAdopted`/`flushUnknownReports` 均被 `isTerminal()` 挡住（TaskExecutor.java:385-393、:400-408），**成功结果永远无法回报**；
   - 平台侧重派同 taskId 也被 `prepare()` 的幂等挡住（TaskExecutor.java:63-68：终态且 version 不增则复用 FAILED 记录）。

## 3. 影响面分析

| 场景 | 是否受影响 | 说明 |
|------|-----------|------|
| MANUAL 策略 + execute() 驱动任务断连 | **是（必现）** | 取证测试已复现；worker.yml `recoveryPolicy: MANUAL` 是合法配置 |
| AUTO 策略 + 恢复窗口内断连 | **是（竞态）** | `beginDisconnect` 先 CAS 到 DISCONNECTED 再异步提交 recover()；run() 循环 200ms 轮询可在 recover() 把状态推进到 RESUMING 之前观察到 DISCONNECTED 并抛出。窗口小但存在，网络抖动+调度延迟下可触发 |
| AUTO + `isAutomaticRecoverySafe=false` | 否（语义正确） | 走 `failRecovery` → ERROR，失败是确定性的（未持久化工具结果不可安全恢复），回报 failed 合理 |
| 重启收养任务（watchAdoptedOutcome） | 否（已正确处理） | AgentSessionTaskHandler.java:428-436 明确把 DISCONNECTED 列入继续等待白名单，注释写明「stay pending for the recovery round rather than reporting a false failure」——**同一文件内两条路径语义不一致**，收养路径正确、execute() 路径错误 |
| WAITING/PAUSED 冻结 | 否（G6 已修） | run() 循环 :356-364 走 awaitResume，不回报终态 |
| 本地 detach（约束 8） | 否（已正确处理） | TaskDetachedException → REPORT_UNKNOWN，不回报 |

**后果**：平台任务面板显示失败，但服务端 run 继续执行并可能产生副作用（写文件、调工具）；结果与任务状态永久不一致；违反 AGENTS.md 约束「状态未知时不得重放/误判」与「任务进度、结果以平台为权威」的对账前提。

## 4. 与既有审查的关系

- **S-12**（schedule-security-gap 报告）指出恢复策略差距（单轮 vs Electron 十轮阶梯），但**未发现回报语义缺陷**——即使恢复策略对齐，只要 run() 循环在断连瞬间抛异常，任务已被误标 failed，后续恢复全部徒劳。本缺陷优先级应高于 S-12 的策略对齐。
- **G6/TS 系列**确立了「冻结态不得误判 DONE」；本缺陷是镜像问题「传输态不得误判 FAILED」，修复原则一致：**非确定性终态一律等待，确定性终态才回报**。
- `watchAdoptedOutcome` 的注释与白名单（:422-436）证明代码作者已在收养路径上意识到该原则，execute() 路径属遗漏。

## 5. 整改方向（**已于 2026-12-03 实施完成**，用户确认后按本节方向落地）

最小修复面：`AgentSessionTaskHandler.SessionExecution.run()` 循环。

1. **DISCONNECTED 列入等待分支**：与 watchAdoptedOutcome 对齐——DISCONNECTED 时不抛异常，等待恢复（connection.ready 触发的 recoverDisconnectedSessions、平台 resume 通知、或 AUTO 恢复线程）把状态推进；可复用 `control.awaitResume()` 的轮询模式或独立 wait。
2. **ERROR 需区分**：`failRecovery` 产生的 ERROR 是确定性失败（恢复耗尽/不可恢复/恢复不安全），应回报 failed（现状正确，保留）；但需确认 ERROR 只能由确定性路径产生（核查 `beginDisconnect` 的 `isNonRecoverable` 分支与 `failRecovery` 调用点，避免把可恢复传输错误直接置 ERROR）。
3. **等待需有出口**：
   - `control.cancelRequested` / `detached` 在等待中必须仍能生效（复用现有 monitor 通知机制）；
   - 与 S-10（timeout_seconds 预算）联动：若任务带超时预算，DISCONNECTED 等待计入预算，超时按 timeout 回报；无预算时依赖平台兜底回收（与 Electron 口径一致）。
4. **回归测试**：
   - 反证用例：MANUAL + EOF 断连 → execute() 不抛、任务不回报 failed；随后 connection.ready 恢复 → 正常回报 success（可扩展现有 `reconnectRoundResumesDisconnectedSessionsAndIsolatesFailures` 夹具，从 resumeAgentLoop 驱动改为 execute() 驱动）；
   - AUTO 竞态用例：断连后恢复线程延迟启动，run() 循环不得在窗口内抛异常；
   - 确定性失败用例：恢复耗尽 → ERROR → 仍回报 failed（保留现有语义）；
   - 取消/detach 在 DISCONNECTED 等待中生效。

### 5.1 实施记录（2026-12-03）

**代码改动**（仅 `taiyiflow-sdk-worker/.../AgentSessionTaskHandler.java`，core 零改动）：

1. `run()` 循环新增 DISCONNECTED 分支：调用 `control.awaitRecovery()` 后 `continue`，不抛异常、不回报终态。位置在 CANCELLED/INTERRUPTED 判定之后、继续态白名单之前，注释说明与 watchAdoptedOutcome 的语义对齐及 ERROR 确定性失败仍走失败分支。
2. `SessionControl` 新增 `awaitRecovery()`：monitor 轮询等待（200ms），条件 `valid && !detached && !cancelRequested && state == DISCONNECTED`；退出后 `detached` 抛 `TaskDetachedException`（REPORT_UNKNOWN），`cancelRequested` 由 run() 循环下一轮判定抛 `TaskCancelledException`，`invalidate` 退出等待后由循环继续观察状态。恢复不经 monitor 通知（recoverDisconnectedSessions / AUTO recover 直接驱动状态机），轮询兜底。
3. `isExecuting()` 纳入 DISCONNECTED：execute() 循环等待恢复期间任务仍 RUNNING，平台 resume 通知必须回 `already_running`，防止 `resumeAgentLoop` 替换 sessions 注册项造成孤儿执行（原实现 DISCONNECTED 不在 isExecuting 白名单，会走 canAdoptCheckpoint 分支替换注册项）。恢复统一由恢复轮驱动，与 Electron 口径一致。

**ERROR 确定性核查结论**（§5.2）：`failRecovery` 全部调用点均为确定性路径——非可恢复 close reason（认证/配额/Flow 不存在等）、`isNonRecoverable` HTTP 4xx、恢复轮次耗尽、AUTO 恢复不安全（未持久化工具结果）、resume 发现检查点失败、terminalStreamError。可恢复传输错误一律走 `beginDisconnect` → DISCONNECTED，不直接置 ERROR。现状正确，无需改动。

**S-10 联动**（§5.3）：timeout_seconds 客户端预算尚未实施（S-10 属 P1 执行侧批次），本次等待无本地超时，依赖平台兜底回收，与 Electron 无预算口径一致；S-10 实施时 DISCONNECTED 等待自然计入预算（同一 run() 循环内）。

**回归测试**（`AgentSessionTaskHandlerTest` +5，19→24 项）：

| 用例 | 覆盖 |
|------|------|
| `executeWaitsThroughDisconnectUntilRecoveryRoundCompletes` | 反证主用例：MANUAL + EOF → execute() 等待不回报；recoverDisconnectedSessions → resume 流 → 正常返回 `partrecovered` |
| `disconnectedExecuteAnswersResumeNotificationAlreadyRunning` | DISCONNECTED 期间平台 resume 通知回 already_running、不替换注册项、不额外探测检查点；恢复仍由恢复轮驱动 |
| `cancelReleasesExecuteWhileWaitingThroughDisconnect` | 等待中 cancel 生效 → TaskCancelledException，服务端 cancel 恰一次 |
| `detachReleasesExecuteWhileWaitingThroughDisconnect` | 等待中本地 detach 生效 → TaskDetachedException（REPORT_UNKNOWN，不回报终态） |
| `autoRecoveryExhaustionStillReportsDeterministicFailure` | AUTO 恢复耗尽（maxAttempts=1）→ ERROR → execute() 仍抛异常回报 failed，确定性失败语义保留 |

**反证验证**：临时将 DISCONNECTED 分支短路（`if (false && ...)`）还原缺陷后运行，4 个新用例全部失败（`execute() must wait through DISCONNECTED, not report failure` 等），确定性失败用例保持通过；恢复修复后 24/24 通过。AUTO 竞态窗口由等待分支结构性消除（DISCONNECTED 不再落入失败分支），无需依赖时序的竞态用例。

**验证**：`./mvnw test -pl taiyiflow-sdk-worker -am -Dtest=AgentSessionTaskHandlerTest -Dsurefire.failIfNoSpecifiedTests=false` 24/24 通过；全仓回归见 §5.2。

### 5.2 全仓回归

`./mvnw test` 全仓 8 模块 **959 tests，0 failures，0 errors，1 skipped（既有跳过项），BUILD SUCCESS**（2026-12-03，surefire 报告按本轮运行时间戳过滤统计；历史遗留的 DisconnectGapProbeTest 取证报告与 browser 真实 IT 报告不计入）。基线 954 → 959（+5 即本次新增用例）。

## 6. 取证记录

- 临时测试 `DisconnectGapProbeTest`（已删除）：HttpServer 模拟 SSE 首帧后 EOF；MANUAL 策略；`handler.execute(task)` 抛出 `IllegalStateException: Agent session ended in state DISCONNECTED`，与 §2 链路完全一致。
- 运行方式：`./mvnw test -pl taiyiflow-sdk-worker -am -Dtest=DisconnectGapProbeTest -Dsurefire.failIfNoSpecifiedTests=false`，EXIT=0（断言命中）。
- 既有测试盲区确认：`AgentSessionTaskHandlerTest` 全部断连相关用例（:460-521）走 `resumeAgentLoop` 驱动（无 run() 循环参与），execute() 驱动 + 断连组合无覆盖；全仓 grep「ended in state DISCONNECTED」无测试断言。

## 7. 顺带观察（非本缺陷，记录备查）

- `SchedulePlugin`（collaboration 模块）是纯本地定时器（scheduleAtFixedRate/scheduleOnce），与平台 schedule 派发链路（handleScheduleTaskDispatch → AgentSessionTaskHandler）是两套独立机制；其 `sendTaskResult(taskId, "completed")` 的字符串结果口径与平台 report 契约是否一致未在本轮核查，留待 S-11/S-13 批次一并核对。**已于 2026-12-11 核对关闭（非缺陷，零主代码改动）**：①`"completed"` 是 `task.result` 事件的 `result` 载荷（`sendTaskResult` → `payload.result = mapper.valueToTree(result)`），不是 status 字段，与平台终态集（success/failed/cancelled/timeout/offline）无口径冲突；②SchedulePlugin 全仓无生产接线（仅自身单测引用，DigitalWorker/starter/examples 均未装配），taskId 由调用方自带、不经平台 task.dispatch，属使用方自管本地定时器工具；③平台 schedule 真实回报链路走 `PlatformTaskReporter` → `sendScheduleStatus/Result/Error`（S-7/S-11/S-13 已收口），与本工具无交集。备查观察（不立项）：`scheduleOnce` 回报走 `sendTaskResult`（socket 为 null 时静默丢弃），与 `sendTaskStatus` 的 D-AI4-CANCEL 不可送达抛异常语义不一致——因无生产接线且 taskId 非平台任务，影响面为零；若未来将本工具接入平台任务回报，须改走 PlatformTaskReporter 补偿路径。
- `TaskExecutor.reconcile` 把平台 `offline/timeout` 映射为本地 FAILED（:419-421），与 PlatformTaskReporter 允许的终态集（success/failed/cancelled/timeout/offline）一致，无缺陷。