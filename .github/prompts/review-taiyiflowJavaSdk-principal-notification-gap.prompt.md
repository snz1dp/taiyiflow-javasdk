# 审查报告：协同主体（Principal）身份与通知/待办链路的 Java SDK 能力差距

- 日期：2026-12-03
- 性质：**差距审查报告（非实施计划）**；决策点 D1–D3 已于 2026-12-03 定案（见 §4），实施需另行立项
- 权威来源：`../taiyiflow-dev` 后端代码（逐行核实，文档可能过时）
- 对照对象：taiyiflow-javasdk 当前 main（commit 8acdf8e 之后）
- 结论速览：**2 项高危结构性缺口（P-1/P-2）、2 项中危功能缺口（P-3/P-4）、2 项低危对齐项（P-5/P-6）**；另有 1 项初判缺口经取证后撤销（原 G-C）

---

## 1. 后端权威机制（已逐行核实）

后端主体体系分三类（`agent_principal/model.py`）：

| kind | 语义 | 接入方式 |
|------|------|---------|
| `desktop` | 人类终端（desktop/web/cli/dialogue/esp32 等终端值） | 用户令牌；未知终端值落账号级 default 主体 |
| `assistant` | 后台数字助理 | **必须持 `tyac-` 接入凭证**建连 |
| `agentbot` | 智能体机器人 | **必须持 `tyac-` 接入凭证**建连；服务账号例外解析为 agentbot |

### 1.1 协同 WS 建连裁决链

```
Bearer 是 tyac- 接入凭证？
├─ 是 → 主体由凭证唯一确定，client_type 跟随主体 kind（client/service.py:1678-1760）
└─ 否 → 自报 client_type 为 assistant/agentbot？
    ├─ 是且非服务账号 → 拒绝建连（必须携带接入凭证）
    ├─ 服务账号 → 解析为 agentbot 主体
    └─ 否 → 解析为 desktop 终端主体；未知终端值落账号级 default
```

### 1.2 接入凭证（tyac-）

- 签发：`POST /agents/client/principals/{id}/credential`（管理口径，需角色）。
- WS：凭它唯一确定主体。
- REST：仅放行执行协同任务所需白名单路径（`/run/`、`/sessions`、`/agents/client/call/`、`/agents/client/collaborations` 等，`auth/utils.py:61-100`）；**显式拒绝审批投票与挂起回填**。

### 1.3 todo 派发双重门禁

- `send_todo` 只允许目标是 `assistant/agentbot` 主体（`client_task_tools.py:1497`）。
- 非 user 来源要求目标连接协商 **`task.todo.v1`** 能力（`TASK_KIND_CAPABILITIES`，`service.py:100-104`）。

### 1.4 会话主体归属

- `SimplifiedAPIRequest.principal_id/actor_principal_id` 经归属校验后落库 `ChatSession.principal_id`（`process.py:622-658、716-717`）。
- 未传时按 `client_type` 解析人类默认主体。

### 1.5 send_notice 目标解析顺序

显式 principal → **会话绑定的 principal_id** → dialogue 连接 → device → 人类默认主体（`client_task_tools.py:1280-1343`）。

### 1.6 终态通知

`notify_on_terminal` 由**服务端** `_notify_terminal_task` 消费，向任务来源主体发 `task_result` 通知（`service.py:3267-3320`）；客户端无需自行回报。

---

## 2. 确认的差距清单

### P-1（高）数字人无法以 assistant/agentbot 主体身份接入 —— 身份形态结构性缺口

证据（三处叠加）：

1. `WorkerAuth` 仅有 `apiKey/jwt/persistentToken` 三种形态，**无接入凭证（tyac-）形态**；全仓（含 docs）无任何 `tyac` 识别、文档或配置面。
2. 协同 WS 握手硬编码 `device-type=java`、`client-type=text`（`CollaborationPlugin.java:559-560`）；`text` 不在后端终端值表 → Java worker 的连接**永远落账号级 default desktop 主体**，与人类桌面混同。
3. `ChatRequest.principalId/actorPrincipalId` 字段与对照测试齐备，但**全仓零调用点赋值**——Builder、RequestDefaults、worker.yml、恢复请求均不暴露；`clientType` 默认 `"device"` 同样落 default。

