# 执行控制、恢复与结果补传

## 执行控制 API

`AgentSession` 的控制方法分三类：

| 方法 | 通道 | 语义 |
|------|------|------|
| `pause()` | 服务端 REST | 请求暂停当前执行轮次（run），返回 `AgentLoopControlResult` |
| `cancel()` | 服务端 REST + 本地 | 服务端取消并关闭本地流资源 |
| `interrupt()` | 仅本地 | 本地中断，不调服务端控制 API |
| `attach()` | 服务端 | 重接仍在执行的原轮次，**不创建新执行** |
| `resume()` / `resume(checkpoint)` | 服务端 | 通过服务端检查点（checkpoint）恢复，**不创建新执行** |
| `retry()` | 新轮次 | 已持久化时续做，未持久化时重发原输入 |
| `repeat()` | 新轮次 | 复用原始输入、参数覆盖、文件与请求类型（input/tweaks/files/requestType） |

```java
session.pause();
session.resume();                 // 自动发现并恢复可续跑检查点；重接活跃 run 可改用 attach()
session.await();

session.retry();                  // 新轮次
session.await();
session.repeat();                 // 新轮次
session.await();
```

可恢复检查点查询：

```java
List<ResumableCheckpoint> checkpoints =
    agent.executionControl().listResumable(flowId, sessionId);
session.resume(checkpoints.get(0));
```

完整示例见 `PauseResumeExample`、`RetryRepeatExample`。

### 暂停/取消对在途工具的影响

- `pause()` 在服务端**受理成功后**才中止本地在途工具（与 Electron 一致：先设暂停意图、POST 受理后才 abort 本地流）；未完成调用由服务端在暂停检查点标记为取消，工具的中断信号被触发。
- `cancel()` 立即标记取消并中止在途工具，再走服务端取消与本地资源关闭。
- **迟到结果短路**：工具分发返回后再次校验轮次代次（generation）、取消标记与会话状态（PAUSING/PAUSED/CANCELLED/INTERRUPTED），命中即丢弃结果，不回传平台、不写发件箱。
- `resume()` / `attach()` / 自动恢复 / `restart` 启动新流时统一重置取消标记，恢复后的工具调用不受上一轮取消影响。

## 断线恢复策略

默认 `RecoveryPolicy.MANUAL`：断线后不自动动作，由调用者决定重接（attach）/恢复（resume）/重试（retry）。

设置 `.recoveryPolicy(RecoveryPolicy.AUTO)` 后，SDK 按退避策略依次对账并选择：

1. **重接（attach）**：原轮次仍在执行 → 重接；
2. **检查点恢复（checkpoint resume）**：存在可续跑检查点 → 恢复；
3. **自动启动（start）**：仅当确认原执行丢失，且不存在等待中/待处理/不确定（waiting/pending/uncertain）工具副作用时才允许。

状态未知或平台不可达时不会盲目重发。可调参数：

```java
.recoveryPolicy(RecoveryPolicy.AUTO)
.recoveryBackoff(Duration.ofSeconds(2), Duration.ofSeconds(60))  // 0 < min <= max
.recoveryMaxAttempts(8)                                           // > 0
.autoRestartOnExecutionLoss(true)
```

优先复用 session_id 并换新 run_id；原会话失效才新建会话。

> DigitalWorker 的恢复默认值与 TaiyiAgent 不同：worker 默认 `AUTO`，TaiyiAgent 默认 `MANUAL`。

### 恢复并行化、租约锁与建流超时

对照 Electron `agent-loop-recovery` 的客户端行为（无新协议字段）：

