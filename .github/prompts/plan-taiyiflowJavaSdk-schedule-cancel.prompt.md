# Plan: 定时任务取消能力（cancel_request_id，SC 系列）

- 日期：2026-12-08
- 状态：**全部收口（SC-A~SC-E 已实施并通过真实验收，2026-12-08）**。本文是定时任务取消能力的唯一权威实施计划，后续进展只更新本文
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

### 批次 SC-B：后端 service 与 REST（taiyiflow-dev）【2026-12-08 经后端答复拆为 B1/B2 两子批次，后端认可】

涉及：`services/client/service.py`、`api/v1/agent_client.py`、`api/v1/schemas.py`。后端交付分支 `feature/schedule-cancel`（阶段 1 已提交 `9afa4a76fa`）。

**子批次 SC-B1（在线取消，不依赖补投通道，先行）**：下述步骤 1–5 全部属于 B1。

**子批次 SC-B2（离线补投，2026-12-08 新增，契约见确认文档 §六）**：
- 新增事件对 `schedule_runs.fetch_recent`（客户端→服务端）/ `schedule_runs.recent`（服务端→客户端），登记 `CLIENT_EVENT_REGISTRY`（G3）。
- CRUD 新增未终态 + cancel 字段过滤查询（`ClientScheduleRunRecord`），offset/limit/total 偏移量分页（默认 20、上限 100，按 `cancel_requested_at` + `run_record_id` 从新到旧排序）。
- 只补投「cancel 字段已持久化且未终态」的记录（Q3=A）；派发重放不纳入本期。
- **附带变更（已定案）**：`tasks.fetch_recent` / `tasks.recent` 同步改偏移量分页，`cursor`/`next_cursor` 取消——SDK 侧 `CollaborationPlugin` 续拉逻辑已同步完成。

1. `service.py` 新增 `request_schedule_run_cancellation(record_id, *, owner_user_id, request_id=None)`：
   - 归属校验（`record.owner_user_id != owner_user_id` → 拒绝，对齐 `_record_schedule_task_feedback` H6）。
   - 调 SC-A CRUD 持久化 cancel 字段。
   - **D4 分支**：记录仍 `pending` → 直接置终态 `cancelled`（`finished_at` + `error_message="任务已取消"`），不发 WS。
   - 记录 `running` → 调 `dispatch_schedule_task(owner_user_id=record.owner_user_id, target_client_id=record.client_id, target_device_id=record.device_id, event="schedule_task.cancel", payload={schedule_id, run_record_id, cancel_request_id, cancel_requested_at})`。
   - 下发失败（无连接/无 presence）不阻断：cancel 字段已持久化。~~worker 重连补投兜底~~ **【✅ 已解锁（2026-12-08 后端答复 Q1=A/Q2=A）：离线补投由 SC-B2 子批次实施——后端新建 `schedule_runs.fetch_recent` / `schedule_runs.recent` 独立事件对，SDK 侧在 SC-B2 SDK 配套批次消费。本步骤其余部分（归属校验/持久化/D4 分支/running 下发）属 SC-B1 不受阻塞】**。
2. `api/v1/agent_client.py` 新增 `POST /client/schedules/runs/{run_record_id}/cancel`——镜像 `cancel_agent_client_collaboration`（:1416）：`_get_owned` 归属校验 → service → 404/409。`schemas.py` 新增 `ClientScheduleRunCancelRequest`（`request_id: str | None`）。
3. 管理面 `client_schedule_manager.py` 新增同构取消端点（对齐 `client_collaboration_manager.py:185`）。
4. `_record_schedule_task_feedback`（:3088）扩展：
   - `status_map` 增加 `"cancelled": ClientScheduleRunStatus.cancelled`。
   - 消费 `payload.cancel_request_id` 写入 `update_fields`（D6 口径：非空 str 才写）。
   - `cancelled` 终态同样写 `finished_at`（纳入现有终态分支）。
5. 单测（`tests/unit/services/test_client_schedule_run_report.py` 扩展）：cancelled 回报落库、cancel_request_id 消费、终态丢弃迟到回报、归属校验拒绝、pending 直接终态、running 下发 WS。

