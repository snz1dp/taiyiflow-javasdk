# 工具挂起与外部审批对接计划（Tool Suspend / External Approval）

> 状态：**TS-A–TS-D 已完成（2026-11-30）；TS-E 示例已交付，真实验收 TS-1~TS-9 全部通过（TS-3/TS-7 于 2026-12-01 经网关 JWT 路由方案闭环；TS-9 服务账号真实通道于 2026-12-02 经本机融合网关 consumer 夹具闭环，8/8 PASS×2 轮）**。
> TS-E 进展（2026-11-30）：`ToolSuspendApproval` 示例与 TS-1~TS-9 验收 harness（/tmp/tyf_ts/TsVerify.java，经网关 BASE=http://localhost/taiyi/composer）已就绪。联调中发现并修复后端缺陷：`_astream_impl`/`_stream_impl` 在 tool_suspend 冻结后零 chunk 静默 break，被外层空 chunk 兜底误判为 "No generation chunks were returned" 整轮重试，导致同一工具二次派发撞活跃检查点抛 AgentLoopCheckpointConflictError。修复（taiyiflow-dev，已于 2026-12-01 前提交，commit 6da670bde5）：新增 `AgentLoopToolSuspendFrozenError` 非错误冻结信号（runtime.py），冻结命中改抛信号（openai_wrapper.py 同步/异步两处），processing/process.py 对称优雅收尾（不下发 error、保留正文），resume_wrapper_checkpoint 置 suspended 防误标 failed；新增单测 5 项，后端全量单测 3754 passed 回归通过。harness TS-1 断言已按后端契约修正（listResumable 只含 paused/ready，waiting 冻结证据改用会话 WAITING + waiting 调用 runId + TS-2a submit 返回的检查点 status/ready）。真实验收已于 2026-12-01/02 全部收口（TS-1~TS-9，含 TS-9 服务账号通道 2026-12-02 闭环）。
> TS-A 交付：`ToolSuspendPayload`/`SuspendMetadata`/`ApprovalRule` 协议模型、`ToolResult.suspend()` 工厂与 `buildPayload` 挂起输出（suspend 非空时省略 success/result/error_message）、挂起声明的补偿对账（waiting 记录证明声明已受理即关闭死信，绝不重放）、resume.tool_results 排除挂起声明；对照单测 42 项通过，全仓 754 项回归通过（1 项既有 skip）。
> 后端联动跟进（2026-12-01，taiyiflow-dev 9a77f158e6）：`finish_client_call_result` 对 cancelled 记录返回机器码 `tool_call_cancelled`，并把 message_id 校验挪到终态判定之后（终态记录的 message_id 可能已被悬空锚点收尾重绑）。SDK 对齐：① `ClientToolResultAdapter.classify` 对 400+`tool_call_cancelled` 与 `tool_call_paused` 同样 DELETE（直接丢弃不入队，对齐 Electron `TERMINAL_REJECT_CODES`）；② `ToolCallRecordClient.Record.cancelled()` + `PlatformResultReconciler` 将 cancelled 记录归入 DISCARD_PAUSED（对账丢弃不重放）；③ 新增 run/call 键兜底查询（`GET /run/tool-calls/{run}/{call}`，经 `SuspendedToolCallClient`）：message 维度查不到记录时按 run/call 查，仅 success/error/client_paused/cancelled/waiting/uncertain 等确定性状态才用于对账，其余保持 UNKNOWN 不重放——覆盖 message_id 重绑后原 message 查不到记录的场景；`reconcileDeadLetters`、`TaiyiAgent.reconcileDeadLetterCheckpoint`、`AgentSessionImpl.recoverStoredReport`、`CheckpointToolResultsAdapter.reconcile` 均已接入兜底。新增单测 3 项，全仓 810 项回归通过（1 项既有 skip）。`externalToolResults()` 的网关 JWT 要求不变（结果令牌分支仅作后端授权，传输层仍须过网关 jwtauth）。门面凭证缺口已闭环（2026-12-01）：新增 `Builder.externalCredential(Supplier)` 专用外部回填凭证（网关 JWT 或服务账号 Bearer），`externalToolResults()` 优先使用、未配置时回退 agent 自身凭证（直连后端开发形态不受影响）；SSO accessToken 不再被误用于网关 JWT 路由。TS-E 示例经 `TAIYIFLOW_EXTERNAL_JWT` 环境变量接入；TsVerify harness 的 `externalClient()` 改为每次现签网关 JWT（RS256/iss=gatewayadmin/5 分钟 TTL，sign_gw_jwt.py 用 cryptography 直签，无 pyjwt 依赖）。新增门面单测 2 项，全仓 812 项回归通过。
> 服务通道地址缺口闭环（2026-12-01）：网关双通道路由（BUILD.yaml：用户 SSO `/taiyi/composer/api`、服务 JWT `/taiyi/backend/api`，均 strip 到 `/api`）此前只有凭证分流（externalCredential）没有地址分流，`externalToolResults()` 仍复用 composer baseUrl，网关 JWT 发往 SSO 路由无法通过 jwtauth。新增 `ServiceEndpoints.resolveServiceBaseUrl`（尾段 `/taiyi/composer` → `/taiyi/backend` 精确替换；非网关地址原样复用；显式配置优先）+ `TaiyiAgent.Builder.serviceBaseUrl` / `getServiceBaseUrl()`，`externalToolResults()` 改用服务通道地址；`WorkerConfig.serviceBaseUrl`（worker.yml `service-base-url`，源兼容构造器保留）、`DigitalWorker.Builder.serviceBaseUrl` 透传、starter `taiyiflow.service-base-url` 两处装配透传、示例环境变量 `TAIYIFLOW_SERVICE_BASE_URL`。用户通道（对话流/会话/协同 WS/suspendedToolCalls）不受影响。新增单测：ServiceEndpointsTest 8 项 + ServiceBaseUrlTest 5 项（含本地 HttpServer 请求落点断言）+ WorkerConfigLoader 1 项 + starter 2 项。
> 目标：让 Java SDK 完整对接后端"工具调用返回挂起（SUSPEND）→ AgentLoop 冻结 → 外部系统/审批人回填 → 平台驱动恢复"机制，覆盖 TaiyiAgent 会话形态与 DigitalWorker 数字人形态。
> 协议权威来源：`../taiyiflow-dev` 后端代码（本文所有契约均已逐行核实，标注文件与行号）；文档可能过时，实施时以代码为准。
> 原则：零 Hook 开箱即用不回归；扩展走 Hook/SPI 不堆门面参数；凭证脱敏；状态未知不重放副作用；本地 mock 不能替代真实验收。