- **per-checkpoint 租约锁**：`ResumeLeaseRegistry` 以 `sessionId/checkpointId` 为键做进程内互斥（单实例容器下等价 Electron 的 Web Locks/localStorage 租约），默认租期 5min，原子获取、仅持有者可释放、过期可接管。三条检查点恢复路径（AUTO 对账恢复、`resume(checkpoint)`、`resume()` 自动发现）统一受保护；租约被占用时抛 `IllegalStateException`，不并发恢复同一检查点。
- **建流超时**：RESUMING 执行开流后 60s 内未收到首个流事件（对照 Electron `RESUME_STREAM_TIMEOUT_MS`），按可恢复错误进入断线退避重试；首个事件到达即解除。
- **重连恢复轮**：DigitalWorker 协同 WS 收到 `connection.ready` 时，**先补传发件箱（flushReports）再触发恢复轮**（`AgentSessionTaskHandler.recoverDisconnectedSessions`）：单飞（single-flight）防重入，为每个 DISCONNECTED 会话启动**独立阶梯驱动器**（S-12）——首轮立即探测，随后 1/2/5/10/20/30×4 秒阶梯共 10 轮；每轮续跑前只读探测检查点与会话执行状态，可用检查点即恢复，waiting 检查点不重放；探测失败不计轮。放弃仅本地 interrupt 收尾（回报 cancelled），绝不向平台发 cancel。重连与平台 resume 通知同属显式外部触发，**MANUAL 策略下同样生效**。
- 回调补偿队列口径：400 确定性拒绝不重试（转死信）、`tool_call_paused`（用户暂停冻结）直接丢弃；401/403/408/429/5xx 与网络错误按退避重试。与「状态未知不重放」约束联合生效，不放大副作用重放。

## 会话并发配额与 auto-loop 轮次

- **配额来源**：`TaiyiAgent.Builder.maxSessionConcurrency(int)` 显式配置优先；缺省跟随服务端 `/config` 的 `client_max_session_concurrency`（缺省 3，显式 0 保留）。`/config` 拉取失败时使用 `fallbackSessionConcurrency(int)` / `request.fallback-session-concurrency`：SDK 默认 -1 不限，生产建议显式配置 3 与 Electron 收紧语义对齐。`agent.getMaxSessionConcurrency()` 返回生效值。
- **拦截口径**：仅 `chat()` 新执行入口计数，状态为 CONNECTING/STREAMING/TOOL_CALLING/PAUSING/PAUSED/RESUMING/RESTARTING 的会话算执行中（DISCONNECTED 不算）；达到上限抛 `IllegalStateException("Maximum concurrent executing sessions reached: N")`。resume/attach/retry/repeat 与自动恢复不受配额限制。`0` 阻止一切新对话。
- **auto-loop 轮次回落**：请求显式开启 auto-loop 且未指定轮次时，回落服务端 `agent_auto_loop_max_rounds`；显式轮次或显式关闭始终优先。SDK 默认显式下发 `agent_auto_loop_enabled=false`（决策点 10）。
- **子任务并行度合并**：本地 `subtaskMaxParallelism`（默认 4）与服务端 `max_parallelism_subtask` 取小；服务端缺失用本地值，服务端为 0 时禁用 `run_subtask` 工具供应。`max_input_tokens` 为服务端权威，SDK 仅提供访问器，不下发。
- **同工作区占用警告**：同一 agent 多会话共享 workspace 并行执行时记非阻断 WARN（可能互相覆盖文件），不阻断发起；自动续跑/检查点恢复不提示。

### 虚拟线程 pinning 压测结论（2026-11-23）

在 Temurin JDK 25.0.3、`-Djdk.tracePinnedThreads=full` 下运行 `ToolExecutionSchedulerVirtualThreadBenchmarkTest`：512 路并发、20 轮共 10,240 次工具调用，`maxActive=512`，耗时 117.979ms，吞吐约 86,795 calls/s；未输出 pinned-thread 警告。`StdioMcpTest` 的 512 路响应关联测试同轮通过，亦无 pinned-thread 警告。JDK 25 已由 JEP 491 消除 `synchronized` 的载体线程 pinning，且调度器临界区只做内存状态变更，因此保留现有 `synchronized`，不做无数据支撑的锁重写。该结论不外推到 JDK 21–23；使用这些版本部署时应以相同系统属性复跑基准。

## 工具结果回传与补传发件箱（Outbox）

工具结果通过 REST `POST /api/v1/agents/client/call/result` 回传（首帧后服务端不再读 WS，禁止 WS 回传）。回传失败进入补偿发件箱（Outbox）：

