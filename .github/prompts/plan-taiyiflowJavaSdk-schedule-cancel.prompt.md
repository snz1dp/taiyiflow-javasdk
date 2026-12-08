# Plan: 定时任务取消能力（cancel_request_id，SC 系列）

- 日期：2026-12-08
- 状态：**立项（方案已定案，待实施）**。本文是定时任务取消能力的唯一权威实施计划，后续进展只更新本文
- 上游关联：S 系列（schedule 安全对齐，`review-taiyiflowJavaSdk-schedule-security-gap.prompt.md`）遗留项「cancel_request_id 随『schedule 取消能力』整体立项」；D-AI4-CANCEL（协同任务取消终态走 WS）已收口，本计划复用其全部机制
- 影响模块：后端 `taiyiflow-dev`（主）、`taiyiflow-sdk-collaboration`、`taiyiflow-sdk-worker`；core/plugins/browser/starter 预期零改动
- 取证基线：后端 `feature/agent-loop-graceful-shutdown` 分支（2026-12-08 读取），SDK 工作区当前 HEAD

## 1. 目标

为 `ClientScheduleRunRecord`（定时任务执行记录）补齐与协同任务对齐的取消能力：

1. 用户/平台可对**执行中（running）或待派发（pending）**的定时任务发起取消，请求持久化（审计 + 幂等）。
2. 取消请求经协同 WS 实时下发执行 worker（`schedule_task.cancel` 事件），worker 中断执行并回报 `cancelled` 终态。
3. 已终态记录拒绝迟到取消/迟到回报（幂等保护，复用 `ClientScheduleRunStatus.is_final`）。
4. worker 离线时取消请求持久化，重连后补投执行（`tasks.recent` 携带 `cancel_requested_at` 语义）。
5. 取消语义、字段命名、幂等口径与协同任务 `ClientCollaborationTask.cancel_request_id` 完全对齐。

## 2. 非目标与不变量

- **不实现后端取消超时强制终态**（worker 无响应时由既有 stale 回收兜底，见 §6 D3）。
- 不实现批量取消（取消某 schedule 下所有活跃 run）——后续按需立项。
- 不改 `ClientScheduleRunStatus` 枚举（`cancelled` 已存在，仅补触发路径）。
- 不改协同任务取消链路（`request_task_cancellation` / `task.cancel` 事件零改动）。
- 不绕过归属校验：取消请求与回报均以 `owner_user_id` 校验（与 `_record_schedule_task_feedback` H6 修复同口径）。
- 不引入新的 REST 回报通道：取消终态回报复用协同 WS `task.status`（tyac- 凭证 REST 白名单限制，见 §3.3 根因②）。
- 取消不改变 schedule 定义（`ClientScheduleTask` 零改动）：取消的是单次 run，后续轮次照常触发。

## 3. 已核实现状（取证索引，2026-12-08）

### 3.1 后端（../taiyiflow-dev，分支 feature/agent-loop-graceful-shutdown）