## 一、后端机制核实结论（2026-11-30 实测代码）

### 1.1 挂起声明（工具 → 平台）

- 客户端工具经 `POST /agents/client/call/result` 回传 `MCPClientCallResult.suspend`（`api/v1/schemas.py:4262`）；`suspend` 非空时 `success` 可省略。
- `ToolSuspendPayload`（`schemas.py:4220`，`extra="forbid"`）仅三字段：
  - `result: Any`——挂起摘要，dict 时可携带元数据键（见下）；
  - `response: str`——给人看的挂起说明；
  - `deadline: datetime`——可选截止时间，到期由服务端对账自动按失败回填。
- `result` 内元数据由 `services/mcp_tool/suspend.py::normalize_suspend_payload` 归一化（内置插件/客户端工具/服务端 MCP 三类生产者共用）：
  - `correlation_id`（≤128 字符，缺省服务端生成 uuid hex）——外部系统按关联键回填的钥匙；
  - `result_token`——工具提供方自带的回填密钥，**平台只保留 sha256，落库/事件/留痕前剥离**；
  - `approvers`（≤64 人，字符串/整数列表）——声明的审批人，同样剥离进独立列；
  - `approval`——会签规则 `{mode: any|all|quorum, min, reject_min}`，缺省 any（`reject_min=1`）；quorum 需 `1≤min≤审批人数`；
  - `notify`——仅布尔 `false` 表示静默，其余取值一律照常通知；
  - `deadline`——远程 MCP/内置插件只能经 result 传；客户端显式 `suspend.deadline` 优先。
- 客户端路径硬校验（400）：会签规则不合法、审批人数超限、载荷超限（result+response 序列化 >1,000,000 字节）；服务端 MCP 路径无同步拒绝通道，降级留痕。
- 工具记录状态机 `ToolCallStatus`（`services/database/models/mcp_tool/model.py:397`）：`pending → dispatching → waiting_result → waiting（明确挂起）/ uncertain（副作用可能已发生但结果未知）/ cancelled`。

### 1.2 冻结（AgentLoop → 检查点）

- `provider/openai/openai_runtime.py:2744 _freeze_tool_suspend_checkpoint`：本轮存在 `waiting_call_ids` 时冻结，`pause_reason="tool_suspend"`、`resume_stage="awaiting_tool_results"`。
- `services/agent_loop/runtime.py::freeze_wrapper_checkpoint`：`requires_user_resume=bool(pause_request_id)`——**tool_suspend 冻结无 pause_request_id，故 requires_user_resume=false**。
- `services/agent_loop/checkpoint.py:243`：`status = waiting`（有 waiting/uncertain 调用）；**与 user/network 冻结不同，tool_suspend 冻结不终结 pending/waiting 调用**（`checkpoint.py:197` 仅 user/network 走 `fail_agent_loop_tool_calls_on_freeze`），其余在途调用的迟到结果仍可正常回传。
- 流内事件 `agent_loop_checkpoint_created`（`checkpoint.py:83`）：data 含 `session_id/run_id/flow_id/checkpoint_id/checkpoint_status/pause_reason/requires_user_resume`，随后服务端 close 流。
- 通知：`_notify_tool_suspend_checkpoint → notify_suspended_tool_calls`（`tool_results.py:571`）发 `tool_approval` 通知；审批页深链按模板 `build_tool_approval_url`（`suspend.py`，`{run_id}/{call_id}` 占位）。
- 流内另有 `tool_call_status` 事件（`agent_loop/events.py:1352`，message 事件 `data.name="tool_call_status"`）：携带完整 `tool_call` 序列化（status、wait_reason、公开版 suspend_metadata、approval_tally）。

### 1.3 回填入口（三通道，`api/v1/endpoints.py` + `external_tool_results.py`）

| 通道 | 端点 | 鉴权 | 要点 |
|---|---|---|---|
| 用户/审批人直接回填 | `POST /run/sessions/{sid}/tool-results`（endpoints.py:475） | Bearer（api_key_security） | 请求体 `SuspendedToolResultSubmitRequest`（schemas.py:1552）：`submission_id`（幂等，≤64，同标识不同内容拒绝）、`run_id?`、`correlation_id?`、`tool_results[]`（每项 `call_id|correlation_id` 二选一、`run_id?`、`success?`、`result`、`error`；缺省 success 时提供了 error 即视为 false） |
| 多人会签投票 | `POST /run/tool-calls/{run_id}/{call_id}/decisions`（endpoints.py:528） | Bearer | `{decision: approve|reject, comment（驳回必填 ≤2000）, result（仅 any 模式通过时作为最终结果）}` → `{decision, outcome: pending|approved|rejected, tally, changed, ready}`；非 any 模式禁止直接回填，必须走投票 |
| 外部系统回填 | `POST /external/agent-loop/tool-results`（external_tool_results.py） | 二选一：`X-Taiyi-Result-Token` 头（常量 `utils/constants.py:382`，与挂起时 sha256 比对）；或服务账号 Bearer + 网关 `x-app-id`（`is_service_account` 且 app_code==username 且应用启用，只能处理本应用所属流程） | 请求体与用户通道完全一致；响应同 `SuspendedToolResultSubmitResponse` |