### ReportOutbox

两种实现：

| 实现 | 持久性 | 用途 |
|------|--------|------|
| `InMemoryReportOutbox` | 进程内存（默认） | 进程退出后未确认记录丢失 |
| `FileReportOutbox(stateDir)` | 磁盘 | 重启后补传；每条记录一个 JSON 文件，原子替换，POSIX 0600 |

记录类型：`CLIENT_TOOL_RESULT`（单工具结果）与 `CHECKPOINT_TOOL_RESULTS`（检查点批量提交）。

默认容量限额 `ReportOutbox.Limits.DEFAULT`：

| 项 | 默认值 |
|----|--------|
| `maxEntries` | 1000 条 |
| `maxEntryBytes` | 1 MiB |
| `maxTotalBytes` | 16 MiB |
| `maxRetries` | 32（耗尽转死信（DEAD_LETTER）） |

语义要点：

- 同 id 重复写入：结果一致幂等返回；不一致旧条目转死信（`result-conflict`）并抛 `ReportConflictException`。
- 损坏/超限/身份不匹配文件移入隔离（quarantine）目录。
- 补传**只重放结果，不重新执行工具或任务**。
- 失败分类：客户端回调 400+`tool_call_paused` → 视为已终结直接丢弃；其余 4xx 确定性拒绝 → 死信不重试；401/403/408/429/5xx 与网络错误 → 退避重试（预算耗尽转死信）。检查点批量提交同口径（400 确定性拒绝转死信，瞬态错误重试）。
- 冲突或损坏通过告警通知（worker 侧为 `WorkerHook.onError("report-outbox", ...)`）。

### ToolResultReporter

```java
ToolResultReporter reporter = new ToolResultReporter(restClient);          // 3 次重试、500ms 初始退避
reporter.report(toolCall, toolResult);                                     // 失败抛 ToolResultReportException
reporter.reportPersisted(toolCall, toolResult);                            // 经发件箱（Outbox）持久化补偿
reporter.flush();                                                          // 触发补传
```

`TaiyiAgent.flushResumeReports()` 重放本 flow 持久化的检查点首帧提交（不执行工具）；`ToolRuntime.flushClientResults(restClient)` 补传未确认的客户端工具结果。

### 平台工具调用记录对账（ToolCallRecordClient）

补传/死信处理前先查平台权威记录，**只分类、绝不重放平台状态未知的结果**：

```java
ToolCallRecordClient records = agent.toolCallRecords();
ToolCallRecordClient.Page page = records.list(flowId, sessionId, messageId,
    ToolCallRecordClient.Query.defaults().withRunId(runId).withViaClient(true));
Map<String, ToolCallRecordClient.Record> byCallId =
    records.byCallId(flowId, sessionId, messageId, runId, true);
```

端点：`GET /api/v1/agents/flows/{flow}/sessions/{session}/messages/{message}/tool-calls`。`Record` 提供 `resultReceived()`（平台已收到终态结果）、`frozenPaused()`（暂停冻结）、`frozenOffline()`（离线冻结）。

`PlatformResultReconciler` 据此把发件箱条目分类为三种裁决（Verdict）：

| 裁决 | 条件 | 处理 |
|------|------|------|
| `RECEIVED` | 全部调用平台已有终态 success/error 记录 | 删除本地条目，不重放 |
| `DISCARD_PAUSED` | 全部调用已收到、暂停冻结（tool_call_paused）或已取消（cancelled） | 丢弃条目，不重放 |
| `UNKNOWN` | 记录缺失、非终态或查询失败 | 保留条目等待人工对账 |

死信（DEAD_LETTER）中的客户端结果由 `ToolResultReporter.reconcileDeadLetters()` 按同一口径清理；检查点批量提交的死信在 `flushResumeReports()` 时逐条对账。

补充口径（与后端 `finish_client_call_result` 对齐）：

