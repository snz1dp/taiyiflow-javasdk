# S-7 双凭证验收报告：schedule 派发执行回报走协同 WS（2026-12-08）

- **被验对象**：taiyiflow-javasdk S-7 schedule 工具装配（`enableScheduleTools()` 显式 opt-in + S-4 受信路由盖章）在「账号凭证创建 → 平台派发 → worker 执行 → 终态回报」全链路的真实平台行为；本次验收同时落地并验证一项 SDK 修复——**schedule 终态回报由 REST 改走协同 WS `task.*` 事件**（`PlatformTaskReporter` WS 优先 + `DigitalWorker` 接线）。
- **环境**：本机融合网关（用户通道 `http://localhost/taiyi/composer` ssoauth + 服务通道 `http://localhost/taiyi/backend` jwtauth），禁止直连后端；后端为 taiyiflow-dev 工作区。
- **结论**：**S-7 双凭证派发执行回报全链路收口，D-1 断言 PASS × 2 轮（run3/run4），SDK 修复 2 文件 + 新增单测 2 项，全仓回归 BUILD SUCCESS 零失败**。根因①（派发 owner 不匹配）与根因②（tyac- 调 schedule REST 回报被白名单 403）均经真实平台取证定位并闭环。

## 1. 凭证与夹具

| 项 | 值 |
|----|----|
| 来源方凭证 | root SSO accessToken（账号凭证形态，无 tyac-；仅存 `/tmp/tyf_s7/`，umask 077，不入仓库，验收后已清理） |
| 目标主体 | agentbot `fa536bfb-e180-5b03-b1c4-1943d96f20ba`（owner=root 100000，served_user_id=100000）——**owner 必须与 schedule 创建者一致**（根因①闭环关键） |
| 目标凭证 | 管理侧签发 tyac-（`/tmp/tyf_s7/target_tyac`，验收后已清理） |
| 目标 worker | PN-B 双凭证叠加：SSO Bearer + tyac- 独立头（`WorkerAuth.apiKey(accountToken).withPrincipalCredential(tyac)`），collaborationClientType=agentbot，clientId/deviceId 预定义（供来源方预先盖章受信路由） |
| Flow | `USE_SERVER_DEFAULT_FLOW`（服务端默认 flow，payload 未显式指定 flow_id 时由服务端解析） |
| harness | `/tmp/tyf_s7/S7DualCred.java`（双凭证分离验收，classpath 复用 `/tmp/tyf_s7/cp_dual_abs.txt` 指向仓库各模块 target/classes） |
| 日志 | `/tmp/tyf_s7/dualcred-run1.log`（根因①：派发超时）、`run2.log`（根因②：REPORT_UNKNOWN）、`run3.log`/`run4.log`（修复后 PASS × 2 轮，已扫描无凭证泄漏） |

## 2. 验收矩阵（run3/run4，2026-12-07 23:54 / 2026-12-08 00:28）

| 编号 | 场景 | 结果 | 证据 |
|------|------|------|------|
| D-1a | 来源方账号凭证 `ScheduleClient.create` → 201 + schedule id | PASS | `created schedule 7685524a-…`（run4），id 非空 |
| D-1b | S-4 受信路由盖章落地（client_type=cli + target_client_id/device_id） | PASS | `landed route: client_type=cli target_client_id=4832a037-… target_device_id=7abaeee3-…`，断言 client_type=cli 且 target 双字段非空 |
| D-1c | 平台按受信路由派发回本 worker 连接 | PASS | `dispatched type=schedule mode=command scheduleId=7685524a-… runRecordId=1e6cbff2-…`（owner 一致后命中，根因①闭环） |
| D-1d | 派发负载 taskType=schedule、requestMode=command、携带 runRecordId | PASS | 三字段逐一断言（`taskType must be schedule` / `requestMode must be command` / `runRecordId` 非空） |
| D-1e | worker 经 ShellPlugin 沙盒执行 command 至终态 | PASS | `terminal state = SUCCESS`（run3/run4 一致） |
| D-1f | 终态回报经协同 WS `task.result` 落库平台（非 REST） | PASS | 平台侧 run record status=success、`last_error_message=None`（WS 回报路径，根因②闭环） |