- 查询：`GET /run/tool-calls/waiting?limit&offset`（当前用户可处理的挂起调用，含 tally）；`GET /run/tool-calls/{run}/{call}`（详情，无权 403 `tool_call_forbidden`）。
- 回填响应 `SuspendedToolResultSubmitResponse`（schemas.py:1561）：`checkpoint_id/run_id/session_id/status/changed/ready/waiting_call_ids/uncertain_call_ids`。
- 错误统一 `{code, message}`（`SuspendedToolResultError.status_code`）。

### 1.4 恢复与超时

- 全部 waiting 收齐 → 检查点 `ready` → `schedule_agent_loop_ready_notification`（checkpoint.py:297）→ 协同 WS `agent_loop.resume_requested`（能力 `agent_loop.resume.v1`，`client/protocol.py:14`），终端 ack `agent_loop.resume_notification_ack`。
- `GET /run/checkpoints/resumable` 只返回 `paused/ready`（`agent_loop/crud.py:105`）——**waiting 检查点不在其中**，挂起期间发现待办须走 `tool-calls/waiting`；ready 后恢复链路与既有 user-pause 恢复完全一致。
- deadline 到期：`reconcile_suspended_tool_call_deadlines`（tool_results.py:487）服务端自动按失败回填，客户端无需自建超时回填。

## 二、SDK 现状与差距清单（2026-11-30 实测代码）

| # | 差距 | 现状证据 | 严重度 |
|---|---|---|---|
| G1 | **tool_suspend 冻结被误判为正常完成（DONE）** | `StreamEvent.isUserPauseCheckpoint()`（StreamEvent.java:118）只认 `requires_user_resume=true` 或 `pause_reason=user`；tool_suspend 两者皆否 → `handleStreamClose` 走 `completeDone` | **高（行为缺陷）** |
| G2 | 无法声明挂起 | `ToolResult`（envelope/ToolResult.java）仅 success/result/error；`ToolResultReporter.buildPayload`（:91）无 suspend 字段 | 高 |
| G3 | 无 WAITING 会话状态 | `SessionState` 枚举无 WAITING；`pauseForUser/finalizeUserPause`（AgentSessionImpl.java:1431/1449）一律 PAUSED 且 `toolCancellation.cancel()`——tool_suspend 场景**不得取消其余在途工具**（后端保留 pending/waiting） | 高 |
| G4 | 无挂起调用查询/回填/投票/外部令牌客户端 | transport/rest/ 下无对应类；`ExecutionController.listResumable` 只覆盖 paused/ready | 中 |
| G5 | 无 `tool_call_status` 事件解析与 Hook 观察面 | StreamEvent 无 helper；StreamHook 无挂起回调 | 中 |
| G6 | Worker 把挂起冻结当 DONE 提前回报任务成功 | `AgentSessionTaskHandler.SessionExecution`（:273）仅处理 PAUSED；DONE 即返回结果 → 任务 success | **高（G1 的下游放大）** |
| G7 | 恢复链路已就绪但缺 waiting 期对账 | CollaborationPlugin 已支持 `agent_loop.resume.v1`/`resume_requested`/ack（:48/643/319）；`resumeAgentLoop`（AgentSessionTaskHandler.java:155）按 checkpointId+version 匹配 listResumable——ready 后可用；重启后 waiting 期任务需经 `tool-calls/waiting` 对账 | 中 |

## 三、对外能力设计（API 草案）

### Phase TS-A：协议模型与挂起声明（core）✅ 已完成（2026-11-30）

1. ✅ 新增 `envelope/ToolSuspendPayload`：`result(JsonNode)/response(String)/deadline`（OffsetDateTime 入参，ISO_OFFSET_DATE_TIME 字符串落线），`@JsonInclude(NON_NULL)` 与后端 `extra="forbid"` 对齐（只输出非空字段）；toString 对 result 整体脱敏。
2. ✅ `ToolResult` 增加 `suspend` 字段、`isSuspended()`（@JsonIgnore）与工厂 `ToolResult.suspend(toolCallId, ToolSuspendPayload)`（null 载荷拒绝）；`buildPayload` 在 suspend 非空时**完全省略 success/result/error_message**（与后端"忽略"语义对齐）。
3. ✅ 新增 `envelope/SuspendMetadata` 构建器（correlation_id≤128 / result_token / approvers≤64 去重 / approval / notify / deadline / 业务字段透传，保留键禁止 put 绕过）与 `ApprovalRule.any()/all(rejectMin)/quorum(min, rejectMin)`；result_token 仅入请求体，toString 一律 `<redacted>`。
4. ✅ `ToolResultReporter.buildPayload` 输出 suspend；`ToolExecutionHook.takeover` 与 `PluginManager.ToolHandler` 返回 suspend 结果自然生效（未改 Hook 签名）。
5. ✅ 补偿链路防重放：`ClientToolResultAdapter.reconcileDeadLetters` 对挂起声明走 `PlatformResultReconciler.suspendAccepted`（平台记录 waiting/uncertain/终态即证明声明已受理，关闭死信不重放；waiting_result/缺记录/查询失败保持死信）；`CheckpointToolResultsAdapter.prepare/direct` 排除 suspend 载荷，挂起声明绝不进入 resume.tool_results。
6. ✅ 对照单测：`ToolSuspendPayloadTest`（10）/`SuspendMetadataTest`（13）字段名、省略语义、元数据键、限额与后端逐一比对；`ToolResultReporterTest` 新增 4 项（挂起 POST 契约、deadline 序列化、invalid_suspend_payload/invalid_approval_rule 400 死信且错误码可判别）；`PlatformReconciliationTest` 新增 3 项（挂起死信对账、未知态保持、resume 排除）。
7. ✅ 回归：全仓 `./mvnw test` 754 项通过（1 项既有 skip），零 Hook 行为不变。
8. 实施备注：客户端路径超限（审批人>64、correlation_id>128）在构建器本地拒绝；载荷>1MB 由服务端 400 `invalid_suspend_payload` 拒绝并经死信分类透传（未做本地体积预检，避免与后端 ensure_ascii=False 估算口径不一致）。