**后果**：
- Java 数字人永远成不了 `send_todo` 的合法目标（目标 kind 校验直接排除 desktop）。
- 会话归属落到人类桌面默认主体，其他智能体按 session 定位 `send_notice` 目标时会**指向人而不是数字员工**。
- 与 AGENTS.md「数字人身份由第三方 Worker SPI 登记治理」的定位直接冲突——平台侧主体身份链路根本没有接通。

### P-2（高）DigitalWorker 收到通知后自动 ack 即丢弃

- `CollaborationPlugin` 接收面完整：`onNotification` / `fetchRecentNotifications` / `markNotificationRead` + REST 兜底。
- 但 `DigitalWorker.start()` 装配链（`DigitalWorker.java:234-262`）只挂了 task/snapshot/cancel/resume/ready/kicked 六个回调，**未挂 `onNotification`**；`WorkerHook` 也没有通知扩展点。
- `handleNotificationDeliver` 对每条投递**自动回执 ack**——平台视为已送达不再重投。

**后果**：通知（含协同任务终态 `task_result`、`ask`、`reminder`）在数字人侧**静默丢失且不可恢复**。

### P-3（中）能力协商缺 `task.todo.v1`，执行分支不识别 todo —— **已实施闭环（2026-12-04，PN-C）**

- `WORKER_CAPABILITIES` 仅声明 `notification.v1, task.remote_task.v1, task.dialogue_subtask.v1, agent_loop.resume.v1`。
- `DigitalWorker.isAgentSessionTask` 只认 `remote_task/dialogue_subtask/schedule`。
- 即使 P-1 解决，todo 任务仍会被能力过滤拒投、或投递后无处理分支。
- 附注：`coordination.v1`（Electron 有声明）在后端**无任何消费点**，仅前向兼容标记，缺失暂无功能影响，列为对齐项随 P-3 一并补。
- **闭环记录**：PN-C 已实施——能力串补 `task.todo.v1, coordination.v1`；isAgentSessionTask 补 todo；todoChatRequest 显式透传 request_mode；boundFlowId 跨 flow 守卫；taskFromPayload 补 targetPrincipalId/notifyOnTerminal 观察字段（G-C 撤销项的顺带建议一并落地）。详见 PN 计划 §3 进展块；真实验收 R-3 待执行。

### P-4（中）无主动通知/待办派发面

- 内置 `send_notice/send_todo` 工具仅注入 `client_type ∈ {web, dialogue}`（`tool_supply.py:317-336`），Java 的 `device/text` 不获注入。
- REST 侧 `POST /agents/client/principals/todos`（ClientTodoCreate）与 `notification-policy` 读写，Java 均无对应客户端方法（`ClientDirectoryClient` 只有 `principals()/onlineDesktops()`）。

**后果**：Java 数字人只能被动收活，**不能主动请示汇报**（发通知）或向其他主体派待办，与「可请示汇报」的产品定位不符。

### P-5（低）ScheduleTools 不支持 notice/voice_broadcast 调度 —— **已并入 S 系列（2026-12-04，S-14）**

- `CREATE_FIELDS` 白名单不含 `action_kind/notice_payload/principal_id`；`ScheduleRoute` 无 principal 维度。
- 后端 `services/schedule/router.py:92-93`（2026-12-04 复核）对这两类 action 走服务端主体通知路由。
- 与已落盘的 `review-taiyiflowJavaSdk-schedule-security-gap.prompt.md`（S 系列）重叠，**已按建议登记为该报告 S-14**，随 PN-D 实施，不重复立项。

### P-6（低）技能缓存键文档与实现不符 —— **已修正（2026-12-04）**