- **cancelled 记录**：已取消 agent loop 的迟到回调被后端以 400 + 机器码 `tool_call_cancelled` 拒绝，SDK 与 `tool_call_paused` 同样直接丢弃不入队；对账时 cancelled 记录归入 `DISCARD_PAUSED`。
- **run/call 键兜底查询**：message 维度查不到记录时（取消后悬空锚点收尾可能重绑 message_id），按 `GET /run/tool-calls/{run}/{call}` 兜底；仅 success/error/client_paused/cancelled/waiting/uncertain 等**确定性状态**用于对账，其余保持 UNKNOWN 不重放。
- **挂起声明防重放**：`suspend` 载荷的死信经 `PlatformResultReconciler.suspendAccepted` 对账——平台记录 waiting/uncertain/终态即证明声明已受理，关闭死信绝不重发；waiting_result/缺记录/查询失败保持死信。挂起声明不进入 resume 的 `tool_results`。

## 工具挂起与外部审批回填（SUSPEND → WAITING → 回填 → 恢复）

工具经 `ToolResult.suspend(...)` 声明挂起（见 [hooks.md](hooks.md)）后，平台冻结检查点（`pause_reason=tool_suspend`、`status=waiting`），会话进入 `WAITING`。与用户暂停不同：**其余在途工具不被取消**，迟到结果正常回传；waiting 检查点**不在 `listResumable` 返回集**，挂起期间发现待办须走 `suspendedToolCalls().listWaiting()`。

### 回填三通道

| 通道 | 客户端 | 端点 | 鉴权 |
|------|--------|------|------|
| 用户/审批人直接回填 | `agent.suspendedToolCalls().submitResults(sessionId, req)` | `POST /run/sessions/{sid}/tool-results` | 用户 Bearer |
| 多人会签投票 | `agent.suspendedToolCalls().castDecision(runId, callId, "approve"/"reject", comment, result)` | `POST /run/tool-calls/{run}/{call}/decisions` | 用户 Bearer；非 any 模式**只能**走投票 |
| 外部系统回填 | `agent.externalToolResults().submitWithResultToken(req, token)` / `submitAsServiceAccount(req)` | `POST /external/agent-loop/tool-results` | `X-Taiyi-Result-Token` 头（平台比对 sha256）或服务账号 Bearer + 网关 x-app-id |

```java
// 外部系统按 correlation_id 回填；submission_id 是幂等键，重试必须复用同一标识
SubmitRequest request = new SubmitRequest("release-approval-001",
        List.of(SubmitItem.byCorrelationId(correlationId, true, finalResult, null)));
SubmitResult submitted = agent.externalToolResults().submitWithResultToken(request, resultToken);
if (submitted.ready()) {
    session.resume();   // TaiyiAgent 形态：检查点 ready 后恢复；DigitalWorker 由平台 resume 通知唤醒
}
```

- **幂等**：同 `submission_id` 同内容重放返回 `changed=false`；同标识异内容被拒（409 `agent_loop_submit_rejected`）。SDK 不自动生成随机标识重试。
- **会签**：`ApprovalRule.any()`（缺省，任一通过即终局）/ `all(rejectMin)` / `quorum(min, rejectMin)`；reject 必填 comment（≤2000）。投票达标后 ready，驳回进入最终失败结果。
- **deadline**：到期由服务端对账自动按失败回填，客户端无需自建超时。
- **恢复**：全部 waiting 收齐 → 检查点 ready → 平台经协同 WS 下发 `agent_loop.resume_requested`（DigitalWorker 自动处理）；TaiyiAgent 形态在 `submitted.ready()` 后 `session.resume()`。
- **安全**：result_token 为每次挂起的一次性密钥，按调用传入、不入日志/异常/workspace；`externalToolResults()` 请求发往服务通道地址 `serviceBaseUrl`（网关 JWT 路由），凭证用 `Builder.externalCredential`（见 [agent-and-session.md](agent-and-session.md)）。
- **错误判别**：`SuspendedToolCallException(code, httpStatus)` 携带机器码（`tool_call_not_found`/`result_token_invalid`/`tool_call_forbidden`/`approval_vote_required`/`approval_already_voted` 等），服务端 message 文本被丢弃防敏感值回显。
- **展示字段**：`SuspendedToolCall` 携带后端 `839f34b7ed` 新增的四个可空展示字段——`sessionTitle()`（会话标题）、`requesterUserId()`（发起人 id）、`requesterName()`（显示名，服务端回退链 display_name → username → userid）、`requesterKind()`（账号默认主体类型：人类账号 `desktop`、服务账号 `agentbot`）。`requesterKind` 为普通 String 不做枚举封闭（主体口径随后端演进）；旧后端缺字段时四者均为 null。