### 批次 SC-B2-SDK：SDK 离线补投消费（taiyiflow-sdk-collaboration，2026-12-08 新增）

涉及：`CollaborationPlugin.java`（镜像 `fetchRecentTasks` :448 链路）。契约以确认文档 §六「事件契约草案（C-1b）」为唯一权威。

1. 新增 `fetchRecentScheduleRuns(offset, limit)`：发送 `schedule_runs.fetch_recent`（payload `offset`/`limit`，默认 0/20）。
2. 事件分发新增 `case "schedule_runs.recent"`：解析 `runs`/`offset`/`limit`/`total` → 逐条转发 `scheduleCancelHandler`（复用 `ScheduleCancel` 载荷，字段与 `schedule_task.cancel` payload 一致）→ `offset += len(runs)` 续拉直到 `offset >= total` 或 `runs` 为空。
3. 触发时机：`connection.ready` 后与 `fetchRecentTasks` 并列主动拉取（DigitalWorker 接线，镜像既有 ready 后补投装配）。
4. 幂等：SDK 按 `cancel_request_id` 幂等丢弃重复补投（后端允许重复投递，端侧兜底，Q4 定案）；翻页漏项由下次重连 `offset=0` 拉取补上（已知限制，不重试）。
5. 单测：`schedule_runs.recent` 解析与转发、多页续拉（offset/total 驱动）、空 runs 终止、重复 cancel_request_id 幂等丢弃、无 cancel 字段记录跳过（Q3=A 只补投取消）。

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
- 真实验收（依赖后端 SC-A/B 部署）：复用 S-7 双凭证夹具（/tmp/tyf_s7 模式）——账号 SSO 建 schedule → 派发 → worker 执行中 → 账号发起取消 REST → worker 收 `schedule_task.cancel` → 中断 → WS 回报 cancelled → 记录终态 cancelled + cancel_request_id 落库。断言：归属校验拒绝非 owner 取消、终态记录拒绝迟到取消、worker 离线时取消持久化 + 重连补投（**✅ 补投断言前提已闭环（2026-12-08 C-1 定案）：SC-B2 通道就绪后按完整链路断言——worker 重连主动 `schedule_runs.fetch_recent` → 收 `schedule_runs.recent` → 按 cancel_request_id 幂等 → 中断执行 → cancelled 终态；后端通道未部署前该项仍不得记 PASS**）。
- **O-1 显式验收用例（跨 owner 取消，2026-12-08 补登记）**：构造 worker 连接 owner 与 schedule 创建账号不一致场景（agentbot 主体），账号发起取消 REST → 断言：①取消请求持久化成功（cancel_request_id/cancel_requested_at 落库，审计不丢）；②WS 下发失败语义明确（`_find_local_worker_connection` 未命中，不静默假成功）；③执行不被中断、记录停留 running；④最终由 stale 回收标 timeout（或 O-3 补建后由补投中断——按 C-1 结论二选一断言）。该场景行为是否符合产品预期以取证结果登记，不预设 PASS 口径。
- 验收报告落 `.github/prompts/acceptance-taiyiflowJavaSdk-schedule-cancel.prompt.md`，AGENTS.md 登记。

## 6. 风险与开放问题