### Phase TS-B：会话状态机与冻结识别（core）

1. `StreamEvent` 新增 `isToolSuspendCheckpoint()`（`name=agent_loop_checkpoint_created && pause_reason=tool_suspend`）与 `getCheckpointStatus()/getPauseReason()/getCheckpointId()`；`isUserPauseCheckpoint()` 语义不变。
2. `SessionState` 新增 `WAITING`（外部结果等待中，区别于 PAUSED 的"须用户显式 resume"）。
3. `handleStreamEvent`：识别 tool_suspend 检查点 → `finalizeToolSuspend()`：置 WAITING、**不 cancel 其余在途工具**、不 closeLocalResources 中仍需要的回传通道、countDown completionLatch、detachSession；`handleStreamClose` 对 WAITING 早退（与 PAUSED 同列）。 missed-event 兜底：close 时若 runContext 已记录 waiting 调用（经 tool_call_status）同样落 WAITING 而非 DONE。
4. `await()` 在 WAITING 返回（与 PAUSED 一致）；`chat()` 在 WAITING 拒绝；`resume(checkpoint)` 允许从 WAITING 进入 RESUMING（ready 后）。
5. `tool_call_status` 事件解析：新增 `envelope/ToolCallStatus`（status/wait_reason/suspend_metadata 公开版/approval_tally），RunContext 记录 waiting_call_ids；`StreamHook` 增 default 方法 `onToolCallStatus(sessionId, ToolCallStatus)`（零 Hook 不回归）。
6. 断线恢复：WAITING 期间断线不触发 AUTO start 重放（状态未知不重放）；重连后按检查点对账，waiting 仍 waiting，ready 才 resume。
7. 单测：状态机迁移矩阵（STREAMING→WAITING→RESUMING→DONE）、在途工具不被取消、迟到结果仍可回传、missed-event 兜底、WAITING 下 chat 拒绝。

**TS-B 完成记录（2026-11-30）**：全仓 788 项单测通过（core 499 / plugins 101 / browser 16 / collaboration 42 / worker 87 / starter 30 / examples 13）。落地要点：
- `SessionState.WAITING` + `isFrozen()`（PAUSED/WAITING 共享冻结判定）；cancel/repeat/resume/interrupt/并发配额守卫全部改用 `isFrozen()`。
- `StreamEvent`：`isToolSuspendCheckpoint()/isToolCallStatus()/isAgentLoopWaiting()/getCheckpointStatus()/getPauseReason()/getCheckpointId()/getToolCallStatus()/getWaitingCallIds()/getUncertainCallIds()`，与后端 events.py/process.py 字符串逐一对照（StreamEventTest）。
- `envelope/ToolCallStatus`（含嵌套 `ApprovalTally`）：Jackson `@JsonNaming(SnakeCaseStrategy)` + `@JsonIgnoreProperties(ignoreUnknown)`，字段与 `serialize_agent_loop_tool_call`/`ApprovalTally.as_dict` 全量对照（ToolCallStatusTest）；`suspend_metadata` 为公开版（平台剥离 result_token_hash），toString 脱敏。
- `RunContext` 记录 waiting/uncertain 调用集合（tool_call_status 增量维护、agent_loop_waiting 全量替换、跨 run 事件忽略）；`StreamHook.onToolCallStatus` default 方法（零 Hook 不回归）。
- `finalizeToolSuspend()`：置 WAITING、**不取消在途工具**、`closeTransportOnly()`（只拆传输，不清事件队列/不取消事件循环——冻结与 close 之间到达的工具事件仍须执行回传）；事件循环在终止项处对冻结态 drain 剩余工具事件后退出。
- missed-event 兜底：server close 时若 runContext 有未决挂起调用 → WAITING 而非 DONE；`agent_loop_waiting` 事件同样落 WAITING。
- 断线恢复：waiting 检查点（status=waiting 或 waiting/uncertain 非空）不 resume 不重放，落 WAITING 等平台唤醒；`run_status=waiting` + 已观察挂起 → WAITING。后端 `list_resumable` 只列 paused/ready，waiting 检查点实际不可见，此分支为防御性兜底（AgentSessionRecoveryTest.autoReconnectHoldsWaitingCheckpointWithoutResume）。
- 工具执行期间流结束的兜底 `settleAfterStreamClose()`：TOOL_CALLING 残留时按 close 优先级落 PAUSED/WAITING/正常 close 处理。
- 新增 AgentSessionToolSuspendTest 11 项：冻结落 WAITING 非 DONE、missed-event 兜底、agent_loop_waiting、普通 close 仍 DONE（零回归）、挂起解除后 close 为 DONE、Hook 观察、并发配额占用、迟到 error 忽略、WAITING 可 cancel、在途工具存活且结果回传、冻结后 close 前到达的工具仍执行且保持 WAITING。
- Worker 侧 G6 最小闭环（TS-D 第 1/2 项提前落地，2026-11-30）：`SessionExecution` 循环 WAITING 与 PAUSED 同走 `control.awaitResume()`（200ms 轮询兜底），任务保持 RUNNING 不回报 success/failure；`isExecuting()` 纳入 WAITING；`resumeAgentLoop` 对 WAITING 会话不再回 already_running——平台 resume 通知正是其唤醒源，ready 检查点匹配后经 `resumeCheckpoint` 恢复（run 不匹配仍 ignored_stale，waiting 检查点不可见时 ignored_stale）；`SessionControl.cancel()` 对冻结态（PAUSED/WAITING）也发起远端 cancel（isActive 不含冻结态，此前冻结任务的 cancel 只置标志不解除远端 run）。新增 AgentSessionTaskHandlerTest 2 项：冻结保持任务执行至平台 resume 后正常完成（workingresumed）、WAITING 期 stale resume 回 ignored_stale 且任务 cancel 以 TaskCancelledException 结束。`WorkerHook.onTaskWaiting`、重启对账（TS-D 第 3/4 项）已于 TS-D 批次补齐（见 TS-D 完成记录）。
- 回归口径修正：全仓 `./mvnw test` **787 项通过（1 项既有 skip）**，各模块合计 collaboration 42 / core 499 / plugins 101 / browser 13 / worker 89 / starter 30 / examples 13（上文 788 为误记）。

