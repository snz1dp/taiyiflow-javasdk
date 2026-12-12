# 实施计划：协同主体身份与通知/待办链路对齐（Phase PN-A–PN-E）

- 日期：2026-12-03
- 性质：**实施计划**（本文件为 P 系列唯一权威实施计划）
- 上游依据：`review-taiyiflowJavaSdk-principal-notification-gap.prompt.md`（差距 P-1~P-6，取证索引见该报告 §5）
- 决策基线（2026-12-03 用户拍板，不得偏离）：
  - **D1=A**：tyac- 接入凭证仅环境变量/独立加密凭证存储注入，worker.yml 不落明文，与 persistentToken 同级脱敏（约束 11）。
  - **D2=B**：P-2 直接做自动对账——`WorkerHook.onNotification` + `task_result` 通知驱动任务终态核对；对账只读、taskId 幂等、状态未知不重放副作用（约束 7/8）。
  - **D3=A**：通知发送先与后端确认 assistant 主体 REST 创建口径，确认后再实施；P-4 首期只做 todos 派发与 notification-policy 读写。（**2026-12-10 已兑现**：C-1 收口、PN-D2 已实施，见 §4 改动面第 4 条与 §6。）
  - **D4（2026-12-03 用户修订）**：WS 自报 client-type 按认证形态区分——apiKey/jwt 走网关后台认证恒为服务账号，默认自报 `agentbot`（非人类主体）；persistentToken 为人类账号，固定 `text`（desktop 终端主体），assistant 主体必须持 tyac- 凭证。后端取证见速查表第 2 行。
  - **D5（2026-12-03 概念澄清；同日两轮用户网关事实补充后定案方向）**：慧码至一融合网关只有两种认证机制——用户会话令牌（persistentToken 换取 accessToken）与后台认证（apiKey/jwt），**tyac- 不是网关认证机制**，是后端应用层凭证。**用户确认的网关事实**：①网关透传 Authorization 头，认证逻辑独立于 dev 后端，tyac- 单独过不了网关；②**网关支持 `__TOKEN__` query 认证**；③**设计上不允许直连后台服务**，tyac- 形态一律经网关部署。**由此定案的传输方向（待 C-4 实测确认）**：协同 WS 用 `Authorization: Bearer tyac-` + `__TOKEN__=<网关凭证>` query——网关按 query 认证放行并透传 Authorization，后端 WS 凭证分支**优先于**网关身份分支（`services/client/service.py:1678-1683`，注释明确"凭凭证建连不依赖网关注入的登录头"，身份取 `credential_principal.owner_user_id`），tyac- 生效。REST 侧仍受网关身份头压制（auth/utils.py:79-80），tyac- 形态的 REST 调用（如 task_result 回报）身份走网关凭证主体，需 C-4 确认主体一致性策略。
  - **D5 落地补记（2026-12-03，SDK 传输层已统一 Bearer 头）**：Java SDK（提交 `64b82bd`）与 Python SDK（提交 `3ee5831`，Phase 23）已将对话 WS 与协同 WS 握手统一为 `Authorization: Bearer` 头鉴权，**移除 `__TOKEN__` query**——依据本机融合网关实测（R5 D-WS / AL-4 环境）：网关 ssoauth 对 WS 握手只认 Bearer 头，未带头时 302 重定向登录页（SDK 侧表现为 403）；后端身份解析只读 headers，query 无消费点，保留徒增令牌进入访问/代理日志与 URL 留存的泄漏面。此前"用户确认网关支持 `__TOKEN__` query 认证"的口径与 WS 握手实测不符（query 认证能力可能仅覆盖 HTTP 下载类端点），以实测为准。**对本计划的影响**：D5 原"WS query+header 双凭证"传输方向中 query 通道已不存在，tyac- 形态经网关的传输组合**需 C-4 重新取证**（候选：网关凭证走 Bearer 头 + tyac- 走独立头/其他通道，或网关侧为 tyac- 提供放行口径）；C-4 未确认前 PN-B 不得按原双凭证方向实现传输层。显式 `credentialHeaders` 中的 Authorization 优先于 SDK 自动注入（Java/Python 一致），为 PN-B 保留凭证注入扩展点。Electron 因浏览器 WebSocket API 无法自定义请求头仍用 query，不在本次收敛范围。
  - **D5 事实补记二（2026-12-03，用户澄清：网关透传自定义 `X-Taiyi-*` 请求头）**：独立头候选方案的**最大前提风险解除**——网关凭证走 `Authorization: Bearer` 过认证，tyac- 走独立头（如 `X-Taiyi-Principal-Credential`，命名待后端定）透传到后端，传输组合成立。**C-4① 由此收敛为独立头方案**，剩余待办不再是"找可行通道"，而是后端消费点改造与端到端实测（见 C-4 更新与 §6.1 改动面盘点）。注意：透传≠消费——后端 WS 凭证分支（service.py:1811-1830）与 REST 凭证分支（auth/utils.py:77-85）现状均只读 Authorization，**独立头在后端无消费点，须后端先行改造**，SDK 侧传输层零改动（credentialHeaders 扩展点现成）。
- 权威来源：`../taiyiflow-dev` 后端代码（本计划所有协议字段均已逐行核实，行号见各 Phase）。

---

## 0. 总览与批次依赖

```mermaid
graph LR
    A["PN-A 通知接收与 task_result 对账（P-2）"] --> C["PN-C todo 能力与执行分支（P-3）"]
    B["PN-B tyac 凭证与主体身份（P-1）"] --> C
    B --> D["PN-D todos 派发与通知策略（P-4 首期）"]
    E["PN-E 文档修正与 S 系列并入（P-5/P-6）"]
    D --> F["PN-D2 通知发送通道（2026-12-10 已实施）"]
```

- **PN-A 独立可做，最先实施**（修复高危静默丢失，不依赖身份改造）。
- PN-B 与 PN-A 无代码耦合，可并行开发，但建议串行合入以便回归定位。
- PN-C 依赖 PN-B（无 assistant 主体则声明了能力也收不到合法 todo）。
- PN-D 首期依赖 PN-B；其中 **tyac- 白名单口径为外部确认项**（见 §4 确认清单 C-2），未确认前该部分仅交付客户端方法 + 明确错误语义，不做绕过。
- PN-E 无依赖，随任一批次顺带合入。
- P-5（Schedule notice/voice_broadcast）**不在本计划实施**，并入 `review-taiyiflowJavaSdk-schedule-security-gap.prompt.md` S 系列追踪（该报告需补登记一条）。

### 后端权威事实速查（实施时以此为准，不再依赖审查报告转述）

| 事实 | 后端位置 |
|------|---------|
| WS 建连裁决：tyac- 凭证唯一确定主体，client_type 跟随主体 kind；非凭证自报 assistant/agentbot 且非服务账号 → 拒绝建连 | `client/service.py:1678-1760` |
| apiKey/jwt 经网关解析恒为服务账号（`is_service_account=True`）；服务账号连接即 agentbot 主体（自报 assistant 也放行）；persistentToken 为人类账号，只能 desktop 终端主体 | `auth/utils.py:210/219`、`client/service.py:1855-1867` |
| `connection.ready` 回包含 **`principal_id`** 与协商后 `capabilities` | `client/service.py:644-657` |
| tyac- REST 白名单：`/run/`、`/sessions`、`/agents/flows/`、`/agents/download/`、`/agents/client/call/`、`/agents/client/collaborations`；显式拒绝 `/run/tool-calls/` 前缀与 `/tool-results` 后缀 | `auth/utils.py:61-100` |
| tyac- 身份解析：assistant → 所有者本人账号；agentbot → 服务账号 | `auth/utils.py` `_principal_credential_loginuser` |
| todo 双重门禁：目标 kind ∈ {assistant, agentbot}；非 user 来源要求 `task.todo.v1` 能力 | `client_task_tools.py:1497`、`service.py:100-104` |
| todo 派发 command_payload：`schema_version=1, prompt, request_mode, flow_id, target_principal_id, notify_on_terminal=true` | `client_task_tools.py:1550-1571` |
| 排队补投按 `TASK_KIND_CAPABILITIES` 过滤 + `principal_id` 匹配连接 | `service.py:1986-2003` |
| 通知投递 payload：`notification_id/delivery_id/sender_principal_id/sender_kind/sender_display_name/intent/payload/title/content/...` | `client/notifications.py:76-110` |
| `task_result` 通知 payload：`task_id/task_kind/status/correlation_id/source_session_id/executor_principal_id`，dedup_key=`collaboration-task:{id}:terminal` | `service.py:3267-3320` |
| 任务详情只读对账：`GET /agents/client/collaborations/{task_id}`（tyac- 白名单内，owner 校验） | `agent_client.py:1334-1352` |
| todos REST：`POST /agents/client/principals/todos`（ClientTodoCreate），源主体固定为调用者人类默认主体 | `agent_principal_client.py:147-190` |
| notification-policy REST：`GET/PUT /agents/client/principals/{id}/notification-policy` | `agent_principal_client.py:83-134` |

> **口径定案（2026-12-08 代码核实）：来源主体 = 凭证身份服务端解析，请求体不可自报。**
> - todos 派发：`create_client_todo` 以 `resolve_human_principal(current_user.userid, is_service_account=False)` 服务端解析来源主体（`agent_principal_client.py:163`），`ClientTodoCreate` 请求体**无任何来源主体字段**，调用方无法自报或伪造。
> - 协同任务创建：`create_agent_client_collaboration` 服务端固定 `source_principal_type="user"` + `source_principal_id=current_user.userid`（`agent_client.py:1289`），两条派发通道口径统一。
> - SDK 结论：`PrincipalClient.TodoCreate` 现有字段面与后端 Pydantic 逐一对照无缺口，**不得增加来源主体参数**——零改动即正确；与 R-4 验收（R4-1b source_principal_id=root 桌面默认主体）及 S-7「调用者身份」语义一致。全仓回归 1133 tests BUILD SUCCESS（2026-12-08）。
> - 区分（chat 通道，2026-12-08 逐行核实 `process.py:628-663`）：`principal_id`（会话归属主体）与 `actor_principal_id`（发起主体）均为**可显式声明**字段（PN-B 已落地 Builder 静态默认 + 每请求优先），但**声明≠自报生效**——服务端逐一校验归属当前账号（`owner_user_id != current_user.userid` 即拒绝，防冒充他人主体写入消息/会话归属），actor ≠ principal 时另需 `ensure_principal_delivery_allowed` 派发准入，跨账号审批未过即拒绝；未声明时服务端按凭证身份回落 `resolve_human_principal`。与本条「来源主体不可自报」不冲突——派发通道（todos/协同任务）的来源主体是**审计身份**，请求体无字段、完全服务端解析；chat 通道的主体字段是**发起意图/归属声明**，可声明但受账号归属与准入校验约束，非自由伪造。

---

## 1. Phase PN-A：通知接收装配与 task_result 自动对账（P-2，D2=B）