完整示例见 `ToolSuspendApproval`；worker 侧语义（任务保持 RUNNING、零平台进度、重启对账收养）见 [digital-worker.md](digital-worker.md)。

## 审批与恢复的关系

- `PermissionHook` 返回 ASK 后的等待裁决仅存进程内存：重接（attach）前补偿重报，恢复（resume）时随检查点提交，不写入本地权威结果库。
- 存在未确认工具副作用（waiting/pending/uncertain）时，AUTO 恢复不会自动启动新执行。
- 跨进程/跨实例恢复以平台任务、执行轮次/检查点（run/checkpoint）和已接收结果为权威；缺少关联或状态不明时保持 `REPORT_UNKNOWN` 等待人工处理。

## 平台驱动恢复（agent_loop.resume.v1）

除本地 AUTO 恢复外，平台可经协同 WS 下发 `agent_loop.resume_requested` 通知，驱动跨实例/重启后的恢复：

- `CollaborationPlugin.onResumeRequested(Consumer<ResumeRequest>)` 接收请求（notificationId/checkpointId/checkpointVersion 必填，另带 sessionId/runId/flowId/resumeStage/reason/expiresAt）；
- 处理方负责实际恢复，并调用 `sendResumeNotificationAck(notificationId, checkpointId, checkpointVersion, result)` 回执；result 与 Electron 语义一致：`accepted`（首个流事件确认后才回执）、`already_running`、`ignored_stale` / `ignored_expired` / `ignored_unsupported` / `ignored_stopped`；
- `DigitalWorker` 已内置该链路（`AgentSessionTaskHandler.resumeAgentLoop`），详见 [digital-worker.md](digital-worker.md)；通知的 REST 兜底见 [collaboration.md](collaboration.md)。

## 子任务取消契约

受控子任务（SubtaskOrchestrator）与平台任务执行（TaskExecutor）的取消遵循 Electron 同款契约：

- **发起方**：取消走 `POST /api/v1/agents/client/collaborations/{taskId}/cancel`，body 携带 `request_id`（可选 `expected_version`）。远程等待中的子任务**禁止发起方本地 PATCH 终态**——服务端受理取消时会幂等跳过，本地 PATCH 会造成状态错乱；只有本地执行的任务才允许执行方 PATCH 终态确认。
- **执行方确认**：收到取消后以 `PlatformTaskReporter.cancelled` 向平台确认。**通道为 REST 反馈优先**：`POST /api/v1/agents/client/collaborations/{taskId}/feedback`（`event=status`，fields 携带 `status=cancelled`、执行终端 `client_id/device_id`、`status_payload.cancel_request_id` 与 `expected_version`；后端与 WS `task.status` 共用校验并允许 cancelled，路径在 tyac- 白名单内）。后端 REST PATCH 的 status 枚举仍不含 cancelled（R5 缺陷修复 D-AI4-CANCEL：PATCH 会被 422 拒绝）。反馈接口不可用（非 2xx 或连接失败）、或受理后快照未变为 cancelled（后端对归属/目标终端不匹配的回报静默丢弃但仍答 accepted）时，回落协同 WS `task.status(status=cancelled)`。401 视为会话令牌失效而非接口不可用：先用持久化令牌重新换取会话令牌并重试一次，不回落 WS；换牌后仍 401 则抛出进入 `REPORT_UNKNOWN`。两条通道都不可用时抛异常进入 `REPORT_UNKNOWN`，`connection.ready` 后由 `flushUnknownReports()` 补传，不静默丢弃；平台快照已 cancelled 且 cancel_request_id 一致时幂等短路不重发。
- **竞态三查**（对照 Electron `_cancelRequests` 登记）：① 本地启动入口先查取消登记；② running 回报（REST）成功后、开流前再查——覆盖回报窗口内到达的取消；③ 执行成功后、success PATCH 前最后再查。TaskExecutor 维护 pending-cancel 登记（LRU 上限），"取消早于任务注册"也能命中；版本更旧的取消请求被丢弃。
- **创建窗口**：子任务 create REST 期间到达的取消，在创建返回后立即对平台任务发 POST cancel，本地不再启动执行。
- **轮询可中断**：等待终态的轮询线程在取消时被立即 interrupt 唤醒，不等轮询间隔耗尽；结果状态记为 `cancelled`。
- **detached 不入取消链**：`wait_for_completion=false` 的远端子任务创建后立即返回（`detached: true`），不登记进父执行取消链；父取消或 SDK 关闭不会取消其平台任务。本地任务恒等待终态，不受该参数影响。
- **流准备窗口**：会话级任务控制在注册回调时同步重放待定取消；chat 前无 run 可远程取消时仅置标记即可阻止启动，运行循环以 200ms 有界 await 轮询标记，取消可即时生效。