### Phase TS-C：挂起调用管理与外部回填客户端（core transport/rest）

新增 `SuspendedToolCallClient`（Bearer 鉴权，复用 RestClient）：

```java
List<SuspendedToolCall> listWaiting(int limit, int offset);          // GET /run/tool-calls/waiting
SuspendedToolCall get(String runId, String callId);                  // GET /run/tool-calls/{run}/{call}
SubmitResult submitResults(String sessionId, SubmitRequest req);     // POST /run/sessions/{sid}/tool-results
DecisionResult castDecision(String runId, String callId,
                            Decision decision, String comment, JsonNode result); // POST .../decisions
```

新增 `ExternalToolResultClient`（外部系统形态，同一请求/响应模型）：

```java
SubmitResult submitWithResultToken(SubmitRequest req, String resultToken); // X-Taiyi-Result-Token 头
SubmitResult submitAsServiceAccount(SubmitRequest req);                    // 服务账号 Bearer（x-app-id 由网关注入）
```

- 模型：`SubmitRequest{submissionId, runId?, correlationId?, items[]}`、`SubmitItem{callId|correlationId, runId?, success?, result, error}`、`SubmitResult{checkpointId, runId, sessionId, status, changed, ready, waitingCallIds, uncertainCallIds}`、`DecisionResult{decision, outcome, tally, changed, ready}`——字段与 schemas.py:1541–1601 逐一对照。
- `submissionId` 幂等：SDK 不自动生成随机值重试（同标识不同内容会被拒）；调用方显式传入，重试复用同一标识。
- 错误映射：`{code,message}` → `SuspendedToolCallException(code, httpStatus)`；403 tool_call_forbidden、401 令牌无效等可判别。
- 安全：resultToken 不入日志/异常/workspace（沿用 safeError 脱敏链）；`SubmitItem` 构建器校验 call_id/correlation_id 二选一、success=false 时 error 必填。
- 门面暴露：`TaiyiAgent.suspendedToolCalls()` / `externalToolResults()`（与 executionControl() 同风格，不堆 Builder 参数）。

**TS-C 完成记录（2026-11-30）**：
- 后端契约逐行核实：schemas.py:1541–1601（SubmitRequest/Item/Response、SuspendedToolCallResponse、DecisionRequest/Response）、tool_results.py 序列化器与错误码全集（tool_call_not_found 404 / result_token_invalid 401 / tool_call_forbidden 403 / tool_results_required、run_id_required、call_id_required、run_id_mismatch 400 / tool_call_not_suspended、agent_loop_not_waiting、agent_loop_submit_rejected、suspend_correlation_ambiguous、approval_vote_required、approval_already_voted 409 / approval_invalid_decision、approval_reject_comment_required 400 / approval_not_approver 403）；external_tool_results.py 双通道鉴权（X-Taiyi-Result-Token sha256 比对 / 服务账号 Bearer + 网关 x-app-id，app_code==username 且应用启用）。
- 实现落位 `transport/rest`（与 ToolCallRecordClient 同包）：不可变 record 模型 `SuspendedToolCall` / `SubmitResult` / `DecisionResult`（from(JsonNode) 手工解析，tally 复用 ToolCallStatus.ApprovalTally 解析器）+ `SubmitRequest` / `SubmitItem`（toNode() 手工序列化，仅发已声明键；submissionId≤64、items 非空、callId/correlationId 二选一、success=false 必填 error，success 省略+error 时由平台推断失败，SDK 不改写）。
- `SuspendedToolCallClient`：listWaiting(limit 1..200/offset≥0 本地校验)、get（pathSegment 转义）、submitResults、castDecision（approve/reject 归一化、reject 必填 comment≤2000、result 仅 any-mode 通过时生效）。
- `ExternalToolResultClient`：独立构造（baseUrl + credentialSupplier + timeout）；resultToken 通道用无鉴权 RestClient + 每请求 `X-Taiyi-Result-Token` 头（不发 Authorization）；服务账号通道复用凭证 supplier，未配置凭证 fail-fast IllegalStateException。token 不入共享凭证链/日志/异常/workspace。
- `SuspendedToolCallException(code, httpStatus)`：仅携带机器可读 code 与状态码，**丢弃服务端 message 文本**（可能回显错误 token 等敏感值），消息为合成摘要。
- RestClient 扩展 `post(path, body, extraHeaders)` 重载：额外头仅作用于单请求，不进共享凭证 supplier。
- 对照单测 14 项全过（SuspendedToolCallClientTest 9 + ExternalToolResultClientTest 5）：wire 键逐一比对、分页 query、路径转义、幂等 changed=false、错误码判别与脱敏、本地校验先于网络、any-mode 无 tally 解析、token 通道无 Bearer、服务账号通道无 token 头。
- 全仓回归：`./mvnw test` **802 项通过（1 项既有 skip）**，各模块 collaboration 42 / core 514 / plugins 101 / browser 13 / worker 89 / starter 30 / examples 13（core 较 TS-B 的 499 新增 15 项：TS-C 对照测试 14 项 + 门面暴露 1 项）。

### Phase TS-D：DigitalWorker 集成（worker）