> **状态：SDK 侧已实施（2026-12-03）**。落地形态与本节改动面一致：
> - `WorkerHook.onNotification(JsonNode delivery)` default 空实现（payload 原文，不新造协议 record）。
> - `DigitalWorker.onNotification`（包内方法，便于测试直调）：逐 Hook 调用并隔离异常（失败 Hook 走其余 Hook 的 `onError("notification", …)`），随后驱动对账；装配链 `.onNotification(this::onNotification)`。
> - `TaskResultReconciler`（worker 包内新类）：intent=task_result + payload.task_id 非空触发；三档——a 命中执行注册表（`TaskExecutor.stateOfTaskId`，新增包内只读探针）→ 只读 `GET /api/v1/agents/client/collaborations/{task_id}`（经 CollaborationTaskClient/WorkerRestClient，tyac- 白名单覆盖），平台终态与本地不一致仅 warn + `onError("task-result-reconcile", …)`，零写调用；b 来源方派发登记留待 PN-D（本期无登记面，注释明示）；c 未知 taskId 仅 debug、零平台调用。幂等：插件层 delivery_id 去重 + 对账层 task_id+status 去重（LRU 1000）；GET 失败 60s 短冷却（冷却期新投递不重试，冷却后放行），失败不影响 ack。平台状态映射与 TaskExecutor.reconcile 快照口径一致（success/failed/offline/timeout/expired/cancelled）。
> - 重启补投：`connection.ready` 回调内新增 `fetchRecentNotifications(50, null)`（best-effort，失败仅 warn）——取证发现原计划"现有链路已具备"表述不准确：插件有方法但 DigitalWorker 从未调用，本次补上装配。
> - 测试：新增 `DigitalWorkerNotificationTest` 9 项（payload 原文透传、命中在途仅一次 GET + task_id+status 去重、终态不一致告警零写（RecordingReporter 反证零交互 + 本地状态不变断言）、未知 taskId 零调用、缺 task_id 忽略、GET 失败不抛 + 冷却、零 Hook 对账仍工作、Hook 抛错 onError("notification") 且其余 Hook/对账不受影响、插件 handleMessage 端到端 + delivery_id 去重）。worker 模块 132 tests 全绿；全仓回归 999 tests BUILD SUCCESS（core 632 / collaboration 47 / plugins 126 / browser 16 / worker 132 / starter 32 / examples 14，0 failures 0 errors）。
> - 文档：docs/collaboration.md 通知语义节 + docs/digital-worker.md WorkerHook/通知对账节已同步。
> - 真实验收 R-5 已于 2026-12-05 收口（19/19 PASS × 2 轮，报告 acceptance-taiyiflowJavaSdk-pna-r5-real-platform.prompt.md）：真实 task_result 投递经 S-14 调度 notice 通道驱动（协同任务终态通知方向恒为执行→人类来源主体，智能体 worker 不在收件范围——后端既定语义，详见报告 §1）。

### 目标

DigitalWorker 不再静默丢弃通知：所有 `notification.deliver` 经 `WorkerHook.onNotification` 可观察；`intent=task_result` 且关联本 worker 派发任务的投递触发**只读终态对账**。

### 改动面

1. **`WorkerHook`** 新增扩展点（default 空实现，保持零 Hook 开箱即用）：
   ```java
   default void onNotification(JsonNode delivery) {}
   ```
   入参为后端投递 payload 原文（含 sender_kind/sender_display_name/intent/payload 等，字段见速查表）；不新造协议模型 record，保持前向兼容（与 requesterKind 保持 String 的既有决策一致）。
2. **`DigitalWorker.start()` 装配链**（现 234-262 只挂六个回调）补挂：
   ```java
   collaboration.onNotification(delivery -> {
       hooks.forEach(h -> safeInvoke(() -> h.onNotification(delivery)));
       maybeReconcileTaskResult(delivery);
   });
   ```
   Hook 异常隔离：单个 Hook 抛错走 `onError("notification", …)`，不影响其余 Hook 与 ack（ack 由 CollaborationPlugin 在 handler 前自动发出，现状保留——平台送达语义与业务处理解耦，重投靠 `fetchRecentNotifications` 兜底）。
3. **`maybeReconcileTaskResult`（新增，DigitalWorker 或独立 `TaskResultReconciler`）**：
   - 触发条件：`intent == "task_result"` 且 `payload.task_id` 非空。
   - **只读对账**：`GET /api/v1/agents/client/collaborations/{task_id}`（经 WorkerRestClient；tyac- 白名单已覆盖）。
   - 对账动作分三档：
     a. taskId 命中本 worker 在途/已归档执行（TaskExecutor/TaskExecutionState 注册表）→ 平台终态与本地状态不一致时**仅记录告警 + Hook 观察**，不取消、不重放、不改写本地执行（约束 8：状态未知不得重放副作用）。
     b. taskId 属于本 worker 作为**来源方**派发的任务（PN-D 落地后才有此类；本期先留判断钩子）→ 更新派发任务的本地终态缓存（若有）。
     c. 未知 taskId → 仅 debug 日志，不查询平台以外的任何写操作。
   - 幂等：按 `delivery_id` 去重（CollaborationPlugin 已有 `seenNotificationDeliveries`，对账层再按 `task_id+status` 去重防 recent 重投重复查询）。
   - 失败语义：对账 GET 失败（网络/403/404）只落 warn 日志，不影响通知 ack，不重试风暴（同一 task_id 失败后进入短冷却，参考现有对账实现风格）。
4. **重启补投**：`connection.ready` 后现有 `fetchRecentNotifications` 链路（CollaborationPlugin 已具备）确认在 DigitalWorker 装配后生效即可，无需新增。

### 测试（新增 `DigitalWorkerNotificationTest` + WorkerHook 对照）

- 装配后 onNotification 收到投递原文（含 sender_kind 等字段透传断言）。
- task_result 命中在途任务 → 发起且仅发起一次只读 GET；重复投递（同 delivery_id / 同 task_id+status）不重复查询。
- 平台终态与本地不一致 → 告警路径，无 cancel/report 写调用（反证：mock reporter 断言零交互）。
- 未知 taskId → 零平台调用。
- GET 失败 → 不抛出、不影响后续通知处理。
- 零 Hook 默认配置 → 通知落日志且对账仍工作（约束 2）。
- Hook 抛异常 → onError 收到 stage="notification"，其余 Hook 仍被调用。

### 验收

`./mvnw test -pl taiyiflow-sdk-worker -am` 全绿；全仓回归无新增失败。

---

## 2. Phase PN-B：tyac- 接入凭证与主体身份接通（P-1，D1=A）

> **状态：SDK 侧已实施（2026-12-03），收口前全仓回归 990 tests BUILD SUCCESS（core 632 / collaboration 47 / plugins 126 / browser 16 / worker 123 / starter 32 / examples 14，0 failures 0 errors）；真实环境冒烟 R-1/R-1b/R-2 已于 2026-12-03 全部收口（10/10 PASS，本机融合网关，harness `/tmp/tyf_pnb/PnbSmoke.java`，日志 `pnb-r1r2-real-run1.log`）。R-1b 口径经用户确认修订为「网关 JWT + agentbot tyac- 叠加」（见 §7）。冒烟环境事实三项：①网关 jwtauth `maximum_expiration=600` 校验 exp−iat 跨度且 600 整被拒（300s 通过）；②tyac- 独立头叠加后 `/config` 返回 403「接入凭证仅可用于执行协同任务」（后端白名单既定语义，SDK 已优雅降级为本地配额/WS 回退，非缺陷）；③首帧 client_type 与协同握手 client-type 是两个维度（D4）——本 Flow `supported_client_types=["desktop","web"]`，SDK 首帧默认 device 被 4003 拒绝，harness 显式 `clientType("desktop")`（与 Electron 桌面运行时一致），SDK 零改动。**
> 落地形态与改动面 §6.1 修订一致（双凭证叠加层，非第四独立形态）：
> - `WorkerAuth.withPrincipalCredential(String)` 叠加层：前缀 `tyac-` 校验（消息脱敏）、`principalCredentialHeaders()` 产出 `X-Taiyi-Principal-Credential` 独立头、网关凭证语义（accessToken/refresh/generation/executeWithRetry）全部委托底层形态；`humanAccount()` 观察面区分 persistentToken。
> - `WorkerConfig.Auth` 新增 `principal-credential-secret`（仅 secret 间接注入，D1=A）；`identity.principal-id` 显式归属覆盖；加载器未知字段拒绝并脱敏（Jackson 源片段不回显、cause 链丢弃），内联 `auth.token`/`auth.principal-credential` 反证测试防回归。
> - `CollaborationPlugin`：`clientType()` 可配置（默认 text 保持既有行为）、`principalId()` 暴露 ready 回包、独立头随握手（Bearer 不动、URL 无凭证）。
> - `DigitalWorker`：`resolveCollaborationClientType()` 按形态取默认（tyac-→assistant / apiKey/jwt→agentbot / persistentToken→固定 text，人类账号自报 assistant/agentbot 在**认证与建连之前**抛 IllegalArgumentException，零连接发起）；`sessionPrincipalId()` 请求时惰性读取（显式 identity.principal-id 优先；persistentToken 人类形态不注入）；`onKicked` 提取为包内方法，tyac- 形态 kicked reason 含"凭证"→ `onError("credential", …)` + offline，不重连风暴。
> - `TaiyiAgent.Builder`：`principalId`/`actorPrincipalId` 静态默认 + `principalIdSupplier` 惰性供给（静态默认 > 供给器 > 不注入；显式每请求值最优先）；`RequestDefaults.toBuilder()` 补齐；`newAgent` 注入 `credentialHeaders(auth.principalCredentialHeaders())` + `principalIdSupplier(this::sessionPrincipalId)`；`DigitalWorkerMain` REST 构造点同步注入独立头。
> - 测试：WorkerAuthTest +4（9）、WorkerConfigLoaderTest +4（12）、CollaborationProtocolTest +4（27）、RequestDefaultsTest +2（7）、TaiyiAgentBuilderTest +1（27）、新增 DigitalWorkerPrincipalIdentityTest 9 项（含反证：人类账号自报拒绝零连接、内联凭证拒绝、kicked 凭证语义/非凭证语义分流、惰性归属时序）。
> - deploy/worker.yml 与 docs/public/worker.yml 示例同步（注释形态，默认不启用）。

### 目标

Java 数字人可持 tyac- 凭证以 assistant/agentbot 主体上线；会话归属落到该主体；凭证不落 worker.yml 明文。

### 改动面

1. **`WorkerAuth` 新增形态**：
   ```java
   public static WorkerAuth principalCredential(String credential)
   ```
   - 校验前缀 `tyac-`（大小写按后端 `AGENT_PRINCIPAL_TOKEN_PREFIX` 对照，实施时核实常量值）；非法前缀抛 IllegalArgumentException（消息脱敏，不回显凭证）。
   - 静态形态（同 apiKey/jwt）：凭证由外部注入，SDK 不做签发/轮换（签发/重置是管理口径，需角色，见 `agent_principal_client.py:214-277`，不属 SDK 面）。
   - `toString`/日志/异常全链路脱敏（复用现有 safeError 口径）。