- **O-1 owner 匹配边界【🟡 无需外部确认，列为 SC-E 显式验收用例】**：取消下发走 `_find_local_worker_connection(owner_user_id, ...)`，若 worker 连接 owner 与 schedule owner 不一致，取消无法送达（与派发同根因①，机制已由 S-7 验收定案）。取消请求仍持久化（审计不丢），但执行中断依赖补投——**兜底是否成立取决于 O-3 结论**；O-3 未闭环前最坏情形为"取消永远送不达、记录停留 running 直至 stale 回收标 timeout"。agentbot 主体（owner 与创建账号不一致）场景下取消行为是否符合产品预期，在 SC-E 真实验收取证（断言见 §5 SC-E），不提前外部确认。
- **O-2 取消超时强制终态【🟢 D3=A 已定案不做，无需确认】**（D3 备选 B）：worker 崩溃/离线时记录停留在 running 直至 stale 回收标记 timeout。若产品要求取消后 N 秒强制 cancelled，需新增延迟任务机制——本期不做，仅产品方将来提出时重启议题。**注意**：若 O-3 确认补投通道缺失且不补建，"终态为 timeout 而非 cancelled"将从极端情况变为离线场景常态——该后果须在 O-3/C-1 确认时一并让后端/产品知悉。
- **O-3 补投链路【✅ 已定案（2026-12-08 后端答复），SC-B 离线补投子批次解锁】**（2026-12-08 后端代码取证升级 → 同日经 `questions-taiyiflowJavaSdk-sc-o3-c1-backend-confirmation.prompt.md` §六 后端答复闭环）：原取证定性"schedule 重连补投通道当前根本不存在"成立（F1–F6 经后端逐条核实属实），后端答复 **Q1=A 随 SC 系列补建、Q2=A 新建独立事件对 `schedule_runs.fetch_recent` / `schedule_runs.recent`、Q3=A 本期只补投取消请求（派发重放另行立项）、Q4=worker 主动 fetch + 端侧按 cancel_request_id 幂等 + offset/limit/total 偏移量分页（默认 20、上限 100）**。后端交付分支 `feature/schedule-cancel`（阶段 1 已提交 `9afa4a76fa`）。事件契约与翻页口径详见确认文档 §六「事件契约草案（C-1b）」与「附带变更」节，SDK 侧实施以该契约为唯一权威。取证事实存档（taiyiflow-dev feature/agent-loop-graceful-shutdown 分支）：
  - `tasks.recent` 唯一数据源是 `list_client_collaboration_tasks_for_reconnect`（crud.py:522），**只查 `ClientCollaborationTask` 表**；schedule 执行记录在 `ClientScheduleRunRecord` 表，完全不在覆盖范围。
  - `services/client/service.py` 全文仅 `dispatch_schedule_task`（:1554，直发+presence 广播，无持久化重投）与 `_record_schedule_task_feedback`（:3088，回报消费）两个 schedule 方法，**无任何 schedule 重连补投/recent 通道**。
  - **连带失效的兜底假设**：SC-B 步骤 1"下发失败不阻断，worker 重连补投兜底"、D3"取消意图已持久化、重连后补投"、O-1"执行中断依赖补投"——三处兜底前提当前均不成立。
  - ~~**需后端确认的实质问题（C-1）**~~ **【✅ 已闭环（2026-12-08 后端答复）】**：定案为独立通道 `schedule_runs.fetch_recent` / `schedule_runs.recent`（Q2=A），随 SC 系列补建（Q1=A），本期只补投取消请求（Q3=A）。SC-B 离线补投子批次按此契约开工；SC-A CRUD 预留未终态 + cancel 字段过滤查询由后端在 `feature/schedule-cancel` 分支实施。
- **O-4 cancel_request_id 与 duration_ms 的 WS 封套兼容【🟢 可自证，无需确认】**：`_record_schedule_task_feedback` 为白名单式消费（S-7 验收 duration_ms 同模式），旧后端对未知字段静默忽略，新后端显式消费——向后兼容，无破坏。SC-C/SC-D 单测补一条"旧封套（无 cancel_request_id）仍正常处理"反证即闭环。
- **C-1 外部确认项【✅ 全部闭环（2026-12-08 后端答复，确认文档 §六）】**：C-1a=A（随 SC 系列补建）、C-1b=A（独立事件对 `schedule_runs.fetch_recent` / `schedule_runs.recent`，契约草案见确认文档 §六）、C-1c=A（本期只补投取消，派发重放另行立项）、C-1d=worker 主动 fetch + 端侧幂等 + offset/limit/total 偏移量分页（默认 20、上限 100，按 `cancel_requested_at` + `run_record_id` 从新到旧排序）、C-1e=已定案否（tyac- 白名单外，人类账号专用）。**附带变更**：`tasks.fetch_recent` / `tasks.recent` 同步改偏移量分页（`cursor`/`next_cursor` 取消），SDK 侧 `CollaborationPlugin` 续拉逻辑已同步完成（SC-C 批次内落地）。
- **确认优先级汇总（2026-12-08 取证定案 → 同日全部闭环）**：~~O-3/C-1 🔴 必须先确认~~ ✅ 已闭环（SC-B 离线补投子批次解锁）＞ O-1 🟡 SC-E 验收取证（不阻塞开工）＞ O-2/O-4 🟢 已定案/可自证（零阻塞）。SC-A、SC-C、SC-D 不受 O-3 阻塞，可先行。
- **N-5 口径备注（2026-12-10 post-r8-drift-gap 审查 D3=B 定案，2026-12-11 AT-C L-3d 回填）**：Electron 在 schedule 派发后回发 ack 帧、Java 不回发——经后端取证为**冗余帧差异而非时点语义不一致**：后端 WS 下发成功瞬间即置 running，不依赖客户端 ack。Java 保留现状零代码改动，不跟随补 ack；本备注为唯一口径登记处。
- **新增登记：后端答复暴露的 G1–G3 缺口（2026-12-08，属后端改动范围，SDK 侧知悉）**：G1 `_record_schedule_task_feedback` 状态映射无 `cancelled`（worker 回报取消会落为 running）；G2 `cancelled` 状态值已定义但无写入方；G3 `CLIENT_EVENT_REGISTRY` 未登记 schedule 事件（客户端发起的 `schedule_runs.fetch_recent` 若不登记会被 `unsupported_event` 拒绝）。三项均由后端随 `feature/schedule-cancel` 分支实施，SDK 侧无对应改动。