1. `SessionExecution` 循环增加 `WAITING` 分支：与 PAUSED 同样 `control.awaitResume()` 等待，但**任务保持 RUNNING，不回报 success/failure**；**不回报平台进度（D4 定案）**，等待事实仅经 `WorkerHook.onTaskWaiting` 本地观察。
2. `isExecuting()` 纳入 WAITING；`canAdoptCheckpoint()` 不变（WAITING 属执行中，resume 通知到达时经既有 `resumeAgentLoop` 链路恢复——ready 后 listResumable 可见，无需改造）。
3. 重启对账：`tasks.fetch_recent` 之外，对 RUNNING 任务关联会话补查 `tool-calls/waiting` 与检查点状态；waiting 则继续等待平台 resume 通知，**不得重放挂起声明或回填**（幂等由 submission_id 与平台状态保证）。
4. `WorkerHook` 增 default 观察方法 `onTaskWaiting(taskId, waitingCallIds)`（本地决策也须回报平台的约束不变：worker 侧若自行回填，必须走 TS-C 客户端形成平台审计）。
5. 审批默认走平台：worker 不内置本地审批 UI/决策逻辑；本地异步决策仅作为可选通道且必须经平台回填。

**TS-D 完成记录（2026-11-30）**：
- 第 1/2 项（G6 最小闭环）此前已落地（见 TS-B 完成记录）；本批补齐第 3/4 项与 D4 观察链收尾。
- `WorkerHook.onTaskWaiting(taskId, waitingCallIds)` default 方法 + `DigitalWorker` 装配 `agentSessionTaskHandler.onTaskWaiting` → `notifyHooks`；`SessionExecution.run` 循环内 WAITING 首次进入时通知一次（`waitingNotified` CAS，离开冻结态复位），观察者异常仅告警不断任务；D4：WAITING 期零 `TaskProgress.report` 调用（对照测试以抛断言的 progress 回调验证）。
- 重启对账（第 3 项）：`DigitalWorker.onTaskSnapshot` 对 `status=running` 的 agent-session 任务快照，在虚拟线程调用 `AgentSessionTaskHandler.adoptWaitingTask`——按 flowId+sessionId 门闩去重后只读探查 `GET /run/tool-calls/waiting`，命中则 `session.attachWaiting(runId, List.of())` 被动落 WAITING 并本地通知 `onTaskWaiting(taskId, callIds)`；不发起 chat/attach 流、不重放挂起声明或回填、不回报任务状态；探查失败仅告警留待下轮（fail-closed）。既有本地会话（sessions 已含 key）直接跳过。
- core 配套：`AgentSession.attachWaiting(runId, waitingCallIds)`（仅 IDLE 新会话可用）+ `RunContext.adoptWaitingRun`（仅本地无 run 身份时采纳平台确认的 runId）；被动冻结不开流、不注册 recovery task，`cancel()` 仍可达服务端，平台 resume 通知经既有 `resumeAgentLoop → resume(checkpoint)` 恢复。**注意**：worker 对账采纳时不回填 waitingCallIds 到 RunContext（快照可能过期，残留 id 会触发 resume 流 close 的 missed-event 冻结兜底把 DONE 误判为 WAITING）；waitingCallIds 仅用于本地 Hook 观察。
- 对照测试：AgentSessionTaskHandlerTest 新增 4 项（冻结期 Hook 单次通知且零平台进度、观察者异常不断任务、重启对账采纳 waiting 任务零重放且 resume 后 DONE、非 waiting 的 RUNNING 任务不触碰）；worker 模块 89→93。
- 全仓回归：`./mvnw test` **806 项通过（1 项既有 skip）**：collaboration 42 / core 514 / plugins 101 / browser 13 / worker 93 / starter 30 / examples 13。
- 审批默认走平台（第 5 项）：worker 未新增任何本地审批决策路径，本地回填只能经 TS-C 客户端（`suspendedToolCalls()` / `externalToolResults()`）形成平台审计——由既有架构保证，无新增代码。
- 真实平台 worker 挂起闭环（TS-7）仍属 TS-E 使用方联调范围。

### Phase TS-E：示例与真实验收

1. examples 新增 `ToolSuspendApproval`：takeover 返回 suspend（含 correlation_id + result_token + approvers + quorum）→ 会话 WAITING → 模拟外部系统 `ExternalToolResultClient.submitWithResultToken` 回填 → 平台 resume → 会话 DONE 全链路；另演示会签投票通道。
2. 真实平台验收（沿用 R4/R5 模式，独立验收报告）：
   - TS-1 挂起声明→冻结：检查点 status=waiting、pause_reason=tool_suspend，会话 WAITING 非 DONE；
   - TS-2 用户通道回填→ready→resume→DONE，结果进模型上下文；
   - TS-3 外部令牌通道：正确 token 成功、错误 token 401、token 不出现在任何日志；
   - TS-4 会签：all/quorum 模式下直接回填被拒、投票达标后 ready、reject 进入最终结果；
   - TS-5 deadline 到期服务端自动失败回填，会话恢复并收到失败 ToolMessage；
   - TS-6 幂等：同 submission_id 同内容重放 changed=false，异内容被拒；
   - TS-7 worker 场景：任务挂起期间不回报 success，平台 resume 后任务正常完成；重启对账不重放；
   - TS-8 在途工具：挂起冻结时其余在途调用不被取消，迟到结果正常归档；
   - TS-9 服务账号通道：真实网关 consumer（x-app-id 注入）正/负向矩阵 + 幂等 + resume 闭环（2026-12-02 已真实验收，见补记；不得以文档审查替代）。