## 定时任务超时与取消契约（S-10 / SC 系列）

- **超时（S-10）**：schedule 任务按 `timeout_seconds`（缺省 300s）设客户端预算；到期仅 `interrupt()` 本地 run（**绝不 cancel 平台任务**——终态由 timeout 回报决定，镜像 stop() 不取消平台任务的修复口径），冻结（WAITING/PAUSED）中的 run 不中断；抛 `TaskTimeoutException` → TaskExecutor 以 `status=timeout` 回报并携带 `duration_ms`，本地状态记 `TaskExecutionState.TIMEOUT`。
- **取消下发（SC-C）**：平台经协同 WS `schedule_task.cancel` 下发（锚点 `run_record_id`）；`TaskExecutor.scheduleCancel` 命中运行中执行则中断 + 回报 `cancelled`，未命中进入 pendingCancels 待派发回放。
- **离线补投（SC-B2-SDK）**：`connection.ready` 后并列 `schedule_runs.fetch_recent`（偏移量分页），`schedule_runs.recent` 只含取消字段已持久化且未终态的记录；按 `cancel_request_id` 幂等去重。
- **终态回报通道**：schedule 终态（success/failed/cancelled/timeout）走协同 WS `task.status/task.result/task.error` 事件（`PlatformTaskReporter.ScheduleStatusSender` WS 优先，未接线回退 REST 向后兼容）；WS 封套可选携带 `duration_ms`/`cancel_request_id`，后端 `_record_schedule_task_feedback` 用 WS 连接 owner 校验归属 + 终态幂等丢弃。

## 会话状态机

`SessionState`：`IDLE → CONNECTING → STREAMING ⇄ TOOL_CALLING → DONE`，控制分支 `PAUSING → PAUSED → RESUMING`，工具挂起分支 `WAITING`（tool_suspend 冻结），异常分支 `DISCONNECTED / RESTARTING / CANCELLED / INTERRUPTED / ERROR`。

WAITING 与 PAUSED 同属冻结态但语义不同：WAITING 由工具 SUSPEND 声明触发，唤醒源是外部结果回填后平台的 resume 通知（waiting 检查点不在 `listResumable` 返回集，ready 后可见）；冻结期间其余在途工具不被取消，迟到结果正常回传；`cancel()` 对冻结态同样发起远端取消。worker 重启对账可经 `AgentSession.attachWaiting(runId, waitingCallIds)` 被动采纳平台确认的 waiting run（仅 IDLE 新会话、不开流不重放），详见 [digital-worker.md](digital-worker.md)。

流空闲看门狗：无工具执行时默认 1200s 空闲超时（`streamIdleTimeout`，0 禁用）；有工具执行时放宽到 `toolExecutionTimeout`（缺省自动推导 = 注册工具最大时长 + 60s，且不低于 31min），见 [agent-and-session.md](agent-and-session.md)。