## 7. 完成定义

- [x] SC-A 模型 + 迁移 + CRUD 落地，取消字段持久化/幂等单测通过（后端 `feature/schedule-cancel` 已合并入 `feature/agent-loop-graceful-shutdown` 并部署，2026-12-08 复验：`test_client_schedule_manager_api.py` + `test_client_task_lifecycle.py` 46/46 PASS，含 `test_cancellation_request_is_persistent_and_idempotent`）。
- [x] SC-B service + REST + 回报消费落地，归属校验/终态丢弃/pending 直接终态单测通过（同上部署，2026-12-08 复验：`test_client_schedule_run_report.py` 23/23 PASS，覆盖取消字段持久化/幂等/归属校验拒绝非 owner/终态拒绝迟到取消/pending 直接终态/WS 回报 cancelled/离线补投翻页；运行中服务 7860 已暴露 `/schedules/runs/{run_record_id}/cancel` 路由）。
- [x] SC-C SDK 协同插件 `schedule_task.cancel` 事件处理 + WS 封套 cancel_request_id 落地，单测通过（2026-12-08 实施，见 §8）。
- [x] SC-D SDK worker 接线（TaskExecutor scheduleCancel + PlatformTaskReporter 透传），单测通过（2026-12-08 实施，见 §8）。
- [x] SC-B2-SDK SDK 离线补投消费（schedule_runs.fetch_recent/recent + 偏移量翻页 + cancel_request_id 幂等），单测通过。
- [x] 全仓 `./mvnw test` BUILD SUCCESS，无既有语义回归（协同任务取消/S-7 WS 回报/D-AI4-CANCEL 用例全绿）。
- [x] 真实验收：账号取消 → worker 中断 → cancelled 终态落库全链路 PASS（2026-12-08 SC-E 收口，3/3 PASS：A 执行中取消→CANCELLED 终态+平台 cancelled 落库+cancel_request_id 匹配；B 完成后迟到取消→幂等拒绝/状态保持 success；C 离线补投→cancel_request_id 持久化+重连消费；修复 D-SC-E-VALIDATE：sendScheduleEnvelope 补 task_id 字段满足后端 validate_client_event 验证，全仓回归 BUILD SUCCESS）
- [x] 本文更新实施状态、实际偏离与未闭环项；AGENTS.md 登记（2026-12-08 已登记，见 AGENTS.md SC 系列条目）。

## 8. 实施记录

> 实施后逐批次记录实际改动面、测试落地、偏离与未闭环项。

### 2026-12-08：SC-C + SC-D SDK 侧实施完成（全仓回归 BUILD SUCCESS）