## 3. 根因链与修复（逐层真实平台取证）

S-7 双凭证验收最初卡在执行回报，完整根因链有两层，均经真实平台复现定位：

### 根因①：派发匹配 owner 不一致（run1 派发超时）

- 后端 `dispatch_schedule_task` → `_find_local_worker_connection(owner_user_id, target_client_id)` 靠 **owner_user_id + client_id** 匹配 worker 连接。
- run1 中 worker 用 owner=100001 的 agentbot 主体，而 schedule 由账号（owner=100000）创建 → owner 不匹配 → 平台找不到目标连接 → 派发超时（`dualcred-run1.log`：`TimeoutException`，无 dispatch 到达）。
- **闭环**：改用 owner=100000 的 agentbot 主体 `fa536bfb`，worker 连接 owner 与调用者（schedule 创建者）一致 → 派发命中（run2 起 dispatch 到达）。
- **语义**：「worker 必须用调用者身份」——worker 的协同连接 owner 必须与 schedule 创建者 owner 一致，平台才能按 owner + client_id 路由派发。

### 根因②：tyac- 凭证调 schedule REST 回报被白名单 403（run2 REPORT_UNKNOWN）

- worker 执行完原走 REST `POST /api/v1/agents/client/schedules/runs/{id}/report` 回报终态。
- 后端 `auth/utils.py` 的 tyac- 白名单 `PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES`（run2 实测确认）**含 `/agents/client/collaborations` 但不含 `/agents/client/schedules`** → tyac- 调 schedule REST 必被 `_assert_principal_credential_path` 拒绝，返回 403「接入凭证仅可用于执行协同任务，无权调用该接口」。
- 403 → `TaskExecutor` 无法确认回报送达 → 记 `REPORT_UNKNOWN`（`dualcred-run2.log`：`terminal state = REPORT_UNKNOWN`，runRecordId=6479dc66-…）。
- **这是后端既定的账号凭证 REST-only 安全边界**（与 PN-D R-4「schedule 创建为账号凭证 REST-only 面」同源），非 SDK 缺陷，也不是后端缺陷——schedule 创建/管理 REST 面本就只接受账号凭证。

### 修复：schedule 终态回报改走协同 WS（方向 A + ALL_WS）

后端 `_record_schedule_task_feedback`（taiyiflow-dev `services/client/service.py:3081`）**本就支持**经协同 WS 回报 schedule：客户端发 `task.ack`/`task.status`/`task.result`/`task.error` 事件（payload 含 `schedule_id` + `run_record_id` + `task_type=schedule`），后端 `_record_task_feedback` 按 `task_type=="schedule"` 分流，**归属校验用 WS 连接的 `owner_user_id`**（`service.py:2721` `owner_user_id=connection.owner_user_id`），终态幂等丢弃。WS 回报走协同通道，不受 REST 白名单限制。

SDK 侧 `CollaborationPlugin` 已有 `sendScheduleAck/Status/Result/Error`（发 `task.*` 事件，payload 携带 `task_type=schedule`），但 `PlatformTaskReporter` 对 schedule **无条件走 REST，从未接线 WS**。本次修复：

1. **`PlatformTaskReporter`**（+35 行）：新增 `ScheduleStatusSender` 函数式接口 + `scheduleStatusSender` volatile 字段 + 接线方法；`reportSchedule` 改为 **WS 优先**——接线了 WS 发送器则按 status 分发 `send(scheduleId, runRecordId, status, result, error)`，未接线（非 worker/非 WS 接入场景）回退 REST，保持向后兼容。
2. **`DigitalWorker`**（+17 行）：复用 `cancelledStatusSender` 接线模式，注入 WS schedule 回报发送器（引用 `this.collaboration`），按 status 映射：`running/timeout/cancelled`→`sendScheduleStatus`、`success`→`sendScheduleResult`、`failed`→`sendScheduleError`；协同插件未启动时抛 `IllegalStateException` 进入 REPORT_UNKNOWN 补偿（connection.ready 后补传，绝不静默丢弃）。