2. **`WorkerConfig.Auth.Type` 新增 `PRINCIPAL_CREDENTIAL`**；`DigitalWorkerMain.createAuth` 补分支：
   - 仅从 `auth.token-secret` 指向的 SecretProvider 取值（环境变量 `EnvironmentSecretProvider` 或用户自定义加密存储实现）。
   - **拒绝任何明文 token 字段**：若 worker.yml 出现内联凭证值直接报错（D1=A；加载器现无内联字段，保持并加对照测试防回归）。
   - worker.yml 示例只写 `type: principal_credential` + `token-secret: TAIYIFLOW_PRINCIPAL_CREDENTIAL`。
3. **协同 WS 握手**（`CollaborationPlugin.java:559-560` 硬编码处），`client-type` 按认证形态取默认值（2026-12-03 用户修订：**apiKey/jwt 走网关后台认证恒为服务账号，可自报 agentbot**）：
   - **apiKey/jwt**：网关解析恒为服务账号（`auth/utils.py:210/219` 强制 `is_service_account=True`），默认自报 `agentbot`；后端 `_principal_kind_for_connection`（service.py:1855-1867）对服务账号即使不自报也解析为 agentbot 主体，显式自报使语义清晰。允许 Builder 覆盖为 `assistant`（后端对服务账号自报 assistant 同样放行，解析为该服务账号名下 assistant 主体）。
   - **tyac- 凭证**：后端以凭证裁决主体、忽略自报值；SDK 默认自报 `assistant`，允许覆盖 `agentbot`（仅语义表达，实际以凭证为准）。**传输层注意（D5 事实补记二后收敛为独立头方案，2026-12-03 已实测收口）**：网关凭证走 `Authorization: Bearer` + tyac- 走独立头 `X-Taiyi-Principal-Credential`（网关透传已实测复核）；SDK 传输层零改动，后端消费点改造草案已落地并经真实网关 17/17 PASS（C-4①，见 §6.1），**本形态传输实现阻塞已解除**，PN-B 可启动；WorkerAuth 由"第四独立形态"修订为双凭证叠加层，见 §6.1。
   - **persistentToken**：人类账号（`is_service_account=False`），**固定 `text`，禁止自报 assistant/agentbot**（后端 `credential_required` 拒绝建连，service.py:1755-1756）；Builder 显式覆盖为 assistant/agentbot 时 SDK 侧直接抛 IllegalArgumentException，不发起注定失败的连接。该形态主体恒为 desktop 终端级；如需 assistant 主体须改用 tyac- 凭证。
   - `device-type` 保持 `java`（后端终端值表未知值仅影响 desktop 分支，服务账号/tyac- 分支不消费）。
4. **`connection.ready` 暴露 principalId**：`handleConnectionReady`（现 690 附近）解析 `principal_id` 存为可观察字段；`DigitalWorker` 暴露 `principalId()`（ready 前为 null）。
5. **会话归属**：
   - `TaiyiAgent.Builder` 新增 `principalId(String)` / `actorPrincipalId(String)` 默认值，注入 `ChatRequest`（字段与对照测试已齐备，仅补赋值链：Builder → RequestDefaults → 每次 chat 请求 → 恢复请求）。
   - DigitalWorker 装配：**tyac- 与 apiKey/jwt 形态**均默认把 ready 返回的 principalId 设为 agent 请求默认值（apiKey/jwt 服务账号连接同样解析出 agentbot 主体并回包 principal_id）；persistentToken 形态 ready 回包为 desktop 终端主体，**不默认注入归属**（保持现状人类默认主体语义）。**注意时序**：ready 是异步的，采用"请求发送时惰性读取"而非启动时快照，避免首条消息早于 ready 时归属丢失。
   - `worker.yml` 新增可选 `identity.principal-id`（显式覆盖，供 persistentToken 形态需指定归属等场景）；缺省按上述形态默认。
6. **凭证重置踢线**：后端重置凭证会踢连接（`connection.kicked`），现有 `onKicked → runtime.offline()` 链路保留；tyac- 为静态凭证，**不自动重连风暴**——kicked 原因含凭证失效语义时停止重试并 `onError("credential", …)` 提示外部更换凭证后重启（单实例容器由平台拉起，约束 8）。实施时核实 kicked payload 的 reason 字段取值再定判断条件；若后端无结构化 reason，则 tyac- 形态下 kicked 一律停止自动重连。

### 测试

- `WorkerAuthTest`：tyac- 前缀校验、脱敏（toString/异常消息不含凭证全文）。
- `WorkerConfigLoaderTest`：principal_credential 类型 + token-secret 解析；缺 secret 报错；明文内联拒绝（反证）。
- `CollaborationPluginTest`：tyac- 形态握手 client-type=assistant（可覆盖 agentbot）；apiKey/jwt 形态默认 agentbot（可覆盖 assistant）；persistentToken 形态固定 text，覆盖为 assistant/agentbot 抛 IllegalArgumentException（反证：零连接发起）；ready 后 principalId() 可读。
- `ChatRequest` 对照测试补 principal_id/actor_principal_id 赋值链断言（协议模型改动须同步对照单测，开发约定）。
- kicked → 停止重连 + onError；persistentToken 零配置默认行为不变（回归）。

### 验收

单测全绿 + 真实环境冒烟（见 §5 验收矩阵 R-1/R-2）。

---

## 3. Phase PN-C：todo 能力声明与执行分支（P-3）

### 目标

持 assistant/agentbot 主体的 Java worker 能收到并执行 `send_todo` 派发的 todo 任务。

### 改动面

1. **能力声明**（`CollaborationPlugin.java:48` `WORKER_CAPABILITIES`）追加 `task.todo.v1, coordination.v1`：
   - `task.todo.v1`：后端 `TASK_KIND_CAPABILITIES` 门禁与排队补投过滤均消费（`service.py:100-104、1986-2003`），必须声明。
   - `coordination.v1`：后端当前无消费点，纯前向兼容对齐 Electron，一并声明。
   - 能力串为无条件追加（所有形态统一），desktop 主体连接声明 todo 能力无副作用——后端 todo 目标校验按主体 kind 而非能力，desktop 主体本来就收不到 todo。
2. **执行分支**（`DigitalWorker.isAgentSessionTask`，现 548-551）追加 `"todo".equals(task.taskKind)`：
   - todo 的 command_payload 含 `prompt/request_mode/flow_id`（速查表），与 remote_task 同构，走既有 `AgentSessionTaskHandler` 执行链；`request_mode` 透传到 ChatRequest（核实 AgentSessionTaskHandler 现有 request_mode 处理，缺则补）。
   - `flow_id`：todo 由后端解析为目标主体绑定 flow；SDK 侧若 payload flow_id 与 agent 绑定 flow 不一致，以 payload 为准需要跨 flow 会话——**首期约束：不一致时拒绝执行并回报 failed（明确错误消息），不静默换 flow**；跨 flow 执行留待后续按需立项。
   - `notify_on_terminal=true` 由服务端消费（`service.py:3267`），SDK **不自行发终态通知**，仅照常回报任务结果（约束 7 平台权威）。
3. **taskFromPayload 显式解析**（撤销项的顺带建议）：`TaskDispatch` 补 `targetPrincipalId`、`notifyOnTerminal` 可空字段解析，仅供 Hook 观察，不参与执行决策；原始 payload 保留不变。

### 测试

- 能力串对照测试更新（与后端 `CLIENT_CAPABILITY_TODO_V1` 字符串逐一比对）。
- todo 任务经 dispatch → isAgentSessionTask=true → AgentSessionTaskHandler 执行 → 结果回报（复用现有 task handler 测试夹具）。
- flow_id 不一致 → failed 回报 + 明确错误消息（反证：不发起 chat）。
- taskFromPayload 解析 target_principal_id/notify_on_terminal；缺字段时为 null 不抛错。
- taskId 幂等/取消/暂停语义对 todo 与 remote_task 一致（复用既有测试模式）。

### 验收

单测全绿 + 真实环境 R-3（见 §5）。