**SC-C（taiyiflow-sdk-collaboration，`CollaborationPlugin.java`）**：
- 新增 `ScheduleCancel` 载荷类（scheduleId/runRecordId/cancelRequestId/cancelRequestedAt）+ `onScheduleCancel(Consumer<ScheduleCancel>)` 注册入口（镜像 `onTaskCancel`）。
- 事件分发新增 `schedule_task.cancel` 分支 → `handleScheduleTaskCancel` 解析转发。
- `sendScheduleEnvelope` 增加 `cancelRequestId` 可选字段（非空才写，D6 口径）；`sendScheduleStatus` 增加带 `cancelRequestId` 重载。
- **附带变更（后端 C-1 答复附带定案）**：`fetchRecentTasks` 从游标分页（cursor/next_cursor）改为 **offset/limit/total 偏移量分页**，续拉按 `offset += len(tasks)` 直到 `offset >= total` 或空页；`CollaborationProtocolTest` 带 `next_cursor` 用例同步改造。

**SC-D（taiyiflow-sdk-worker）**：
- `TaskExecutor` 新增 `scheduleCancel(ScheduleCancel)`：以 `schedule:` + `run_record_id` 为 key；命中运行中执行 → `control.cancel()` 中断 + `completeCancellation`；未命中 → 存 `pendingCancels` 待派发回放（镜像 `applyPendingCancel`）；cancelRequestId 幂等比对复用既有逻辑。
- `DigitalWorker` 接线 `onScheduleCancel` → `taskExecutor.scheduleCancel`；cancelled 终态透传 `cancel_request_id`。
- `PlatformTaskReporter`：`ScheduleStatusSender` 签名扩展 `cancelRequestId`；cancelled 从 `status_payload` 提取透传 WS 封套；REST 回退路径同步带 `status_payload.cancel_request_id`。

**测试**：TaskExecutorTest / PlatformTaskReporterTest / CollaborationPluginTest 新增约 10 项用例（schedule 取消幂等/运行中中断/先于派发/空 runRecordId、cancel_request_id WS 透传与 REST 回退、O-4 旧封套无 cancel_request_id 反证、偏移量分页续拉）。全仓 `./mvnw test` BUILD SUCCESS。

**未闭环项**：
- ~~SC-B2-SDK（离线补投消费）：契约已定案（确认文档 §六），待实施~~ **【✅ 已实施（2026-12-08），见下方 SC-B2-SDK 实施记录】**
- 真实验收（SC-E）：依赖后端 `feature/schedule-cancel` 分支部署（阶段 1 `9afa4a76fa` 已提交，SC-B1/B2 实施中）。
- 后端 G1–G3 缺口（cancelled 状态映射/写入方/事件登记）：后端范围，SDK 侧无改动。

### 2026-12-08：SC-B2-SDK 离线补投消费实施完成（全仓回归 BUILD SUCCESS）

**SC-B2-SDK（taiyiflow-sdk-collaboration，`CollaborationPlugin.java`）**：
- 新增 `fetchRecentScheduleRuns(offset, limit)`：发送 `schedule_runs.fetch_recent`（payload `offset`/`limit`，默认 0/20）。
- 事件分发新增 `case "schedule_runs.recent"`：解析 `runs`/`offset`/`limit`/`total` → 逐条转发 `scheduleCancelHandler`（复用 `ScheduleCancel` 载荷，字段与 `schedule_task.cancel` payload 一致）→ `offset += len(runs)` 续拉直到 `offset >= total` 或 `runs` 为空。
- 触发时机：`connection.ready` 后与 `fetchRecentTasks` 并列主动拉取（DigitalWorker 接线，镜像既有 ready 后补投装配）。
- 幂等：SDK 按 `cancel_request_id` 幂等丢弃重复补投（后端允许重复投递，端侧兜底，Q4 定案）；翻页漏项由下次重连 `offset=0` 拉取补上（已知限制，不重试）。
- 新增 `seenScheduleCancelDeliveries` 去重集合（镜像 `seenNotificationDeliveries` 的 LRU 有界模式）。
- 跳过无 `cancel_request_id` 记录（Q3=A 只补投取消）、跳过无 `run_record_id` 记录（数据完整性防御）、无 total 启发式续拉（旧后端兼容）。

**测试**：`CollaborationProtocolTest` 新增 7 项用例（分页续拉/空页停止/跳过无 cancel_request_id/cancel_request_id 幂等去重/无 handler 告警不抛异常/无 total 启发式续拉/跳过无 run_record_id），collaboration 模块 64 tests 全绿，全仓 `./mvnw test` BUILD SUCCESS。