- **模型**：`services/database/models/client_task/model.py:427` `ClientScheduleRunStatus` 已含 `cancelled = "cancelled"`（:437）；`non_final_statuses() = (pending, running)`（:440）；`is_final()` 对未知值保守判终态（:445）。`ClientScheduleRunRecord`（:450，表 `client_schedule_run_records`）**无** `cancel_request_id` / `cancel_requested_at` 字段。
- **对照模型**：`ClientCollaborationTask` 有 `cancel_requested_at`（:220）+ `cancel_request_id`（:225，max_length=64）；`ClientCollaborationTaskStatus` 终态集含 cancelled，`can_transition` 允许各非终态 → cancelled。
- **协同取消 CRUD 范式**：`crud.py:381` `request_client_collaboration_task_cancellation`——`with_for_update()` 行锁；终态幂等返回；`cancel_requested_at is not None` 幂等返回（只接受首个取消请求）；否则写入 `cancel_requested_at` + `cancel_request_id`（`request_id` 缺省 `uuid4()`）+ `version += 1`。
- **协同取消 service 范式**：`service.py:1287` `request_task_cancellation`——归属校验 → CRUD 持久化 → pending 且非 dispatching 直接终态 cancelled（`cancelled_before_dispatch`）→ 否则 `_dispatch_task_cancellation`（:1383，**不改变任务状态**，仅发 `task.cancel` 事件，本地连接优先、远端 presence 走 Redis 广播）。
- **协同取消 REST 范式**：`api/v1/agent_client.py:1416` `POST /client/collaborations/{task_id}/cancel`——`_get_owned_client_collaboration_task` 归属校验 → service → 404/409 语义。管理面 `client_collaboration_manager.py:185` 同构。
- **schedule 派发通道**：`service.py:1554` `dispatch_schedule_task(owner_user_id, target_client_id, target_device_id, event="schedule_task.dispatch", payload)`——本地连接直发，僵尸连接摘除降级，远端 presence 经 `_publish_dispatch_message` 广播（**event 字段随广播携带**，:1615 注释明确跨实例转发不丢事件类型）。取消下发可直接复用此方法（event 换 `schedule_task.cancel`）。
- **schedule 回报消费**：`service.py:3088` `_record_schedule_task_feedback`——归属校验（H6）→ 终态丢弃 → 事件映射 `task.ack→running / task.result→success / task.error→failed / task.status→{running,success,failed,timeout}`（**status_map 无 cancelled**，:3141）→ `update_fields` 白名单式写入 → `update_client_schedule_run_record`。`duration_ms` 消费口径：仅非负 int（排除 bool），非法静默忽略。
- **schedule 回报 CRUD**：`crud.py:1359` `update_client_schedule_run_record`——行锁 + `populate_existing=True`；**行锁内复查终态**（封住「读到非终态、加锁前被回收」竞态）；显式 kwargs 白名单（status/error_message/result_payload/started_at/finished_at/duration_ms/client_*/platform/execution_env/session_id/run_id），**无 cancel 字段**。
- **stale 回收**：`crud.py:1493` 起——非终态记录按「任务 timeout_seconds + 宽限」与 `timeout_minutes` 较大者计算回收阈值，超期标记 `status=timeout`；`non_final_statuses` 驱动。**该机制是取消后 worker 无响应时的天然兜底**（但取消请求已持久化，语义上应优先 cancelled——见 §6 D3）。
- **REST 面缺口**：`agent_client.py` schedule 路由（:690–:1142）无 cancel 端点；`client_schedule_manager.py` 管理面（:145–:610）无 cancel 端点；全仓 grep 确认 `services/schedule/` 目录（dispatcher/executor/factory/lock/router/service）无取消逻辑。

### 3.2 Java SDK（taiyiflow-javasdk）

- **协同取消已全链路具备**（D-AI4-CANCEL 收口）：`CollaborationPlugin` `task.cancel` 事件（:700）→ `handleTaskCancel`（:813，解析 `cancel_request_id`/`cancel_requested_at`）→ `DigitalWorker.cancel`（:769）→ `TaskExecutor.cancel`（:245，`pendingCancels` 注册表处理「取消先于派发到达」，version 防迟到，`cancelRequestId` 幂等比对）→ `completeCancellation`（:522，`pendingStatus="cancelled"` + `reporter.cancelled(task, cancelRequestId)`）→ `PlatformTaskReporter.cancelled`（:136，**schedule 分支已存在**：`reportSchedule(task, "cancelled", ...)` + `status_payload.cancel_request_id`）→ `reportSchedule`（:210，**WS 优先**：`scheduleStatusSender` 接线走 WS `task.status`，未接线回退 REST `schedules.report`）。
- **schedule 派发处理**：`CollaborationPlugin.handleScheduleTaskDispatch`（:837）——`schedule:` + `run_record_id` 去重 → `taskFromPayload(payload, "schedule")` → `submitTask` → `sendScheduleAck`。**无取消事件分支**。
- **WS 回报封套**：`sendScheduleEnvelope`（:538）——`{schedule_id, run_record_id, task_type:"schedule", status?, result?, error?, duration_ms?}`；`sendScheduleStatus(scheduleId, runRecordId, status, durationMs)`（:526）。**无 cancel_request_id 参数**。
- **schedule 任务执行**：`AgentSessionTaskHandler`——`schedule` 类型走 `scheduleChatRequest`（:204，消费 metadata.reasoning/model/request_mode）或 `runScheduleCommand`（:246，S-9 command 模式）；`TaskControl.cancelRequested` 预检（:651/:664，chat 前后双检）；`TaskCancelledException` → `TaskExecutor.completeCancellation`。
- **TaskDispatch 字段**：`scheduleId`（:1110）已有；`taskFromPayload`（:885）已解析 `schedule_id`。
- **缺口**：`CollaborationPlugin` 无 `schedule_task.cancel` 事件处理；`TaskExecutor` 取消注册表 key 为 `task:` + taskId（协同任务语义），schedule 任务以 `run_record_id` 为取消锚点，需适配；`sendScheduleEnvelope` 无 cancel_request_id 透传。