- `docs/skills.md:172` 声称缓存键含「调用方 principal」；实际 `AgentSessionImpl:559-561` 用 `flowId + "\0" + sessionId` 合成 principal。
- 会话本身账号隔离，实际混用风险低，定性为**文档口径修正项**。
- 处置：`docs/skills.md` §6 缓存条目已改为如实描述——默认装配下 principal 为 `flowId + sessionId` 合成隔离键（`SkillQuery`），非平台主体 ID；自定义 `SkillProvider` 可传真实主体 ID。实现零改动。

### 撤销项：taskFromPayload 字段丢弃（原 G-C）

初判 `taskFromPayload` 不解析 `target_principal_id/notify_on_terminal` 为缺口；取证确认：
- 原始 payload 完整保留在 `task.payload`；
- `notify_on_terminal` 由服务端消费，客户端无需处理。

**无实际功能损失，撤销**。仅建议在 P-3 实施时顺带显式解析以便 Hook 观察。

---

## 3. 建议行动（供决策，非实施计划）

| 编号 | 建议 | 依赖 |
|------|------|------|
| P-1 | 新增 `WorkerAuth.principalCredential(tyac-…)` 形态 + 协同 WS `client-type` 跟随主体 kind + `ChatRequest.principalId` 暴露到 Builder/worker.yml | 需先定案：凭证轮换/重置踢线后的重连策略 |
| P-2 | `WorkerHook.onNotification` 扩展点 + DigitalWorker 默认装配（至少落日志与 task_result 对账） | 独立可做，**建议最先修** |
| P-3 | 能力声明补 `task.todo.v1, coordination.v1` + todo 执行分支 | 依赖 P-1（否则声明了也收不到合法 todo） |
| P-4 | `PrincipalClient`（todos 派发 + notification-policy）与通知发送通道 | 依赖 P-1 身份；发送通道需与后端确认非 web 端的通知创建口径（**已闭环 2026-12-10**：C-1 收口，后端落地 `POST /agents/client/principals/notices`，SDK PN-D2 `createNotice`/`sendNotice` 已实施，见 PN 计划 §4/§6） |
| P-5 | 并入 S 系列审查追踪 | 无 |
| P-6 | 文档修正 | 无 |

## 4. 决策点（已定案，2026-12-03 用户拍板）

- **D1 = A**：tyac- 接入凭证**仅环境变量/独立加密凭证存储注入**，worker.yml 不落明文凭证，与 persistentToken 同级脱敏（遵守核心设计约束 11）。
- **D2 = B**：P-2 直接做**自动对账**——`WorkerHook.onNotification` 扩展点 + DigitalWorker 默认装配中，`task_result` 通知驱动任务终态核对（不采用"先仅观察"的推荐项）。实施时须遵守约束 7/8：对账只读、taskId 幂等，状态未知时不得重放副作用操作。
- **D3 = A**：P-4 通知发送**先与后端确认**为 assistant 主体开放 REST 通知创建口径（当前管理接口需角色，tyac- REST 白名单不含通知创建路径），确认后再实施 SDK 侧发送通道；P-4 首期只做 todos 派发与 notification-policy 读写。

## 5. 取证索引

| 主题 | 后端位置 | Java SDK 位置 |
|------|---------|--------------|
| 主体模型 | `agent_principal/model.py` | —（无对应模型） |
| WS 建连裁决 | `client/service.py:1678-1760` | `CollaborationPlugin.java:559-560`（硬编码 text/java） |
| tyac REST 白名单 | `auth/utils.py:61-100` | `WorkerAuth`（无 tyac 形态） |
| todo 门禁 | `client_task_tools.py:1497`、`service.py:100-104` | `WORKER_CAPABILITIES`（缺 task.todo.v1） |
| 会话归属 | `process.py:622-658、716-717` | `ChatRequest.principalId`（零赋值点） |
| notice 目标解析 | `client_task_tools.py:1280-1343` | — |
| 终态通知 | `service.py:3267-3320` | `DigitalWorker.java:234-262`（未挂 onNotification） |
| 工具注入口径 | `tool_supply.py:317-336` | — |
| todo REST | `POST /agents/client/principals/todos` | `ClientDirectoryClient`（无对应方法） |
| 技能缓存键 | — | `AgentSessionImpl:559-561` vs `docs/skills.md:172` |