**「调用者身份」语义落地**：worker 用 tyac- 建协同 WS，连接 owner = 主体 owner = 调用者 owner；回报走 WS `task.result`，后端用 WS 连接 owner 校验归属 → 与 schedule 创建者一致。**worker 无需额外持有调用者的账号凭证**，tyac- 主体身份即代表调用者授权。harness 纯凭证驱动（不硬编码主体），只要提供 owner 与账号创建者一致的 agentbot tyac- 凭证即可。

## 4. 回归与单测

- **新增单测 2 项**（`PlatformTaskReporterTest`，覆盖此前未测的 WS 优先路径）：
  - `scheduleTerminalReportsGoOverWsSenderWithZeroRestCalls`：接线 WS 发送器后 running/success/failed/timeout 四态均走 WS 发送器，**零 REST 请求**（无 GET 快照、无 POST report），逐态断言发送器收到的 (scheduleId, runRecordId, status, result, error)。
  - `scheduleWsSenderFailurePropagatesForReportUnknownCompensation`：WS 发送器不可用抛异常 → 传播给 TaskExecutor 记 REPORT_UNKNOWN，零 REST 请求（补偿语义，绝不静默丢弃）。
- `PlatformTaskReporterTest` 6→8 项全过；worker 模块 188→190 项全过。
- **全仓回归 BUILD SUCCESS 零失败**：core 52 + collaboration 670（1 skipped）+ browser 13 + worker 190 + starter 36 + examples 14。
- REST 回退路径未破坏：既有 `refreshesDynamicTokenAndConfirmsTaskAndScheduleReports`（未接线 WS 发送器时 schedule 走 REST）仍过。

## 5. 口径说明与偏差记录

1. **run1 失败定性（根因①，非 SDK 缺陷）**：派发超时是 worker 连接 owner 与 schedule 创建者 owner 不一致导致平台路由不到目标连接，属验收夹具凭证形态问题；改用 owner 一致的 agentbot 主体后闭环。
2. **run2 失败定性（根因②，后端既定安全边界）**：REPORT_UNKNOWN 是 tyac- 凭证调 schedule REST 回报被白名单 403 所致，属后端账号凭证 REST-only 既定边界（`PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 不含 `/agents/client/schedules`），非 SDK 缺陷；修复方向是让 SDK 改走后端本就支持的 WS 回报通道，而非要求后端放开 REST 白名单。
3. **WS 回报归属校验口径**：后端 `_record_schedule_task_feedback` 用 WS 连接 `owner_user_id` 校验 `record.owner_user_id`，一致才落库、终态幂等丢弃（`ClientScheduleRunStatus.is_final` 短路）；这与「调用者身份」语义一致——worker 连接 owner 即调用者 owner。
4. **WS 路径信息缺口（观察项，不阻塞）**：WS `task.status` 路径不携带 `duration_ms`（timeout 预算）与 `cancel_request_id`（cancelled 关联）；当前 timeout/cancelled 经 `sendScheduleStatus` 仅传 status 字段。若后续需要平台侧记录 duration_ms/cancel 关联，需评估在 WS payload 补字段或保留 REST 分支——本次验收范围（command 模式执行至 SUCCESS）不受影响。

## 6. 环境还原与清理

- 临时凭证文件（`/tmp/tyf_s7/target_tyac`、`sso_access_token`）验收后已清理；日志已扫描无 tyac-/Bearer 泄漏；不入库。
- 验收用 agentbot 主体 `fa536bfb` 为既有主体（owner=root），未新建/删除主体，无主体状态变更需还原。
- 验收创建的 schedule（`7685524a-…` 等）为 once 类型、delay 8s，执行完即终态，无残留调度。

## 7. 遗留

- **WS 回报 duration_ms / cancel_request_id 缺口**（§5-4 观察项）：待后续按平台侧记录需求评估是否补 WS payload 字段，当前不阻塞 S-7 收口。
- 本次修复（`PlatformTaskReporter` WS 优先 + `DigitalWorker` 接线 + 单测 2 项）待提交；提交后需在 AGENTS.md S 系列登记行补记「schedule 终态回报改走协同 WS」收口说明。