**未闭环项**：
- SC-E 真实验收：依赖后端 `feature/schedule-cancel` 分支部署（阶段 1 `9afa4a76fa` 已提交，SC-B1/B2 实施中）。
- 后端 G1–G3 缺口（cancelled 状态映射/写入方/事件登记）：后端范围，SDK 侧无改动。

### 2026-12-08：后端交付核对（taiyiflow-dev `feature/schedule-cancel`）——SDK 零改动对齐确认

后端分支已提交 4 个 commit，SDK 侧逐项核对协议与实现，**完全对齐、零改动**：

| 后端提交 | 内容 | SDK 对齐结论 |
|---------|------|-------------|
| `9afa4a76fa` | 阶段 1：`cancel_requested_at`/`cancel_request_id` 落库 + 迁移 | SC-A 已定案，无 SDK 依赖 |
| `913f4d615e` | 阶段 2：取消 REST + `schedule_task.cancel` 实时下发 + `cancelled` 回报映射（G1/G2 修复） | SDK `handleScheduleTaskCancel` + `TaskExecutor.scheduleCancel` + WS 回报 `cancel_request_id` 透传均已就绪 |
| `4dd19feebd` | `tasks.recent` 改偏移量分页（offset/limit/total，取消 cursor/next_cursor） | SDK `fetchRecentTasks(offset)` + `handleRecentTasks` 偏移量续拉已实施（SC-C 附带变更），`next_cursor` 已移除 |
| `d9a1ed7cff` | 阶段 3：`schedule_runs.fetch_recent/recent` 事件登记 + 补投查询（仅 worker 角色） | SDK SC-B2-SDK 已实施：事件名、payload 字段、limit 1–100 默认 20、按 `cancel_requested_at` 倒序——逐项吻合 |

**关键口径双向确认**：
- 后端「不记录投递状态，重复拉取重复返回，由终端按 `cancel_request_id` 幂等」↔ SDK `seenScheduleCancelRequests` 有界 LRU 去重。
- 后端翻页漏项「下次重连 offset=0 补上」↔ SDK 每次 `connection.ready` 都从 0 拉取。
- 后端 `runs` 每项与 `schedule_task.cancel` payload 字段一致（C-1b 契约）↔ SDK 复用同一 `ScheduleCancel` 处理分支。
- 后端 G3 缺口已修复：`CLIENT_EVENT_REGISTRY` 已登记 `schedule_runs.fetch_recent`（client→server，仅 worker）与 `schedule_runs.recent`（server→client，仅 worker，persistent）。
- 后端测试已覆盖：分页续拉、越界空页、非法参数拒绝（limit 0/101/abc、offset abc）、worker 路由、primary_cli 拒绝。

**SDK 侧测试补强**：`CollaborationProtocolTest` 新增 2 项 `schedule_task.cancel` 协议级用例（payload 字段转发 + 无 run_record_id 丢弃反证），补齐此前仅 worker 侧覆盖的插件层分发缺口；collaboration 模块 66 tests 全绿。

**未闭环项（更新）**：
- ~~后端 G1–G3 缺口~~ **【✅ 已随阶段 2/3 提交修复闭环】**
- SC-E 真实验收：后端阶段 1–3 已提交（`9afa4a76fa`/`913f4d615e`/`4dd19feebd`/`d9a1ed7cff`），待分支部署后执行；后端计划文档阶段 4「与 SDK 联调」即对应本项。

### 2026-12-08：§6 回写（O-3/C-1 闭环）

后端经 `questions-taiyiflowJavaSdk-sc-o3-c1-backend-confirmation.prompt.md` §六 逐条答复：Q1=A、Q2=A（独立事件对）、Q3=A（只补投取消）、Q4=worker 主动 fetch + 端侧幂等 + 偏移量分页、Q5=分支 `feature/schedule-cancel` + SC-B 拆两子批次认可。§5 已新增 SC-B2（后端）与 SC-B2-SDK（SDK 配套）批次定义；§6 O-3/C-1 状态由 🔴 更新为 ✅ 已定案。