> **进展（2026-12-04）：PN-C SDK 侧已实施，单测收口；真实验收 R-3 已于 2026-12-05 收口（22/22 PASS）。**
> - **能力声明**：`WORKER_CAPABILITIES` 追加 `task.todo.v1, coordination.v1`（无条件、所有形态统一），与后端 `protocol.py CLIENT_CAPABILITY_TODO_V1/COORDINATION_V1` 对照测试逐一比对（`CollaborationProtocolTest.workerCapabilitiesMatchBackendProtocolStrings`）。
> - **执行分支**：`isAgentSessionTask` 追加 `"todo"`；`SessionExecution.run` 新增 todo 分支走 `todoChatRequest(task)`——`request_mode` 显式透传 ChatRequest（chat(String) 会丢弃 request_mode 回落 RequestDefaults，此为核实后补的缺口）；非法 request_mode fail-fast（零 chat 发起），缺失时回落 agent 级 RequestDefaults（后端恒发默认 agent）。todo 不伪造 parentId/runId（无 child/source run 关联，与 dialogue_subtask 区分）。
> - **跨 flow 守卫（实施口径细化）**：新增 `AgentSessionTaskHandler.boundFlowId`（包内 setter）——DigitalWorker 构造器在显式 `defaultFlowId` 时绑定、`resolveServerDefaultFlow` 在 SERVER_DEFAULT 解析成功后绑定；execute() 入口对 todo 校验 payload flow_id ≠ 绑定 flow 即抛 IllegalArgumentException（经 TaskExecutor.completeFailure 回报 failed，明确错误消息含 cross-flow），**先于任何 agent/session 创建**。未绑定 flow（独立 handler / SERVER_DEFAULT 未解析）时 payload 保持权威，不误拒——与 remote_task 既有语义一致。原计划表述"与 agent 绑定 flow 比对"在实现上不可行（agentFactory 按 payload flowId 建 agent，二者恒等），故以 worker 级绑定 flow 为比对基准。
> - **taskFromPayload**：`TaskDispatch` 补 `targetPrincipalId`（String 可空）/`notifyOnTerminal`（Boolean 可空，false 与缺失可区分）观察字段；原始 payload 保留；notify_on_terminal 由服务端消费（service.py:3307），SDK 不自行发终态通知。
> - **测试**：协同 +3（能力串对照 / todo dispatch 解析+ack / 观察字段缺省 null）；`AgentSessionTaskHandlerTest` +6（request_mode 透传+结果 / 缺省回落 defaults / 跨 flow 拒绝反证零 chat / 未绑定不拒 / 非法 request_mode fail-fast / 取消语义与 remote_task 一致含远端 cancel 断言）；`DigitalWorkerTest` +1（todo 路由命中 AgentSessionTaskHandler 执行链）。全仓 `./mvnw test` **1053 tests，0 failures，1 skipped（既有），BUILD SUCCESS**。
> - **文档**：`docs/digital-worker.md` 新增「todo 任务接收执行（PN-C）」小节并更新边界；`docs/collaboration.md` 能力串同步。
> - **真实验收 R-3 已于 2026-12-05 收口（22/22 PASS × A/B 两轮）**，报告 `acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md`；SDK 零改动零缺陷。前置发现并登记后端缺陷 **D-TOOLREC-DICT**（`save_tool_call_record` 的 `model_copy` 共享 `_sa_instance_state`，dict→str 序列化后 SQLAlchemy flush 仍取原始 dict → 服务端内置工具记录首次 INSERT 抛 `cannot adapt type 'dict'`、`tool_call_status` 不发布；派发先于保存故 todo 任务本体不受影响）。harness 改以平台协同任务列表 REST 权威提取 taskId，观察类断言降级 OBS；后端缺陷登记修复方向待后端团队处理，不擅自修改活跃分支。**【2026-12-05 更新：后端已修复（taiyiflow-dev `d03ccdaa98`），SDK 侧复验 10/10 PASS，缺陷闭环，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`】**

> **增补实施（2026-12-08）：todo 调用者身份转发（actor_principal_id，sameOwnerProbe 只读同账号探针）——SDK 侧已实施，单测收口；~~跨账号形态待后端确认（C-5）~~ C-5 已于 2026-12-10 关闭（恒不转发为后端反冒充设计终态口径，见 §6）；~~真实验收待执行~~ **真实验收已于 2026-12-12 收口（28/28 PASS × 2 轮，报告 `acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md`，SDK 零改动零缺陷；P 系列全部真实验收收口）**。**
> - **动机**：S-7「调用者身份」语义收口后，todo 执行侧补齐发起主体归属——agent 主体派发的 todo 在目标 worker 执行时，chat 请求应把派发方主体声明为 `actor_principal_id`（后端 `process.py:628-663` 校验归属后落库），否则 run 归属回落会话主体、丢失「谁发起」的审计信息。与 §0 口径定案一致：**声明≠自报生效**，服务端仍是归属与准入的权威。
> - **协议层（CollaborationPlugin.taskFromPayload）**：补解析派发 payload **顶层** `source_principal_type`/`source_principal_id`（后端 `_build_dispatch_payload` 顶层字段）→ `TaskDispatch.sourcePrincipalType/sourcePrincipalId` 可空观察字段。**关键口径**：仅 `source_principal_type=agent` 形态的 `source_principal_id` 是真实主体 ID；`user` 形态携带的是裸 userid（create_task 归一化），**绝不可当主体 ID 转发**。缺字段为 null 不抛错，原始 payload 保留。
> - **执行层（AgentSessionTaskHandler.todoChatRequest）**：新增包内 `sessionPrincipalIdSupplier`（惰性读本 worker 会话主体）与 `sameOwnerProbe`（`Function<TaskDispatch, Boolean>`：TRUE=同账号可转发 / FALSE=跨账号绝不转发 / null=未知不转发不阻塞）两个接线点，默认均为「不注入」保持既有行为。转发条件全部满足才 `setActorPrincipalId`：①type=agent 且 id 非空；②actor ≠ 本 worker 会话主体（自身派发跳过探针与注入，后端默认归属已正确）；③探针返回 TRUE。探针抛异常按 null 处理（归属尽力而为，**绝不因探针失败而使任务失败**）；未转发时 log.info 留痕，后端回落会话主体归属。
> - **装配层（DigitalWorker）**：接线 `sessionPrincipalIdSupplier(this::sessionPrincipalId)`；`sameOwnerProbe` 实现为**两步只读平台取证**（经 CollaborationTaskClient，GET 均在 tyac- REST 白名单内，零写调用）：① GET 本任务平台记录 `/agents/client/collaborations/{taskId}`——`owner_user_id` 非空且记录的 `source_principal_*` 与派发 payload 一致（不一致即 payload 不可信，返回 null）；② GET 任务列表（limit=100）找「来源主体作为**执行方** principal_id 且 owner 同账号」的任务记录——执行方归属由平台分配不可自报，以此证明来源主体属于本 worker 账号。任何一步失败/无证据 → null（不注入）。**SDK 绝不从 ID 形态猜测归属**。
> - **测试（+8，全仓 1133 tests BUILD SUCCESS，2026-12-08 复跑确认）**：`AgentSessionTaskHandlerTest` 59→65（+6：同账号 TRUE 转发 / 跨账号 FALSE 与未知 null 均不转发（反证）/ user 形态即使探针 TRUE 也不转发（反证）/ 自身派发跳过探针与注入 / 未接线探针保持既有不注入 / 探针抛异常不阻塞执行）；`CollaborationProtocolTest` +2（顶层 caller identity 解析 / 缺省 null 且 user 形态原样保留）。
> - **边界与待办**：跨账号 agentbot 派发形态当前**恒不转发**（探针只认「同账号执行方证据」；~~跨账号归属证明口径待后端确认，登记 C-5~~ **C-5 已于 2026-12-10 关闭：恒不转发为后端反冒充设计终态口径，审计经任务记录 source_principal_* 追溯，见 §6**）；~~真实平台验收待执行~~ **真实验收已于 2026-12-12 收口（28/28 PASS × 2 轮）**：A 轮同账号 assistant web chat 派 todo → agentbot worker 执行，执行会话 `actor_principal_id` 平台落库为 assistant 主体（探针 TRUE → 注入 → 后端归属校验放行）；B 轮人类桌面 web chat 派发 → 探针无执行方归属证据返回 null → 不注入（worker 日志留痕），actor 回落 agentbot 会话主体；C 轮 assistant 自派自 → source==会话主体跳过探针与注入。**口径修正（真实取证）**：后端 `send_todo`/`dispatch_todo_task` 的 `source_principal_type` 缺省恒为 `agent`——人类桌面 web chat 的来源主体是 desktop 默认主体 ID（真实 principal id，agent 形态），「user 形态裸 userid」仅出现在其他派发路径；跨账号/无证据反证点在**探针结果**（null → 不注入）而非来源形态字段。报告 `acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md`，SDK 零改动零缺陷。不改动 PN-D 派发面（TodoCreate 仍无来源主体字段，禁令不变）。

---

## 4. Phase PN-D：todos 派发与通知策略客户端（P-4 首期，D3=A）

### 目标

Java 侧具备"向其他主体派待办"、"读写自身通知策略"与"主动发送主体通知"的 REST 客户端面。

### 改动面

1. **`ClientDirectoryClient`（core/transport/rest）扩展**（或按现有客户端拆分惯例新建 `PrincipalClient`，实施时按 EcosystemClientsTest 组织方式定）：
   - `createTodo(ClientTodoCreate)` → `POST /api/v1/agents/client/principals/todos`；请求字段与后端 Pydantic 一一对照：`target_principal_id, prompt, flow_id?, request_mode="agent", expires_in_seconds?, delivery_policy="queue_until_online", idempotency_key?`。
   - `getNotificationPolicy(principalId)` / `updateNotificationPolicy(principalId, reachability)` → `GET/PUT /api/v1/agents/client/principals/{id}/notification-policy`。
   - 错误语义映射：409 → 幂等冲突（idempotency_key 重复）、403 → 派发准入拒绝（跨账号审批/仅 owner 可派 assistant）、400 → 目标未接入/离线（fail_if_offline）；异常消息透传后端 detail，不自行编造。
2. **DigitalWorker 派发面**：暴露 `dispatchTodo(...)` 薄封装（走 WorkerRestClient，复用 worker 认证），派发结果 taskId 记入本地派发登记（供 PN-A 对账 b 档消费）；登记仅内存 + 最小执行状态，不落权威结果（约束 10）。
3. **tyac- 白名单限制（外部确认项 C-2）**：`/agents/client/principals/*` 当前**不在** tyac- REST 白名单（`auth/utils.py:66-73`），tyac- 形态调用 todos/policy 会 403。SDK 侧：
   - 不绕过、不换通道；tyac- 形态下调用直接抛出带明确指引的异常（"接入凭证无权调用该接口，需后端开放口径或使用账号凭证"）。
   - apiKey/jwt/persistentToken（账号身份）形态下功能完整可用——**首期真实验收用账号凭证形态**。
4. **通知发送通道（PN-D2，已实施）**：后端已落地 `POST /api/v1/agents/client/principals/notices`（2026-12-10，C-1 收口）。SDK 侧 `PrincipalClient.createNotice(NoticeCreate)` 薄包装 + `DigitalWorker.sendNotice(...)` 暴露入口；请求字段与后端 `ClientNoticeCreate` 逐一对照（`target_principal_id`/`text` 必填，`intent`/`channel`/`title`/`ttl_seconds`/`dedup_key`/`correlation_id`/`deliver_when_offline` 可选），可选字段缺省不发送由后端默认（intent=info、channel=auto、ttl=86400、离线排队开）；sender 由后端 `resolve_human_principal` 固定，SDK 永不发送来源主体。本地预检 intent 枚举（info/reminder/task_result/ask/report）、channel（auto/desktop_ws/voice/inbox）、ttl 范围（1..31536000），非法值在任何 HTTP 之前抛 IllegalArgumentException。跨账号审批、免打扰、频控、dedup 幂等、通道选择全部由后端通知服务裁决，SDK 零本地策略。通知无任务生命周期，不登记派发状态、不参与 task_result 对账。tyac- 形态与 C-2 同一边界（本地拒绝、零 HTTP）。

### 测试

- 请求/响应模型对照测试（字段名与后端 Pydantic 逐一比对，含默认值）。
- 409/403/400 错误映射；idempotency_key 透传。
- tyac- 形态调用 → 明确异常（反证：零 HTTP 请求发出）。
- 派发登记 → PN-A 对账 b 档联动测试。

### 验收

单测全绿 + 真实环境 R-4（账号凭证形态）。

> **SDK 侧已实施（2026-12-04）**：
> - **PrincipalClient**（core/transport/rest 新建，按 EcosystemClientsTest 组织）：`createTodo(TodoCreate)` → `POST /agents/client/principals/todos`（字段与 ClientTodoCreate:143 逐一对照，可选字段缺省不发送；本地预检 delivery_policy/expires_in_seconds 1..86400）；`getNotificationPolicy`/`updateNotificationPolicy` → `GET/PUT .../{id}/notification-policy`（NotificationPolicy 本地校验镜像 validate_reachability:598：channels 非空子集、preferred auto/三通道、quiet_hours HH:MM-HH:MM 时钟校验、限频 1..60，缺省 preferred=auto/quiet_hours 显式 null/限频 20）。409/403/400 透传后端 detail（RestException.getDetailCode）。
> - **DigitalWorker 派发面**：`principals()`/`dispatchTodo(TodoCreate)`/`dispatchedTodoStatus(taskId)`；派发 taskId 记入 **TodoDispatchRegistry**（worker 包内新类，内存 LRU 1000，约束 10 不落盘不重放）；**PN-A 对账 b 档激活**——TaskResultReconciler 新增 dispatchRegistry 构造参数，未知本地执行的 taskId 命中派发登记时以通知 payload 为平台终态权威只更新本地缓存（零平台调用），档 a/档 c 语义不变。
> - **tyac- 边界（C-2）**：已核实后端白名单（services/auth/utils.py:67-74）不含 `/agents/client/principals`；tyac- 叠加形态调用 `principals()`/`dispatchTodo()` 本地抛 IllegalStateException 带指引（零 HTTP 请求，反证测试留存），不绕过不换通道。
> - **S-14 随批实施**：ScheduleTools CREATE_FIELDS/schema 补 `action_kind/notice_payload`；notice_payload 归一化以后端**实际消费键**为准（router.py `_route_to_principal_notice`：text/target_principal_id/title/channel/intent/ttl_seconds/deliver_when_offline/dedup_key；channel/intent 枚举与 create_principal_notice 一致，未知键丢弃）；prompt 缺省回填通知文本（后端非空约束）；update 切换 action_kind 读已存任务校验（切回 agent_prompt 清 notice_payload 并回填已存 prompt）；ScheduleRoute 增可空 `principalId` 第四组件（三参构造器/worker() 工厂保持兼容），applyRoute 注入 `principal_id`，工具参数不可伪造。
> - **测试**：PrincipalClientTest 6 项（字段对照/默认值/409/403/400 映射/本地预检零请求/路径编码）+ DigitalWorkerTodoDispatchTest 3 项（派发登记→b 档联动零平台调用/tyac- 拒绝零请求反证/账号凭证 policy 读写）+ ScheduleToolsTest 新增 10 项（notice/voice_broadcast 创建、payload 归一化与未知键丢弃、7 类非法 payload 零副作用、principal_id 路由注入与伪造拒绝、update 三向切换）；全仓 1071 tests BUILD SUCCESS。
> - **文档**：digital-worker.md 新增「todos 派发与通知策略（PN-D 首期）」章节并更新边界；plugins.md ScheduleTools 段补可信路由与 S-14 说明。
> - **待办**：~~真实验收 R-4（账号凭证形态）待执行~~ **R-4 已于 2026-12-04 收口 12/12 PASS**（报告 acceptance-taiyiflowJavaSdk-pnd-r4-real-platform.prompt.md）；~~C-1（PN-D2 通知发送）~~ **C-1 已于 2026-12-10 收口（PN-D2 已实施，见 §4 改动面第 4 条）**；C-2（tyac- 白名单扩展）后端已答复倾向不扩展（设计原则口径，见 §6），仅剩最终排期确认。
> - **D-RESULT-THINK 修复（2026-12-04，R-4 后续发现）**：`AgentSessionTaskHandler` 终态 `result_payload.text` 原样累积 `data.chunk`（含后端流内 `<tag>thinking</tag>` 推理块），经平台 task_result 通知逐字外泄给接收方。修复：新增包内 `stripThinking`（镜像 CLI `splitThinkingContent` 语义——多段/未闭合 think 块全剥离、可见段 trim 后空行连接），`run()` 终态与 `watchAdoptedOutcome` 收养终态两处回报统一走 `visibleResultText()`；流式观察（StreamHook）不受影响。新增单测 3 项（剥离语义含无标签反证 / todo 端到端 SSE 夹具 / 收养 resume 端到端），全仓回归 BUILD SUCCESS。
> - **来源主体口径复核（2026-12-08，防回归依据）**：再次逐行核实 `create_client_todo`（`agent_principal_client.py:156-199`）与 `create_agent_client_collaboration`（`agent_client.py:1289`）——来源主体均由 REST 凭证身份服务端解析、请求体不可自报（详见 §0 速查表后口径定案）。`PrincipalClient.TodoCreate` 字段面与后端逐一对照无缺口，**不新增来源主体参数**；`actor_principal_id` 赋值链（ChatRequest ↔ RequestDefaults ↔ Builder）与后端校验语义（`process.py:619-663`）亦核实对齐。SDK 零改动零缺陷，全仓 1133 tests BUILD SUCCESS。

---

## 5. Phase PN-E：文档与追踪对齐（P-5/P-6）

1. **P-6**：`docs/skills.md:172` 缓存键描述修正为实际实现（`flowId + "\0" + sessionId` 合成 principal，`AgentSessionImpl:559-561`），删除"调用方 principal"表述。
   > **已完成（2026-12-04）**：`docs/skills.md` §6 缓存条目改为如实描述——默认装配下 principal 为 `flowId + sessionId` 合成隔离键（`SkillQuery`），非平台主体 ID；自定义 `SkillProvider` 可传真实主体 ID。实现零改动；P 系列审查报告 P-6 已标注修正闭环。
2. **P-5**：在 `review-taiyiflowJavaSdk-schedule-security-gap.prompt.md` 差距清单补登记一条（S-14：ScheduleTools 不支持 notice/voice_broadcast 调度，CREATE_FIELDS 缺 action_kind/notice_payload/principal_id，ScheduleRoute 无 principal 维度，后端 `router.py:90`），标注"源自 P 系列审查 P-5，并入 S 系列追踪"；本计划不实施。
   > **已完成（2026-12-04）**：S 系列报告已登记 S-14（含整改方向、随 PN-D 实施不单独排期）与证据索引行；后端引用复核修正为 `services/schedule/router.py:92-93`（原记 router.py:90）；整改顺序补第 6 条；P 系列审查报告 P-5 已标注并入闭环。
3. **文档新增**：`docs/digital-worker.md` 补 principal_credential 配置段（仅 token-secret 注入示例）、principalId 归属说明、todo 任务支持说明；`docs/collaboration.md` 补通知接收/对账语义与 capabilities 变更。
   > **进展（2026-12-04）**：概念文档段已补——`docs/digital-worker.md` 新增「协同主体身份（PN-B）」章节（三类主体定义表：desktop/assistant 后台数字助理/agentbot 智能体机器人含代表人与独立服务两形态、tyac- 双凭证叠加与 D1=A 注入约束、principalId 惰性归属、worker.yml 配置示例、PN-C/PN-D 未实施边界），Builder 表补 `collaborationClientType`/`principalId` 两行，实例方法补 `principalId()`；`docs/deployment.md` 键树补 `auth.principal-credential-secret` 与 `identity.principal-id`。todo 任务支持说明待 PN-C 实施后补；collaboration.md 通知语义已在 PN-A 时补齐。
4. **AGENTS.md**：登记本计划文件；实施完成后按惯例更新状态。

---

## 6. 外部确认清单（阻塞项显式管理）

| 编号 | 事项 | 阻塞范围 | 口径 |
|------|------|---------|------|
| C-1 | assistant 主体 REST 通知创建口径（D3=A） | PN-D2 通知发送 | **✅ 2026-12-10 已收口**：后端落地 `POST /api/v1/agents/client/principals/notices`（sender 由 `resolve_human_principal` 固定、intent/channel/ttl 校验、跨账号审批、dedup_key 幂等、频控、离线排队），SDK 侧 `PrincipalClient.createNotice` + `DigitalWorker.sendNotice` 已实施（单测 7 项：字段对照含默认值缺省反证 / 本地预检零 HTTP / 403·404·400 detail 透传 / dedup 同 ID / tyac- 本地拒绝） |
| C-2 | tyac- 白名单是否扩展覆盖 `/agents/client/principals/todos` 与 notification-policy | PN-D 的 tyac- 形态可用性 | **后端已答复（2026-12-10）：倾向选项 C 维持不扩展，且为设计原则而非临时限制**——todos REST 是「人派发」语义（source 硬编码 `resolve_human_principal`），主体凭证只做执行、授权动作由账号凭证发起；`ensure_principal_delivery_allowed` 跨账号审批在任何凭证形态下都生效（Q3 已锁定）。SDK 维持本地拒绝（零 HTTP），文档已按设计口径标注；剩余仅最终排期确认（大概率维持现状）。若产品未来要求 agentbot 自主派发，正确路径是后端新增主体语义派发入口，而非放行现有 `/todos` |
| C-3 | ~~`connection.kicked` 凭证失效 reason 的结构化取值~~ **已闭环（2026-12-05，随 R-6 真实验收）** | PN-B §2.6 判断条件 | 后端无结构化 reason（`kick_principal_connections(reason="接入凭证已重置")` 为自由文本，R-6 报告 §后端语义核实），按既定兜底口径实施：tyac- 形态 kicked reason 含「凭证」→ `onError("credential")` + offline 停自动重连；R-6 真实验收 24/24 PASS × 2 轮实证（报告 acceptance-taiyiflowJavaSdk-pnb-r6-real-platform.prompt.md），无需后端扩展 |
| C-5 | 跨账号 agentbot 派发 todo 时来源主体的归属证明口径（2026-12-08 登记） | PN-C 增补「调用者身份转发」的跨账号形态 | **✅ 2026-12-10 已关闭（后端答复 Q1=B）**：不存在跨账号归属查询接口，且为**反冒充设计的终态口径而非能力缺口**——`actor_principal_id` 校验依据执行方凭证账号（`process.py:647-663`），任何可转发的证明材料都无法通过跨账号校验；actor ≠ principal 还强制走派发准入。「谁发起」审计经协同任务记录 `source_principal_type/source_principal_id` 完整保留（任务详情/列表 REST 可查），丢失的只是执行会话消息级 actor 归属，产品可接受。SDK `sameOwnerProbe` 维持现状（同账号转发仍有价值），恒不转发为终态；文档已更新，无需等后端排期 |
| C-4 | **tyac- 经网关传输组合的定案与实测**（演进：D5 原 query+header 双凭证 → 2026-12-03 落地补记否定 query 通道 → **同日事实补记二收敛为独立头方案** → **同日 ①②③ 全部收口：后端改造草案落地 + 真实网关端到端 17/17 PASS，见 §6.1 实测记录**；③ 按方案 a 实施并实测验证，头名 `X-Taiyi-Principal-Credential` 实测生效；**后端已于 2026-12-03 提交入库 `22218529eb`，C-4 全部待办闭环**）。原验证项（已完成）：① **独立头方案端到端实测**——`Authorization: Bearer <网关凭证>` + `X-Taiyi-Principal-Credential: tyac-...`（头名待后端定）经网关 WS 握手与 REST 各一轮，确认头到达后端且凭证分支命中（**前提：后端消费点改造先行**，现状两分支均只读 Authorization，独立头无消费点，改动面见 §6.1）；② 网关认证时是否仍注入 `X-Credential-*` 头及其对 WS 凭证分支的影响（WS 凭证分支优先语义已核实不受影响，实测复核即可）；③ REST 侧网关身份头压制（auth/utils.py:79-80）的处理口径二选一——**方案 a**：独立头分支豁免网关头压制（tyac- 主体优先，路径白名单与人工操作拒绝清单保留；安全含义：过网关请求可用独立头声明主体，需后端团队确认接受）；**方案 b**：REST 不改，tyac- worker 的 REST 回报落网关凭证主体，确认该主体与 tyac- 主体 owner 一致时的对账/审计口径，不一致时网关凭证选用主体 owner 的会话令牌 | ~~PN-B 传输实现阻塞~~ **已解除（2026-12-03）**：①17/17 PASS、②网关仅注入 X-Credential-* 且凭证分支优先不受影响（W1/W3 实证）、③方案 a 实测生效——REST 回报身份落 tyac- 主体账号（R8 反证 3117→7），R-2/R-6 按主体账号口径断言；PN-B 可启动（SDK 传输层零改动，装配层改动面见 §6.1） | 本机融合网关实测（AL-4 同款环境）。后端代码事实已核实：WS `_resolve_credential_principal` 命中即走 `get_loginuser_by_userid(owner_user_id)`，**不依赖网关登录头**（service.py:1678-1683 注释明示）；`get_websocket_loginuser` 让位网关头仅发生在凭证分支未命中时。R5 D-WS"WS 只认 Authorization"结论**恢复有效**（本机实测：未带 Bearer 头 302→登录页）。**网关透传 `X-Taiyi-*` 为用户澄清事实（2026-12-03），①实测时一并复核** |

### 6.1 C-4 独立头方案改动面盘点（2026-12-03，三侧代码核实）

> **实施状态（2026-12-03 落地；2026-12-04 后端已提交入库）**：后端改造已按推荐口径提交 taiyiflow-dev（`22218529eb` feat(agent_principal): 接入凭证新增独立头 X-Taiyi-Principal-Credential 通道；后续增量 `b6fcfb2ef4` feat(auth): 接入凭证 REST 白名单精确放行 /config——PN-B 冒烟观察②「tyac- 叠加后 /config 403」的降级路径自此不再触发，SDK 优雅降级逻辑保留无害）：头名定为 `X-Taiyi-Principal-Credential`（constants.py `X_TAIYI_PRINCIPAL_CREDENTIAL_HEADER`）；REST 按**方案 a**（独立头命中 tyac- 即优先且豁免网关头压制，路径白名单/人工拒绝清单保留）；WS `_resolve_credential_principal` 复用 `extract_principal_credential`（独立头优先→Authorization 原通道含裸凭证兼容）；独立头非 tyac- 值忽略回落。测试：REST 侧 +5（独立头优先/大小写/非 tyac- 回落/网关身份豁免/人工路由仍 403）28/28 过；WS 侧 +1（网关 JWT+身份头+独立头组合建连、误放非 tyac- 值回落拒绝）93/93 过；client 全目录 249/249、base/tests auth 相关 117/117 过；ruff 改动文件零新增告警。**待办（已闭环 2026-12-04）**：~~后端团队对头名与方案 a 安全口径的正式确认、提交入库~~——已提交 `22218529eb`（头名 `X-Taiyi-Principal-Credential`、方案 a 口径随代码入库）。

> **C-4① 真实网关端到端实测（2026-12-03，本机融合网关 Kong ingress :80 → 后端 :7860，后端进程已加载改造代码）——17/17 PASS，C-4① 收口**：
> 夹具：管理侧经网关创建 agentbot 主体 `C4验收机器人`（id `6af7332a-872f-529d-9138-b8908735c76f`，服务账号 100001，served_user 100000，flow 太乙智启）并签发 tyac- 凭证；网关 JWT 走 ssoauth 路由 `/taiyi/composer/api`。
> **REST 经网关 9 项**：R1b 网关 JWT+独立头访问白名单路径 200；R8 身份切换反证——同一路径仅网关 JWT 会话 total=3117（root），加独立头 total=7（100001），证明独立头豁免网关头压制且身份落主体账号；R7 小写头名 `x-taiyi-principal-credential` 同样命中（total=7）；R3 非白名单路径（agent-principals 管理面）403「无权调用该接口」；R5a 审批投票 `/run/tool-calls/.../decisions` 403（拒绝前缀）；R5b `/external/agent-loop/tool-results` 合法 body 403（拒绝后缀；注意空 body 会先被 422 参数校验拦截，须带合法 body 才能取证到 403）；R6 无效 tyac- 403「接入凭证无效或已被重置」；R4 独立头误放网关 JWT 值→忽略回落，仍按网关身份 200；R2 仅独立头无 Authorization→网关 ssoauth 302 拦截（独立头不是网关认证凭证，符合预期）。
> **WS 经网关 5 项**（websockets 探针 `/tmp/tyf_c4/ws_probe.py`）：W1 网关 JWT+独立头→`connection.ready` 且 principal_id 精确匹配 agentbot 主体；W2 仅独立头→网关 401 拒握手；W3 独立头误放网关 JWT 值→回落网关登录头落 root desktop 主体；W4 无效 tyac-→`connection.error`「接入凭证无效或已被重置」；W5 对照仅网关 JWT→root desktop 主体。
> **直连对照 5 项**（`/tmp/tyf_c4/ws_direct_probe.py` + curl）：D1/D2 直连 REST 独立头与 Bearer tyac- 原通道均 200；D3/D4/D5 直连 WS 独立头/Bearer tyac-/裸凭证三通道均 `connection.ready` 命中同一主体（裸凭证兼容保留）。
> **网关透传复核**：Kong ssoauth 插件仅注入 `X-Credential-*` 等身份头，`X-Taiyi-Principal-Credential` 原样透传到后端（W1/R8 即证据）；网关不消费该头。
> **观察项 OBS-C4-1（已定案 2026-12-03，用户明确）**：白名单前缀 `/agents/flows/` 带尾斜杠，裸列表路径 `/agents/flows`（无尾斜杠）不在白名单内——独立头访问列表接口 403，访问 `/agents/flows/{id}` 及其子路径正常。**定案：SDK 侧严格遵循服务端规范，凡列表请求一律带尾斜杠 `/agents/flows/`（307 重定向），不要求后端放宽前缀。** SDK 现状核查（2026-12-03）：现有 REST 客户端全部走 `/agents/flows/{id}/...` 子路径（SessionClient/ModelsClient/IntentionClient/ToolCallRecordClient），无裸列表调用点，现状已合规；后续 PN 系列新增列表能力时按本定案实现。
> **观察项 OBS-C4-2（已定案 2026-12-03，用户明确）**：`/sessions` 前缀虽在白名单，但路由自身要求 `taiyicomposer_chatsession` 角色，服务账号无角色→403「权限不允许」。**定案：SDK 属于 Agent 侧，会话面必须走凭证通道实际可用的 `/agents/flows/{id}/sessions`，禁止使用人类会话面 `/api/v1/sessions`。** SDK 现状核查（2026-12-03）：`SessionClient` 已固定 `/api/v1/agents/flows/{flowId}/sessions`，全仓无 `/api/v1/sessions` 调用点，现状已合规；后续 PN 系列会话相关能力一律沿用此路径。

**后端（taiyiflow-dev，核心改动面，须先行）**：
1. WS 凭证分支 `services/client/service.py:1811-1830` `_resolve_credential_principal`：新增独立头读取（头名参照 `X-Taiyi-Result-Token` 惯例，常量放 `utils/constants.py:420` 旁）；独立头命中→用之，未命中→回落现有 Authorization 逻辑（直连兼容）；**独立头分支必须校验 `tyac-` 前缀**（`AGENT_PRINCIPAL_TOKEN_PREFIX`，agent_app/utils.py:25），非 tyac- 值忽略回落，防止网关凭证误放独立头误杀建连；1678-1683 凭证分支优先语义保留不动。
2. REST 凭证分支 `services/auth/utils.py:77-85` `extract_principal_credential`：按 C-4③ 定案——方案 a 为独立头分支豁免网关头压制（白名单 `PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 与人工操作拒绝清单保留）；方案 b 不改。
3. 测试同步：`base/tests/test_principal_credential_auth.py`（`test_extract_yields_to_gateway_headers`:78、`test_api_key_security_falls_back_when_gateway_headers_present`:219 按新语义改写+独立头正反例）；`tests/unit/services/client/test_service.py:1926` 补独立头变体与"网关 Bearer + 独立头 tyac-"组合用例。

**Java SDK（传输层零改动，装配层 4 处 + 凭证形态）**：
- 传输层现成：`CollaborationPlugin.applyHandshakeHeaders`（:542）、`StreamClient`（:195-200）、`RestClient.send`（:244-252）、`SseStreamClient`（:89-92）均为 credentialHeaders 先注入 + Authorization 自动注入兜底，组合天然成立。
- 装配链改动：`DigitalWorker.java:138`（WorkerRestClient `Map.of()`）、`:141`（PlatformTaskReporter 内 RestClient）、`:234-235`（CollaborationPlugin）、`newAgent`（:469 起 Builder 链补 `.credentialHeaders(...)`）——统一传入按 auth 形态推导的凭证头。
- **WorkerAuth 设计修订**：tyac- 不能进 Authorization（过不了网关），需**双凭证叠加层**——网关凭证（apiKey/jwt/accessToken）走 Authorization + tyac- 走独立头，即 `principalCredential` 不是 PN-B 原"第四独立形态"而是叠加字段（如 `WorkerAuth.apiKey(k).withPrincipalCredential(tyac)`），PN-B §2 设计随 C-4 定案同步修订；tyac- 仅环境变量/加密存储注入（D1=A）。配套 `WorkerConfig.Auth`/`WorkerConfigLoader`/`DigitalWorkerMain.createAuth` 新字段；测试补 `CollaborationProtocolTest`/`StreamClientTest` 独立头组合断言 + `WorkerAuthTest`/`WorkerConfigLoaderTest`。

**Python SDK（同构，改动更小）**：传输层零改动（collaboration/client.py:421-423、transport/websocket.py:62、transport/rest.py:100-101）；装配层已通（worker/worker.py:335 收 credential_headers 并透传 REST:350/协同:445/agent:772）。要改：worker/auth.py 双凭证叠加形态（同 Java）；worker/config.py + cli.py 补 credential_headers 配置透传（cli.py:62 现只传 auth）或按 auth 形态自动推导。

**推进顺序**：①后端头名与 C-4③ 口径确认 → ②后端两函数+测试 → ③端到端实测（C-4①，含网关透传复核）→ ④Java 装配层+WorkerAuth 叠加形态（PN-B）→ ⑤Python 对齐+双侧对照测试。

## 7. 真实验收矩阵（实施完成后执行，环境沿用 AL-4/TS-9 本机融合网关）

| 编号 | 场景 | 预期 |
|------|------|------|
| R-1 | tyac- 凭证 worker 上线（**经融合网关**，不允许直连后端；传输组合已收敛为独立头方案——网关凭证 Bearer 头 + tyac- 独立头，C-4① 已实测收口，见 D5 事实补记二与 §6.1）。**✅ 2026-12-03 真实验收 4/4 PASS**（R-1a ready principal==assistant / R-1b ONLINE / R-1c REST 身份反证 bare=100001(7)→overlay=root(3117) / R-1d 平台主体列表 client_type=assistant 在线） | connection.ready 含 principal_id；平台主体列表显示 assistant 在线；后端身份为 tyac- 主体 owner 账号（非网关凭证默认主体） |
| R-1b | ~~apiKey/jwt worker 上线（自报 agentbot）~~ **口径修订（2026-12-03 用户确认）**：服务账号 worker 经网关建连必须携带该账号 agentbot 主体的 tyac- 独立头（网关 JWT Bearer + agentbot tyac- 叠加，与 C-4 夹具同款）。原「纯 apiKey/jwt 无 tyac-」形态在本机网关不可达：①本机 jwtauth 路由只验签不注入身份头（生产由上游注入 X-App-Id）；②后端 WS `_resolve_credential_principal` 对非 tyac- Bearer 一律拒绝（`connection.error 接入凭证无效或已被重置`，后端既定语义，单测 `test_build_connection_with_independent_credential_header_via_gateway` 明示）——纯 apiKey/jwt 形态仅在生产网关（有身份头注入）下成立。**✅ 2026-12-03 真实验收 2/2 PASS**（R-1b-a ready principal==服务账号 agentbot / R-1b-b 平台主体列表 client_type=agentbot 在线） | 建连成功；ready 含 principal_id；平台主体列表显示该服务账号 agentbot 在线 |
| R-2 | tyac- worker 发起 chat（**协同 WS 通道**，tyac- 凭证分支生效；REST 对话通道身份按 C-4③ 方案 a 落 tyac- 主体账号）。**✅ 2026-12-03 真实验收 4/4 PASS**（R-2a/R-2b 两形态 remote_task 真实 chat 执行 SUCCESS；R-2c assistant 会话 principal_id==assistant 主体（非人类 default 82a7756e）；R-2d agentbot 会话 principal_id==agentbot 主体） | ChatSession.principal_id 归属该 assistant 主体（非人类 default）；apiKey/jwt worker 归属其 agentbot 主体 |
| R-3 | 人类桌面 send_todo → 该 worker（assistant 与 agentbot 各一轮）。**✅ 2026-12-05 真实验收 22/22 PASS**（A/B 两轮 × 11 项：worker ready 主体归属 / 来源 web chat 真实结束 / send_todo 真实创建 todo（平台权威）/ task_kind=todo+principal=目标+source=root 桌面默认 / command_payload.request_mode=ask+flow_id 显式透传 / 目标真实执行 SUCCESS+TaskDispatch 观察 / 平台终态 success / 会话归属目标主体 / task_result 通知到达+payload 终态；报告 acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md。SDK 零改动零缺陷；发现并登记后端缺陷 **D-TOOLREC-DICT**（save_tool_call_record 的 model_copy 共享 _sa_instance_state，dict→str 序列化后 flush 仍取 dict → 内置工具记录 INSERT 失败、tool_call_status 不发布；不影响 todo 任务本体，harness 改以协同任务列表 REST 权威提取 taskId；**该缺陷已于 2026-12-05 修复闭环（后端 `d03ccdaa98` + SDK 复验 10/10 PASS，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`）） | todo 投递、执行、结果回报；来源方收到 task_result 通知 |
| R-4 | 账号凭证形态 createTodo → 另一 assistant。**✅ 2026-12-04 真实验收 12/12 PASS**（目标为本账号 agentbot 主体；201+taskId / task_kind=todo / 幂等键不同负载 409 / 目标真实执行 SUCCESS + 会话归属目标主体 / task_result 通知 REST 兜底到达且 payload 携带终态 / 策略读写往返 / tyac- 本地拒绝反证 / 离线 400；报告 acceptance-taiyiflowJavaSdk-pnd-r4-real-platform.prompt.md。口径：来源方 REST-only——账号凭证建协同 WS 在本机网关必败为 R-1b 既定语义；b 档内存缓存由单测覆盖，真实环境验证其权威输入） | 201 + taskId；目标执行；幂等键重复 → 409 |
| R-5 | worker 收 task_result 通知（PN-A）。**✅ 2026-12-05 真实验收 19/19 PASS × 2 轮**（Hook 观察 payload 原文 / 档 c 未知 taskId 零调用 / 档 a 执行注册表命中只读对账平台状态版本不变 / 重启补投 + delivery_id 去重 / 坏 Hook 隔离 onError("notification") / 插件自动 ack / 真实终态通知方向反证；报告 acceptance-taiyiflowJavaSdk-pna-r5-real-platform.prompt.md。SDK 零改动零缺陷。**关键口径**：后端 task_result 方向恒为执行→来源（人类桌面默认主体），智能体收件箱只含投给自己的通知（connection_inbox_scope）→ 协同任务终态通知真实环境不投给智能体 worker；worker 收 task_result 的真实可达通道是 S-14 调度 notice（intent=task_result + target_principal_id），harness 以此驱动；档 b 权威输入由单测覆盖（9/9 复核通过）；~~真实可达性待 PN-D2/C-1~~ **PN-D2 已于 2026-12-10 实施并随 R-8 真实验收收口（16/16 × 2 轮）；档 b 口径修正：后端 `ClientNoticeCreate` 无 payload 字段，REST sendNotice 的 task_result 通知 payload={} 不触发档 b；本机网关形态组合下档 b 真实全链路不可达，维持单测覆盖收口，详见 R-8 报告 §3-1**） | Hook 观察 + 只读对账 GET 发生且仅一次；无写操作 |
| R-6 | 凭证重置踢线。**✅ 2026-12-05 真实验收 24/24 PASS × 2 轮**（A=assistant 自助重置端点 / B=agentbot 管理面重置端点各 12 项：v1 上线主体归属+平台在线 / 重置返回新 tyac- / onError("credential") 携带后端 reason「接入凭证已重置」/ OFFLINE+断连+offline latch 释放 / 20s 观察窗零重连（进程内+平台连接轮询+日志三重证据）/ 旧凭证重启 fail-fast（start 抛异常+onError("start")，connection.error 拒绝 3 次后 readyLatch 超时兜底）/ 新凭证重启 ready+平台在线恢复；报告 acceptance-taiyiflowJavaSdk-pnb-r6-real-platform.prompt.md。SDK 零改动零缺陷。**P 系列真实验收 R-1~R-7 全部收口**） | worker 停止自动重连 + onError；更换凭证重启后恢复 |
| R-7 | persistentToken 零配置回归 | 默认行为与改造前一致（client-type=text、desktop 终端主体、无 principal 归属注入）。**已于 2026-12-05 真实收口（7/7 PASS × 2 轮，含 R-7b）**，报告 `acceptance-taiyiflowJavaSdk-r7-persistent-token.prompt.md`；口径修正：零配置（text 非终端别名 + 无 device_type）时 WS 主体落**账号级 default**（`terminal_client_type_for` 查表语义），会话归属按首帧 client_type=desktop 由平台解析 desktop 终端主体——两者均为平台权威解析、SDK 零注入，与改造前一致。前置发现并修复 **D-AUTH-BASE**（换牌基址缺陷，决策 A：可选 `auth-base-url`，提交 `b747ee3`） |
| R-7b | persistentToken 自报 assistant/agentbot | SDK 侧 IllegalArgumentException，零连接发起。**已于 2026-12-05 随 R-7 收口（2/2 PASS × 2 轮）** |

## 8. 风险与回退

- **persistentToken 默认路径零行为变化**（text + desktop 终端主体），R-7 为守门测试；**apiKey/jwt 默认路径为有意变更**（text→agentbot 自报 + principal 归属注入，2026-12-03 用户修订）：后端对服务账号本就解析 agentbot 主体，主体归属不变，变化仅在自报语义与 chat 归属显式化，R-1b/R-2 覆盖；任一批次回归失败可单独 revert 该 Phase 提交。
- PN-A 对账严格只读，最坏情况是多余 GET 与日志，无副作用风险。
- PN-B 时序风险（ready 前首条消息）用惰性读取规避；若真实验收发现归属仍丢失，回退为"tyac- 形态下等待 ready 后再放行首条 chat"（需评估启动延迟，列为备选而非默认）。
- 每 Phase 独立提交，提交信息格式沿用 `feat: PN-x …` / `docs: …`；全仓 `./mvnw test` 作为每批次合入门禁。

## 9. 交付物清单

- 代码：WorkerHook / DigitalWorker / TaskResultReconciler（PN-A）；WorkerAuth / WorkerConfig(.Loader) / DigitalWorkerMain / CollaborationPlugin / TaiyiAgent(.Builder) / ChatRequest 赋值链（PN-B）；WORKER_CAPABILITIES / isAgentSessionTask / taskFromPayload（PN-C）；ClientDirectoryClient 或 PrincipalClient / DigitalWorker.dispatchTodo（PN-D）。
- 测试：各 Phase  listed 单测 + 协议对照更新 + 全仓回归。
- 文档：docs/skills.md 修正、digital-worker.md / collaboration.md 增补、S 系列报告补登记、AGENTS.md 登记。
- 验收：§7 矩阵真实验收报告（落盘 `.github/prompts/acceptance-taiyiflowJavaSdk-principal-notification.prompt.md`）。## 10. 变更记录

### 2026-12-08：「不可自报」口径全文一致性审查（文档修正，零代码改动）

- **触发**：S-7 双凭证验收收口后，用户质询「worker 必须用调用者身份」与「来源主体不可自报」是否矛盾；经取证澄清口径（派发 owner 取 REST 凭证解析的调用者身份，来源主体服务端权威解析、请求体无字段），随后对本文档全文（331 行）做逐节一致性审查。
- **审查范围**：速查表口径定案（D1–D5）、PN-B §2.5 会话归属、PN-D §4.1 createTodo 字段清单与 S-14 ScheduleRoute、PN-A b 档派发登记、§7 R-3/R-4 验收记录、PN-E P-6 skills.md 缓存键修正。
- **发现与修正（1 处）**：§0「区分」条目原表述只提 `actor_principal_id` 可显式声明，未覆盖 PN-B 同时注入的 `principal_id`（会话归属主体），易被误读为与「不可自报」冲突。经逐行核实后端 `process.py:628-663` 后重写：
  - `principal_id` 与 `actor_principal_id` **均可声明，但声明≠自报生效**——服务端逐一校验 `owner_user_id` 归属当前账号（不归属即拒绝，防冒充他人主体写入消息/会话归属）；actor ≠ principal 时另过 `ensure_principal_delivery_allowed` 派发准入（跨账号审批未过即拒绝）；未声明时按凭证身份回落 `resolve_human_principal`。
  - 明确两通道本质区别：**派发通道**（todos/协同任务）来源主体是审计身份，请求体无字段、完全服务端解析；**chat 通道**主体字段是归属/意图声明，可声明但受账号归属与准入校验约束，非自由伪造。
  - 行号引用同步修正 619→628（实际校验代码位于 `process.py:628-663`）。
- **核对无冲突项**：D4/D5 与速查表「自报 client-type」（连接终端类型声明，另一维度，后端以凭证裁决主体）；PN-B §2.5 principalId 注入与 identity.principal-id 覆盖（可声明受校验）；PN-D createTodo 字段清单（无来源主体字段，与禁令一致）；S-14 受信路由盖章（SDK 侧防伪造，方向同口径）；PN-A b 档派发登记（本地 taskId 缓存，非身份自报）；R-3/R-4 验收记录（服务端解析口径实证）；P-6 skills.md 合成隔离键（非平台主体，无残留歧义）。
- **结论**：全文从速查表口径 → PN-B 赋值链 → PN-D 字段禁令 → 验收实证形成闭环，「不可自报」（审计来源）与「可声明受校验」（chat 归属/意图）边界在所有出现点表述一致；本次仅文档修正，SDK/后端零代码改动，无回归影响。

### 2026-12-08：PN-C 增补「todo 调用者身份转发」实施登记（补记，代码此前已落地未登记）

- **改动面**：`CollaborationPlugin.taskFromPayload` 顶层 `source_principal_type/source_principal_id` 解析（+2 对照单测）；`AgentSessionTaskHandler.todoChatRequest` 条件转发 `actor_principal_id`（sessionPrincipalIdSupplier + sameOwnerProbe 双接线点，默认不注入，+6 单测含 3 项反证）；`DigitalWorker` 两步只读同账号探针接线（GET 本任务记录一致性核对 → GET 任务列表执行方归属证明，零写调用）。详见 §3 PN-C 增补实施块。
- **口径**：与 §0「声明≠自报生效」一致——SDK 仅在平台可证明同账号归属时声明 actor，服务端仍逐一校验归属与派发准入；user 形态裸 userid 绝不转发；探针失败/未知一律不注入且不阻塞执行。
- **验证**：全仓 `./mvnw test` 1133 tests，0 failures，0 errors，1 skipped（既有），BUILD SUCCESS（2026-12-08 复跑取证，surefire 报告核对 6 个新用例与 2 个协议对照用例均在列且通过）。
- **遗留**：~~C-5（跨账号 agentbot 来源归属证明口径，待后端确认，当前恒不转发）~~ **C-5 已于 2026-12-10 关闭（后端答复：恒不转发为反冒充设计终态口径，审计经任务记录 source_principal_* 追溯，见 §6）**；~~真实平台验收待执行~~ **已于 2026-12-12 收口（28/28 PASS × 2 轮：同账号转发正证 + 无证据探针 null 反证 + 自派自跳过，报告 acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md，SDK 零改动零缺陷，P 系列真实验收全部收口）**。

### 2026-12-10：PN-D2 实施收口 + C-2/C-5 后端答复登记（C-1 全链路闭环）

- **PN-D2 实施（C-1 收口）**：后端 `POST /api/v1/agents/client/principals/notices` 落地（薄包装 `create_principal_notice`，sender 由 `resolve_human_principal` 服务端固定，审批/免打扰/频控/dedup 幂等/离线排队全部复用服务层）。SDK 侧 `PrincipalClient.NoticeCreate` record（字段与后端 `ClientNoticeCreate` 逐一对照，无 sender 字段）+ `createNotice()` + `DigitalWorker.sendNotice()`（经 `principals()` 账号凭证面，tyac- 本地拒绝零 HTTP）。本地预检 intent/channel 枚举与 ttl 1..31536000；可选字段缺省不发送保留后端默认。通知无任务生命周期：不登记派发状态、不参与 task_result 对账（与 `dispatchTodo` 的关键区别）。
- **测试**：PrincipalClientTest 新增 4 项（字段对照含默认值缺省与 sender 字段反证 / 本地预检零 HTTP / 403·404·400 detail 透传 / dedup 同 notification_id）+ DigitalWorkerTodoDispatchTest 新增 1 项（sendNotice 账号凭证直达 + 无本地登记断言）并扩展 tyac- 拒绝反证覆盖 sendNotice；全仓 `./mvnw test` BUILD SUCCESS 零失败。
- **C-2 答复登记**：后端倾向选项 C 维持不扩展（设计原则：todos REST 是「人派发」语义 + 主体凭证只做执行）；跨账号审批任何形态下生效（Q3 锁定）。SDK 维持本地拒绝；`requireAccountCredentialForPrincipals` 异常指引同步改为设计原则口径（不再表述「等待白名单开放」），覆盖 todos/notices/policy 三类操作。
- **C-5 关闭登记**：后端答复 Q1=B——不存在跨账号归属查询接口且为反冒充设计终态；审计经任务记录 `source_principal_*` 追溯未真正丢失。`sameOwnerProbe` 维持现状，恒不转发为终态口径。
- **文档**：`docs/digital-worker.md`「todos 派发、通知策略与主体通知（PN-D / PN-D2）」章节补 sendNotice 用法/通知语义/错误口径，边界小节更新 C-2 设计口径与 C-5 关闭说明；本计划 §0 依赖图、§4 待办、§6 确认清单、§7 R-5 备注同步回填。
- **遗留待办**：①C-2 最终排期确认（大概率维持现状，非阻塞）；②~~PN-D2 真实平台验收~~ **已于 2026-12-10 收口（R-8，16/16 PASS × 2 轮，报告 acceptance-taiyiflowJavaSdk-pnd2-r8-real-platform.prompt.md，SDK 零改动零缺陷）**；**档 b 真实可达性口径修正**：后端 `ClientNoticeCreate` 无 payload 字段，REST sendNotice 发出的 task_result 通知 payload={}，档 b（以 payload.task_id 为入口）不可经 REST 通知面驱动；携带结构化 payload 的通知仅 S-14 调度 notice 与后端内部终态通知两条通道，本机网关下账号凭证来源方 REST-only 无 WS（R-1b）+ tyac- 派发被 C-2 本地拒绝（设计原则终态）→ 档 b 真实全链路在本机网关形态组合下不可达，**维持单测覆盖收口**（生产网关有身份头注入时成立）；如需 REST 面结构化 payload 需后端扩展 `ClientNoticeCreate`（新外部确认项；2026-12-12 用户确认不扩展，本项关闭，非阻塞）；R-8 已实证目标侧档 a 真实只读对账（调度 notice 携带真实终态 payload）；③~~PN-C 增补同账号 actor 转发真实验收~~ **已于 2026-12-12 收口（28/28 PASS × 2 轮，报告 acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md，P 系列真实验收全部收口）**。

### 2026-12-10：R-8 真实平台验收收口（PN-D2 全链路，16/16 PASS × 2 轮）

- **被验对象**：PN-D2 SDK 侧实施（NoticeCreate/createNotice/sendNotice + tyac- 本地拒绝），本机融合网关，Flow `cc0d4d2f`；报告 `acceptance-taiyiflowJavaSdk-pnd2-r8-real-platform.prompt.md`。
- **矩阵**：账号凭证 sendNotice 最小字段 201 / sender 服务端解析（root 人类默认主体，不可自报实证）/ dedup 幂等同 notification_id / 目标 agentbot worker WS 收 notification.deliver 且 payload 原文透传 / REST recent 权威 / 404 detail 透传 / 本地预检零 HTTP / tyac- 本地拒绝（C-2 设计原则文案生效）/ dispatchTodo 真实执行 success / sendNotice(intent=task_result) 真实投递但 payload={} 不触发档 b / 调度 notice 携带真实终态 payload → 目标侧档 a 只读对账（日志 terminal confirmed）/ 档 c 未知 taskId 零调用。run2/run3 各 16/16，SDK 零改动零缺陷。
- **关键口径修正（档 b）**：后端 `ClientNoticeCreate` 无 payload 字段 → REST sendNotice 的 task_result 通知 payload={}，档 b 不可经 REST 通知面驱动；本机网关形态组合（账号凭证来源 REST-only 无 WS + tyac- 派发 C-2 本地拒绝）下档 b 真实全链路不可达，维持单测覆盖收口；如需 REST 面结构化 payload 需后端扩展 ClientNoticeCreate（新外部确认项，非阻塞）。§7 R-5 行与 R-5 报告同步更正。
- **run1 定性**：harness 凭证形态错误（tyac- 叠加 worker 自调 sendNotice 被 C-2 守卫按设计拦截），修正为账号凭证 REST-only 来源 + tyac- 叠加目标，非 SDK 缺陷。
- **环境事实更正**：R-4 留存 agentbot `fa536bfb` 实际仍在且 active（R-4 报告「已删除」记载与平台不符，以平台为准），本次重置凭证沿用；验收后 R8-* 调度 leftover=0、todo 均真实终态、日志零凭证泄漏、临时凭证仅存 /tmp（0600）。
- **回归**：core+worker `./mvnw test -pl taiyiflow-sdk-core,taiyiflow-sdk-worker -am` 205 tests BUILD SUCCESS（含 PrincipalClientTest NoticeCreate 4 项与 DigitalWorkerTodoDispatchTest 4 项）。
- **文档**：R-8 报告落盘；本计划 §4 遗留待办/§7 R-5 行、R-5 报告两处、AGENTS.md 三处、digital-worker.md「REST 通知面无 payload 字段」口径说明同步回填。
### 2026-12-12：PN-C 增补 actor 转发真实验收收口（28/28 PASS × 2 轮，P 系列全部收口）

- **被验对象**：PN-C 增补「todo 调用者身份转发」（2026-12-08 实施：taskFromPayload 顶层 source_principal_* 解析 + todoChatRequest 条件注入 + sameOwnerProbe 两步只读探针 + DigitalWorker 双接线点），本机融合网关，Flow `cc0d4d2f`；报告 `acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md`。
- **矩阵（A/B/C 三轮 × 2 遍）**：A 轮同账号 assistant web chat → send_todo → agentbot worker：执行会话 `actor_principal_id` 平台落库为 assistant 主体（探针 TRUE → 首帧注入 → 后端归属校验放行，正证）；B 轮 root 人类桌面 web chat 派发：探针无执行方归属证据 → null → 不注入（worker 日志「not forwarded … probe result: null」留痕），actor 回落 agentbot 会话主体（反证）；C 轮 assistant 自派自：source==会话主体 → 跳过探针与注入，actor 即会话主体（自身派发反证）。三轮均含派发→执行→平台终态 success→会话/actor 归属 REST 权威核对全链路。run3/run4 各 28/28，SDK 零改动零缺陷。
- **口径修正（真实取证）**：后端 `send_todo`/`dispatch_todo_task` 的 `source_principal_type` 缺省恒为 `agent`——人类桌面 web chat 的来源主体是 desktop 默认主体 ID（真实 principal id，agent 形态）；「user 形态裸 userid」仅出现在其他派发路径（create_task 归一化）。跨账号/无证据的反证点在**探针结果**（null → 不注入）而非来源形态字段；run2 初版 B 轮断言按「user 形态」预期为 harness 口径错误，修正后全绿，非 SDK 缺陷。
- **观察项（非阻塞）**：OBS-ACTOR-1——C 轮出现 PN-A 只读对账「Platform terminal status success differs from local RUNNING」告警（终态通知先于本地执行状态落定的时序窗口），对账按设计只读不动作，不影响任务终态与归属。
- **环境**：临时凭证（网关 JWT + assistant/agentbot tyac-）仅存工作区 `.snz1dp/tmp/at-acceptance/`（非产物临时目录），验收后已删除；日志零凭证泄漏（run3/run4 grep 0 命中）；todo 任务均真实终态，无遗留调度。
- **回归**：全仓 `./mvnw test` **1280 tests，0 failures，0 errors，1 skipped（既有），BUILD SUCCESS**（2026-12-12，HEAD `c48c05d`，主代码零改动）。
- **文档**：报告落盘；本计划 §3 增补段两处、§10 遗留待办③回填；AGENTS.md PN-C 行与计划文档索引同步登记。**P 系列 R-1~R-8 与 PN-C actor 增补真实验收全部收口，无悬空验收项。**