### 3.3 关键约束（S-7 验收已定案，不得违背）

- **根因①（派发匹配）**：后端 `_find_local_worker_connection(owner_user_id, target_client_id, target_device_id)` 按 owner_user_id + client_id 匹配连接；worker 协同连接注册的 owner 必须与 schedule 的 `owner_user_id`（创建者/调用者）一致，否则派发失败。**取消下发同样走此匹配**——owner 不一致时取消请求无法送达执行 worker。
- **根因②（回报白名单）**：tyac- 接入凭证调 `/agents/client/schedules/*` REST 必被 `PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 白名单 403（report 接口不在白名单）。**取消终态回报必须走协同 WS `task.status`**，REST 仅作未接线 WS 的回退。取消请求**下发**走 WS 不受此限制（WS 通道无该白名单）。
- **取消入口凭证**：取消 API 由人类账号（CurrentActiveUser）调用，与协同任务取消一致；tyac- 凭证不调用取消 REST（白名单外）。

## 4. 设计定案

- **D1（取消锚点）= A（推荐）**：以 `run_record_id` 为取消锚点（与派发/回报同锚点）。`cancel_request_id` 存于 `ClientScheduleRunRecord` 行上（与协同任务同字段名、同 max_length=64、缺省 `uuid4()`）。备选 B：以 schedule_id 为锚点取消整个 schedule——否决，取消语义应为单次 run，schedule 定义不动。
- **D2（取消下发事件）= A（推荐）**：新增 WS 事件 `schedule_task.cancel`，复用 `dispatch_schedule_task` 通道（本地连接直发 + 远端 presence 广播，event 字段随广播携带）。payload：`{schedule_id, run_record_id, cancel_request_id, cancel_requested_at, reason?}`。备选 B：复用协同 `task.cancel` 事件——否决，payload 结构（task_id/task_kind/version）与 schedule 语义不符，且后端消费入口不同。
- **D3（后端取消超时强制终态）= A（推荐，不做）**：取消请求持久化后，worker 无响应时由既有 stale 回收兜底（标记 timeout）。理由：强制 cancelled 需新增定时器/延迟任务，复杂度高于收益；且 stale 回收已按任务 timeout 配置计算阈值。**代价**：极端情况下记录终态为 timeout 而非 cancelled——可接受（取消意图已由 `cancel_requested_at` 持久化审计）。备选 B：取消后 N 秒无回报强制 cancelled——列入开放问题 O-2。
- **D4（pending 直接终态）= A（推荐）**：对齐协同任务 `cancelled_before_dispatch` 语义——记录仍为 `pending`（未派发）时，取消请求受理后**直接置终态 cancelled**，不等 worker；记录已 `running` 时仅持久化 + WS 下发，等 worker 回报。判定依据：`status == pending`。
- **D5（SDK 取消注册表适配）= A（推荐）**：`TaskExecutor` 新增 schedule 取消路径——`scheduleCancel` 入口以 `schedule:` + `run_record_id` 为 key 查 `pendingCancels`/活跃执行，复用 `cancelRequested`/`cancelRequestId`/`completeCancellation` 机制；`PlatformTaskReporter.cancelled` 的 schedule 分支已存在，透传 `cancel_request_id` 至 WS 封套。备选 B：复用 `task:` key——否决，schedule 任务 taskId 与 run_record_id 非同一锚点，混用会撞 key。
- **D6（回报字段）= A（推荐）**：`task.status` 回报 payload 增加可选 `cancel_request_id`；后端 `_record_schedule_task_feedback` 消费时写入记录行（与 `duration_ms` 同口径：非法值静默忽略）。`update_client_schedule_run_record` 增加 `cancel_request_id` 显式 kwargs（白名单式写入，**必须显式加字段否则静默丢弃**）。

## 5. 实施批次

### 批次 SC-A：后端模型与 CRUD（taiyiflow-dev）

涉及：`services/database/models/client_task/model.py`、`crud.py`、alembic 迁移。

1. `ClientScheduleRunRecord` 新增字段：`cancel_request_id: str | None`（max_length=64，nullable，对齐 `ClientCollaborationTask.cancel_request_id` :225）+ `cancel_requested_at: datetime | None`（对齐 :220）。
2. Alembic 迁移：`client_schedule_run_records` 加两列（nullable，无默认值，向后兼容）。
3. `crud.py` 新增 `request_client_schedule_run_cancellation(record_id, *, session, request_id=None)`——镜像 `request_client_collaboration_task_cancellation`（:381）：`with_for_update()` 行锁；终态幂等返回；`cancel_requested_at is not None` 幂等返回；否则写入 cancel 字段 + `updated_at`。**注意**：`ClientScheduleRunRecord` 无 version 字段，不做版本推进。
4. `update_client_schedule_run_record`（:1359）增加 `cancel_request_id: str | None = None` 显式 kwargs（白名单写入）。
5. 对照单测（`tests/unit/services/`，镜像 `test_client_schedule_run_report.py` 风格）：取消字段持久化、终态幂等、重复取消幂等、行锁内复查。

### 批次 SC-B：后端 service 与 REST（taiyiflow-dev）

涉及：`services/client/service.py`、`api/v1/agent_client.py`、`api/v1/schemas.py`。

1. `service.py` 新增 `request_schedule_run_cancellation(record_id, *, owner_user_id, request_id=None)`：
   - 归属校验（`record.owner_user_id != owner_user_id` → 拒绝，对齐 `_record_schedule_task_feedback` H6）。
   - 调 SC-A CRUD 持久化 cancel 字段。
   - **D4 分支**：记录仍 `pending` → 直接置终态 `cancelled`（`finished_at` + `error_message="任务已取消"`），不发 WS。
   - 记录 `running` → 调 `dispatch_schedule_task(owner_user_id=record.owner_user_id, target_client_id=record.client_id, target_device_id=record.device_id, event="schedule_task.cancel", payload={schedule_id, run_record_id, cancel_request_id, cancel_requested_at})`。
   - 下发失败（无连接/无 presence）不阻断：cancel 字段已持久化，worker 重连补投兜底（§6 D3）。
2. `api/v1/agent_client.py` 新增 `POST /client/schedules/runs/{run_record_id}/cancel`——镜像 `cancel_agent_client_collaboration`（:1416）：`_get_owned` 归属校验 → service → 404/409。`schemas.py` 新增 `ClientScheduleRunCancelRequest`（`request_id: str | None`）。
3. 管理面 `client_schedule_manager.py` 新增同构取消端点（对齐 `client_collaboration_manager.py:185`）。
4. `_record_schedule_task_feedback`（:3088）扩展：
   - `status_map` 增加 `"cancelled": ClientScheduleRunStatus.cancelled`。
   - 消费 `payload.cancel_request_id` 写入 `update_fields`（D6 口径：非空 str 才写）。
   - `cancelled` 终态同样写 `finished_at`（纳入现有终态分支）。
5. 单测（`tests/unit/services/test_client_schedule_run_report.py` 扩展）：cancelled 回报落库、cancel_request_id 消费、终态丢弃迟到回报、归属校验拒绝、pending 直接终态、running 下发 WS。

### 批次 SC-C：SDK 协同插件（taiyiflow-sdk-collaboration）

涉及：`CollaborationPlugin.java`。

1. 事件分发增加 `case "schedule_task.cancel" -> handleScheduleTaskCancel(payload)`（:700 附近）。
2. `handleScheduleTaskCancel`：解析 `schedule_id`/`run_record_id`/`cancel_request_id`/`cancel_requested_at` → 转发 `scheduleCancelHandler`（新增 `Consumer<ScheduleCancel>` 注册入口，镜像 `onTaskCancel` :183）。新增 `ScheduleCancel` 数据类（镜像 `TaskCancel` :1121）。
3. `sendScheduleEnvelope`（:538）增加可选 `cancelRequestId` 参数；`sendScheduleStatus` 增加带 `cancelRequestId` 的重载（D6）。
4. 单测：`schedule_task.cancel` 事件解析与转发、`sendScheduleStatus` 带 cancel_request_id 封套、未注册 handler 时告警不抛异常。

### 批次 SC-D：SDK worker 接线（taiyiflow-sdk-worker）

涉及：`DigitalWorker.java`、`TaskExecutor.java`、`PlatformTaskReporter.java`、`AgentSessionTaskHandler.java`（预期零改动）。

1. `DigitalWorker`：注册 `scheduleCancelHandler` → `taskExecutor.scheduleCancel(scheduleCancel)`（镜像 `onTaskCancel(this::cancel)` :341）。
2. `TaskExecutor`：新增 `scheduleCancel(ScheduleCancel)`——以 `schedule:` + `run_record_id` 为 key 查 `pendingCancels`/活跃执行（D5）；命中运行中执行 → `control.cancel()` 中断 + `completeCancellation`；未命中 → 存 `pendingCancels` 待派发时回放（镜像 `applyPendingCancel` :77）。`cancelRequestId` 幂等比对复用既有逻辑。
3. `PlatformTaskReporter.cancelled`（:136）schedule 分支：`reportSchedule` 前将 `cancel_request_id` 放入 report；`reportSchedule`（:210）WS 分支透传 `cancelRequestId` 至 `sendScheduleStatus` 新重载。
4. 终态回报：`completeCancellation` → `reporter.cancelled(task, cancelRequestId)` → schedule 分支 → WS `task.status(cancelled, cancel_request_id)`。REST 回退路径同步带 `status_payload.cancel_request_id`（既有 :139 已实现）。
5. 单测：`scheduleCancel` 命中/未命中/幂等、WS 封套含 cancel_request_id、REST 回退含 status_payload.cancel_request_id。

### 批次 SC-E：测试矩阵与真实验收

- 后端：`tests/unit/services/` 新增/扩展取消用例（SC-A/B 各项），conda 环境 `taiyiflow-dev` 运行（**不得用 base/miniforge3**，缺 croniter 且曾致 duration_ms 假失败）。
- SDK：`./mvnw test` 全仓回归（当前基线 1123+ tests），重点 `CollaborationPluginTest`/`TaskExecutorTest`/`PlatformTaskReporterTest`/`AgentSessionTaskHandlerTest`。
- 真实验收（依赖后端 SC-A/B 部署）：复用 S-7 双凭证夹具（/tmp/tyf_s7 模式）——账号 SSO 建 schedule → 派发 → worker 执行中 → 账号发起取消 REST → worker 收 `schedule_task.cancel` → 中断 → WS 回报 cancelled → 记录终态 cancelled + cancel_request_id 落库。断言：归属校验拒绝非 owner 取消、终态记录拒绝迟到取消、worker 离线时取消持久化 + 重连补投。
- 验收报告落 `.github/prompts/acceptance-taiyiflowJavaSdk-schedule-cancel.prompt.md`，AGENTS.md 登记。

## 6. 风险与开放问题

- **O-1 owner 匹配边界**：取消下发走 `_find_local_worker_connection(owner_user_id, ...)`，若 worker 连接 owner 与 schedule owner 不一致，取消无法送达（与派发同根因①）。取消请求仍持久化（审计不丢），但执行中断依赖补投。**待验证**：agentbot 主体（owner 与创建账号不一致）场景下取消行为是否符合预期。
- **O-2 取消超时强制终态**（D3 备选 B）：worker 崩溃/离线时记录停留在 running 直至 stale 回收标记 timeout。若产品要求取消后 N 秒强制 cancelled，需新增延迟任务机制——本期不做，列开放问题。
- **O-3 补投链路**：worker 离线时取消持久化，重连后 `tasks.recent` 补投需携带 `cancel_requested_at`（协同任务已有此语义 :870 `!task.hasNonNull("cancel_requested_at")`）。schedule 补投是否复用 `tasks.recent` 还是独立 `schedule_runs.recent`——**待后端确认**（C-1）。
- **O-4 cancel_request_id 与 duration_ms 的 WS 封套兼容**：旧后端不消费 `cancel_request_id` 字段（静默忽略），新后端消费——向后兼容，无破坏。
- **C-1 外部确认项**：schedule 取消补投通道（tasks.recent vs 独立事件）需后端团队确认；取消 API 是否需暴露给 tyac- 凭证（当前定案：否，白名单外，人类账号专用）。

## 7. 完成定义

- [ ] SC-A 模型 + 迁移 + CRUD 落地，取消字段持久化/幂等单测通过。
- [ ] SC-B service + REST + 回报消费落地，归属校验/终态丢弃/pending 直接终态单测通过。
- [ ] SC-C SDK 协同插件 `schedule_task.cancel` 事件处理 + WS 封套 cancel_request_id 落地，单测通过。
- [ ] SC-D SDK worker 接线（TaskExecutor scheduleCancel + PlatformTaskReporter 透传），单测通过。
- [ ] 全仓 `./mvnw test` BUILD SUCCESS，无既有语义回归（协同任务取消/S-7 WS 回报/D-AI4-CANCEL 用例全绿）。
- [ ] 真实验收：账号取消 → worker 中断 → cancelled 终态落库全链路 PASS。
- [ ] 本文更新实施状态、实际偏离与未闭环项；AGENTS.md 登记。

## 8. 实施记录（待填）

> 实施后逐批次记录实际改动面、测试落地、偏离与未闭环项。