**TS-E 真实验收记录（2026-11-30，harness=/tmp/tyf_ts/TsVerify.java，经网关 http://localhost/taiyi/composer，后端已含 start 路径挂起终态修复与空 chunk 重试防误伤修复）**：
- **PASS（7 组 9 项）**：TS-1 冻结（state=WAITING、callStatus=waiting、检查点 waiting/tool_suspend）；TS-2a/2b 用户通道回填→ready→resume→DONE 且 marker 进上下文；TS-4a all 会签（直接回填 409/approval_vote_required、投票 approved、DONE）；TS-4b quorum 会签（min=1 单票达标 approved）；TS-4c reject 终局（rejected、失败上下文）；TS-5 deadline 服务端自动失败回填（callStatus=error、cpReady、失败 ToolMessage）；TS-6 幂等（重放 changed=false、异内容 409/agent_loop_submit_rejected）；TS-8 在途工具（冻结期 12s 慢工具存活、迟到结果归档 success、resume 后进上下文）；TS-9 服务账号通道部分验收（无凭证 fail-fast 通过；真实通道需网关注入 x-app-id，**待网关环境联调**）。
- **待网关环境联调（2 组，已于 2026-12-01 经 JWT 路由方案闭环，见下方补记）**：TS-3 外部令牌通道、TS-7 worker 挂起闭环（含重启对账）。阻塞根因已定位：本机长沙慧码至一AI服务融合网关 ingress 的 ssoauth 插件对 `/taiyi/composer/api` 路由强制登录（anonymous=false），匿名+`X-Taiyi-Result-Token` 请求在网关层被 401「请登录后重试」拦截，未达后端；后端直连 7860 验证匿名+结果令牌通道本身可达（错误 token 正确进入 result_token_invalid 分支）。SDK 侧 `ExternalToolResultClient` 令牌通道按 D3 定案不发 Authorization（正确行为，不改）；需网关为 `/api/v1/external/agent-loop/tool-results` 配置匿名豁免路由（用户自行处理网关配置，处理后重跑 ts3/ts7 组）。
- 验收环境注意：网关 Bearer 令牌时效短（约数分钟），长验收组需刷新令牌分段执行；TS-4b 首跑 FAIL 系 harness 参数误置（quorum(min=2) 仅 root 一票必然 pending），修正为 quorum(min=1, rejectMin=1) 后 PASS，后端 decide_outcome 语义无误。
- 结论：TS-E 用户通道/会签/超时/幂等/在途工具链路真实验收通过；TS-3/TS-7/TS-9 真实通道维持「待网关环境联调」标注，不得视为已完成。

**TS-3/TS-7 真实验收补记（2026-12-01，网关 JWT 路由方案，harness=/tmp/tyf_ts/TsVerify.java）**：
- 通道方案变更：不再等待匿名豁免路由；外部回填改走后端 BUILD.yaml 注册的网关 JWT 路由 `http://localhost/taiyi/backend`（jwtauth，RS256 iss=gatewayadmin，本机长沙慧码至一AI服务融合网关管理员私钥 `.snz1dp/credentials/gateway_admin_key.pem`（gitignore 排除，不提交）现签 5 分钟 JWT），`ExternalToolResultClient` 令牌通道仍按 D3 不发 Authorization、结果令牌走 `X-Taiyi-Result-Token`。门面新增 `Builder.externalCredential(Supplier)` 承载该独立凭证（b6eb836）。
- **TS-3 PASS**：stripped=true（result_token 不出现在任何公开视图）、错误 token 401/result_token_invalid、正确 token ready=true、resume 后 DONE、marker 进上下文、全文无 token 泄漏。
- **TS-7 PASS（a/b/c 三项）**：7a 冻结期任务保持 running、onTaskWaiting 单次通知、不回报 success；7b worker1 冻结中停机→worker2 同 clientId 重启，只读对账收养 WAITING 会话零重放（任务仍 running、waiting 调用仍在）；7c 外部令牌回填 ready→平台 resume 通知唤醒 worker2→任务 success、result_payload 含 marker。
- 本轮修复的 SDK 缺陷（真实验收发现，均已补对照单测）：
  1. **stop() 误取消平台任务**：`DigitalWorker.stop()` 原走 `cancelAll("worker-stop")`，把冻结中的平台任务取消，违反约束 8。改为 drain 前 `TaskExecutor.detachAll()` 本地脱离（新增 `TaskControl.detach()`/`TaskDetachedException`），WAITING/PAUSED 用 `interrupt()` no-op 语义保持服务端冻结，平台任务保持 RUNNING 供重启收养；用户取消仍走 task.cancel 通道。
  2. **收养任务无终态回报（TS-7c）**：原 execute() 循环已随上一实例 detach  unwind，收养会话被平台 resume 驱动到 DONE 后无人回报。新增 `SessionExecution.watchAdoptedOutcome` 虚拟线程终态观察 + `TaskExecutor.completeAdopted`（幂等、绝不重执行）+ `DigitalWorker` 装配 onAdoptedTaskOutcome→onTaskFinish。
- harness 修正（非 SDK 缺陷）：任务创建需显式 `delivery_policy=fail_if_offline`（后端 local_default 只建记录不下发）；onTaskFinish 观察需过滤本地 detach 的 REPORT_UNKNOWN。
- 回归：worker 94（新增 adoptedTaskReportsTerminalSuccessAfterPlatformResume）、全仓 813 项通过（1 项既有 skip）。
- 结论：**TS-3/TS-7 真实验收通过**；TS-9 真实服务账号通道已于 2026-12-02 闭环（见下方补记）。

**TS-9 真实验收补记（2026-12-02，本机融合网关服务账号通道，harness=/tmp/tyf_ts/TsVerify.java ts9 组）**：
- 环境方案：不再等待独立 Dashserv 环境——本机慧码至一服务融合网关即 Dashserv 同构实现（后端 `dashserv_util.get_dashserv_consumer` 经 `gateway_dashserv_api_url` 查询网关 `/consumers/{code}`，jwtauth 校验 JWT 后注入 `x-app-id`=consumer username）。复用 Python SDK 联调 #15 已创建的 consumer 夹具（2026-12-01 经用户确认）：`tyfsvc`（app_code=taiyicomposer，与默认 Flow 归属匹配，正例）、`tyfsvc2`（app_code=test，异应用负例）、`gatewayadmin`（无 app_code 负例）；JWT 用本地网关管理员私钥现签（RS256，iss=各 consumer 凭证 key，5 分钟 TTL，sign_gw_jwt_iss.py）。
- harness 扩展：ts9 组从"仅 fail-fast 部分验收"扩为 8 项全链路——挂起声明**不带 result_token**（强制服务账号鉴权分支），经 `Builder.externalCredential` + `externalToolResults().submitAsServiceAccount`（无 X-Taiyi-Result-Token 头）回填。
- **PASS（8/8，两轮 r1/r2 均全过）**：9a 无凭证双通道 fail-fast（零网络）；9b 无 token 挂起冻结（WAITING + waiting 调用）；9c 异应用服务账号 403/tool_call_forbidden；9d 无 app_code 身份 401（服务账号或关联应用无效）；9e tyfsvc 服务账号回填 ready=true/changed=true；9f 同 submission_id 幂等重放 changed=false；9g 同 id 异内容 409/agent_loop_submit_rejected；9h resume→DONE、marker 进上下文、日志与上下文无凭证 key/JWT 泄漏（grep 复核 0 命中）。
- SDK 零改动：`ExternalToolResultClient.submitAsServiceAccount`、`Builder.externalCredential`、`ServiceEndpoints` 服务通道地址分流均按既有实现直接通过真实验收；本轮无新缺陷。
- 结论：**TS-9 真实验收通过，TS-1~TS-9 全部收口**；工具挂起与外部审批链路（用户通道/结果令牌通道/服务账号通道/会签/超时/幂等/在途工具/worker 重启对账）真实验收全部完成。

## 四、安全与约束红线

1. `result_token`/`persistentToken`/Bearer 一律不入普通 workspace、日志、异常文本；SuspendMetadata/ExternalToolResultClient 的 toString 与 safeError 全链脱敏。
2. 状态未知不重放：挂起声明与回填均不得在断线恢复时盲目重发；回填幂等只靠 submission_id + 平台对账。
3. 不绕过平台审计：本地决策必须经平台回填通道落地；SDK 不实现"本地直接恢复循环"。
4. 协议模型改动必须同步对照单测（envelope 字符串与后端逐一比对）；新增客户端补错误码映射测试。
5. 零 Hook 回归：不挂任何 Hook 时既有"发消息→收流式回复"与 user-pause 行为不变。

## 五、决策点（实施前定案）

| # | 决策 | 建议 | 状态 |
|---|---|---|---|
| D1 | WAITING 独立状态 vs 复用 PAUSED+原因字段 | **已定案（2026-11-30）：独立 WAITING**。依据：两种冻结在唤醒源（平台 ready 通知 vs 用户 resume）、在途工具处置（保留迟到结果 vs 取消）、可恢复性（waiting 不在 listResumable vs paused 可 resume）、worker 任务回报（RUNNING+进度 vs 等用户）四个维度全部不同；复用 PAUSED 会使 cancel/repeat/resume 等既有守卫的危险默认行为静默生效，且原因字段成为不受迁移纪律保护的隐形第二状态机。配套约定：①抽共享"冻结态"判定（PAUSED/WAITING 共用 await 返回、close 早退、isExecuting 集合）；②finalize 生命周期抽公共 helper，但工具取消/资源关闭严格分离；③枚举扩面对穷举 switch 使用方的影响写入变更说明 | **已定案** |
| D2 | SuspendMetadata 是否提供类型化构建器 | **已定案（2026-11-30）：提供类型化构建器 + JsonNode 透传，追认 TS-A 实现**。SuspendMetadata 六个元数据键类型化 setter（硬校验与后端 suspend.py 一致），ApprovalRule.any/all/quorum 静态工厂约束会签规则；from(JsonNode) 深拷贝透传非元数据键，put() 拒绝覆盖元数据键；toString 脱敏 result_token。后续可在 TS-C 补 all/quorum 至少一个审批人的前置校验（当前由后端 400 invalid_approval_rule 兜底） | **已定案** |
| D3 | ExternalToolResultClient 是否独立于 SuspendedToolCallClient | **已定案（2026-11-30）：独立客户端，共享 SubmitRequest/SubmitResult 模型；resultToken 按调用传入而非构造时持有**。依据：后端两族端点鉴权模型完全不同——用户通道 api_key_security Bearer + can_review 按用户校验；外部通道 POST /external/agent-loop/tool-results 二选一（X-Taiyi-Result-Token 头比对 sha256，或服务账号 Bearer + 网关 x-app-id 须等于账号 username）。result_token 是每次挂起的一次性密钥，不能进 RestClient 全局 auth supplier；外部回填方通常是另一进程，只需 submit 一个方法；脱敏责任集中单类便于 TS-3 审计。门面暴露 externalToolResults() | **已定案** |
| D4 | worker 挂起进度是否回报 TaskProgress | **已定案（2026-11-30）：不回报平台进度，仅 WorkerHook.onTaskWaiting 本地观察**（与原建议不同，用户选定）。任务保持 RUNNING、不回报 success/failure 的约束不变；WAITING 期间不调用 TaskProgress.report，平台侧任务展示与普通长任务无异（接受此代价）。理由：避免进度写放大与 status_payload 展示面的令牌/审批人泄露风险，观察需求由本地 Hook 满足。若未来平台需要展示等待态，另行提案扩展 | **已定案** |

## 六、实施顺序与依赖

```mermaid
graph LR
    A["TS-A 协议模型与挂起声明"] --> B["TS-B 状态机与冻结识别"]
    A --> C["TS-C 挂起管理与外部回填客户端"]
    B --> D["TS-D Worker 集成"]
    C --> D
    D --> E["TS-E 示例与真实验收"]
```

- TS-A/TS-B 为一批（core 行为缺陷修复优先，G1/G2/G3/G6 闭环）；TS-C 可与 TS-B 并行；TS-D 依赖 A+B+C；TS-E 最后。
- 每批完成先 `./mvnw test` 全量回归再推进；真实验收未通过前维持"真实验收待执行"标注。