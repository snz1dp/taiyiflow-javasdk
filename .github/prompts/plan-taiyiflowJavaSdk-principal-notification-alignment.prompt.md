# 实施计划：协同主体身份与通知/待办链路对齐（Phase PN-A–PN-E）

- 日期：2026-12-03
- 性质：**实施计划**（本文件为 P 系列唯一权威实施计划）
- 上游依据：`review-taiyiflowJavaSdk-principal-notification-gap.prompt.md`（差距 P-1~P-6，取证索引见该报告 §5）
- 决策基线（2026-12-03 用户拍板，不得偏离）：
  - **D1=A**：tyac- 接入凭证仅环境变量/独立加密凭证存储注入，worker.yml 不落明文，与 persistentToken 同级脱敏（约束 11）。
  - **D2=B**：P-2 直接做自动对账——`WorkerHook.onNotification` + `task_result` 通知驱动任务终态核对；对账只读、taskId 幂等、状态未知不重放副作用（约束 7/8）。
  - **D3=A**：通知发送先与后端确认 assistant 主体 REST 创建口径，确认后再实施；P-4 首期只做 todos 派发与 notification-policy 读写。
  - **D4（2026-12-03 用户修订）**：WS 自报 client-type 按认证形态区分——apiKey/jwt 走网关后台认证恒为服务账号，默认自报 `agentbot`（非人类主体）；persistentToken 为人类账号，固定 `text`（desktop 终端主体），assistant 主体必须持 tyac- 凭证。后端取证见速查表第 2 行。
  - **D5（2026-12-03 概念澄清；同日两轮用户网关事实补充后定案方向）**：慧码至一融合网关只有两种认证机制——用户会话令牌（persistentToken 换取 accessToken）与后台认证（apiKey/jwt），**tyac- 不是网关认证机制**，是后端应用层凭证。**用户确认的网关事实**：①网关透传 Authorization 头，认证逻辑独立于 dev 后端，tyac- 单独过不了网关；②**网关支持 `__TOKEN__` query 认证**；③**设计上不允许直连后台服务**，tyac- 形态一律经网关部署。**由此定案的传输方向（待 C-4 实测确认）**：协同 WS 用 `Authorization: Bearer tyac-` + `__TOKEN__=<网关凭证>` query——网关按 query 认证放行并透传 Authorization，后端 WS 凭证分支**优先于**网关身份分支（`services/client/service.py:1678-1683`，注释明确"凭凭证建连不依赖网关注入的登录头"，身份取 `credential_principal.owner_user_id`），tyac- 生效。REST 侧仍受网关身份头压制（auth/utils.py:79-80），tyac- 形态的 REST 调用（如 task_result 回报）身份走网关凭证主体，需 C-4 确认主体一致性策略。
  - **D5 落地补记（2026-12-03，SDK 传输层已统一 Bearer 头）**：Java SDK（提交 `64b82bd`）与 Python SDK（提交 `3ee5831`，Phase 23）已将对话 WS 与协同 WS 握手统一为 `Authorization: Bearer` 头鉴权，**移除 `__TOKEN__` query**——依据本机融合网关实测（R5 D-WS / AL-4 环境）：网关 ssoauth 对 WS 握手只认 Bearer 头，未带头时 302 重定向登录页（SDK 侧表现为 403）；后端身份解析只读 headers，query 无消费点，保留徒增令牌进入访问/代理日志与 URL 留存的泄漏面。此前"用户确认网关支持 `__TOKEN__` query 认证"的口径与 WS 握手实测不符（query 认证能力可能仅覆盖 HTTP 下载类端点），以实测为准。**对本计划的影响**：D5 原"WS query+header 双凭证"传输方向中 query 通道已不存在，tyac- 形态经网关的传输组合**需 C-4 重新取证**（候选：网关凭证走 Bearer 头 + tyac- 走独立头/其他通道，或网关侧为 tyac- 提供放行口径）；C-4 未确认前 PN-B 不得按原双凭证方向实现传输层。显式 `credentialHeaders` 中的 Authorization 优先于 SDK 自动注入（Java/Python 一致），为 PN-B 保留凭证注入扩展点。Electron 因浏览器 WebSocket API 无法自定义请求头仍用 query，不在本次收敛范围。
- 权威来源：`../taiyiflow-dev` 后端代码（本计划所有协议字段均已逐行核实，行号见各 Phase）。

---

## 0. 总览与批次依赖

```mermaid
graph LR
    A["PN-A 通知接收与 task_result 对账（P-2）"] --> C["PN-C todo 能力与执行分支（P-3）"]
    B["PN-B tyac 凭证与主体身份（P-1）"] --> C
    B --> D["PN-D todos 派发与通知策略（P-4 首期）"]
    E["PN-E 文档修正与 S 系列并入（P-5/P-6）"]
    D --> F["PN-D2 通知发送通道（待后端确认，暂缓）"]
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

---

## 1. Phase PN-A：通知接收装配与 task_result 自动对账（P-2，D2=B）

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
   - **tyac- 凭证**：后端以凭证裁决主体、忽略自报值；SDK 默认自报 `assistant`，允许覆盖 `agentbot`（仅语义表达，实际以凭证为准）。**传输层注意（D5 落地补记）**：SDK 握手已统一 `Authorization: Bearer` 头且无 `__TOKEN__` query，tyac- 经网关如何送达后端凭证分支待 C-4① 定案，未定案前本形态传输实现阻塞（自报语义与其余改动面可先行）。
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

---

## 4. Phase PN-D：todos 派发与通知策略客户端（P-4 首期，D3=A）

### 目标

Java 侧具备"向其他主体派待办"与"读写自身通知策略"的 REST 客户端面；通知发送通道**暂缓**待后端确认。

### 改动面

1. **`ClientDirectoryClient`（core/transport/rest）扩展**（或按现有客户端拆分惯例新建 `PrincipalClient`，实施时按 EcosystemClientsTest 组织方式定）：
   - `createTodo(ClientTodoCreate)` → `POST /api/v1/agents/client/principals/todos`；请求字段与后端 Pydantic 一一对照：`target_principal_id, prompt, flow_id?, request_mode="agent", expires_in_seconds?, delivery_policy="queue_until_online", idempotency_key?`。
   - `getNotificationPolicy(principalId)` / `updateNotificationPolicy(principalId, reachability)` → `GET/PUT /api/v1/agents/client/principals/{id}/notification-policy`。
   - 错误语义映射：409 → 幂等冲突（idempotency_key 重复）、403 → 派发准入拒绝（跨账号审批/仅 owner 可派 assistant）、400 → 目标未接入/离线（fail_if_offline）；异常消息透传后端 detail，不自行编造。
2. **DigitalWorker 派发面**：暴露 `dispatchTodo(...)` 薄封装（走 WorkerRestClient，复用 worker 认证），派发结果 taskId 记入本地派发登记（供 PN-A 对账 b 档消费）；登记仅内存 + 最小执行状态，不落权威结果（约束 10）。
3. **tyac- 白名单限制（外部确认项 C-2）**：`/agents/client/principals/*` 当前**不在** tyac- REST 白名单（`auth/utils.py:66-73`），tyac- 形态调用 todos/policy 会 403。SDK 侧：
   - 不绕过、不换通道；tyac- 形态下调用直接抛出带明确指引的异常（"接入凭证无权调用该接口，需后端开放口径或使用账号凭证"）。
   - apiKey/jwt/persistentToken（账号身份）形态下功能完整可用——**首期真实验收用账号凭证形态**。
4. **通知发送通道（PN-D2，暂缓）**：待后端确认为 assistant 主体开放 REST 通知创建口径后另行补充本节实施细节；本计划不预造接口。

### 测试

- 请求/响应模型对照测试（字段名与后端 Pydantic 逐一比对，含默认值）。
- 409/403/400 错误映射；idempotency_key 透传。
- tyac- 形态调用 → 明确异常（反证：零 HTTP 请求发出）。
- 派发登记 → PN-A 对账 b 档联动测试。

### 验收

单测全绿 + 真实环境 R-4（账号凭证形态）。

---

## 5. Phase PN-E：文档与追踪对齐（P-5/P-6）

1. **P-6**：`docs/skills.md:172` 缓存键描述修正为实际实现（`flowId + "\0" + sessionId` 合成 principal，`AgentSessionImpl:559-561`），删除"调用方 principal"表述。
2. **P-5**：在 `review-taiyiflowJavaSdk-schedule-security-gap.prompt.md` 差距清单补登记一条（S-14：ScheduleTools 不支持 notice/voice_broadcast 调度，CREATE_FIELDS 缺 action_kind/notice_payload/principal_id，ScheduleRoute 无 principal 维度，后端 `router.py:90`），标注"源自 P 系列审查 P-5，并入 S 系列追踪"；本计划不实施。
3. **文档新增**：`docs/digital-worker.md` 补 principal_credential 配置段（仅 token-secret 注入示例）、principalId 归属说明、todo 任务支持说明；`docs/collaboration.md` 补通知接收/对账语义与 capabilities 变更。
4. **AGENTS.md**：登记本计划文件；实施完成后按惯例更新状态。

---

## 6. 外部确认清单（阻塞项显式管理）

| 编号 | 事项 | 阻塞范围 | 口径 |
|------|------|---------|------|
| C-1 | assistant 主体 REST 通知创建口径（D3=A） | PN-D2 通知发送 | 与后端确认是否开放、路径与鉴权；确认前不实施 |
| C-2 | tyac- 白名单是否扩展覆盖 `/agents/client/principals/todos` 与 notification-policy | PN-D 的 tyac- 形态可用性 | 与后端确认；未扩展前 SDK 按 §4.3 明确报错，账号凭证形态先行 |
| C-3 | `connection.kicked` 凭证失效 reason 的结构化取值 | PN-B §2.6 判断条件 | 实施时读后端代码核实；无结构化 reason 则 tyac- 形态 kicked 一律停自动重连 |
| C-4 | **tyac- 经网关传输组合的实测确认**（D5 原方向为 query+header 双凭证；**2026-12-03 落地补记后需重新取证**——SDK 已统一 Bearer 头并移除 `__TOKEN__` query，Java `64b82bd` / Python `3ee5831`，且本机网关实测 WS 握手只认 Bearer 头，原 query 通道不可用）。主验证项：① tyac- 形态经网关的可行传输组合——网关凭证走 Bearer 头时 tyac- 如何送达后端凭证分支（独立头/网关放行口径，需与网关侧确认；原 `Bearer tyac-` + `__TOKEN__` query 组合已被实测否定）；② 网关认证时是否仍注入 `X-Credential-*` 头及其对 WS 凭证分支的影响；③ REST 侧 tyac- 被网关身份头压制（auth/utils.py:79-80），tyac- worker 的 REST 回报（task_result 等）实际落网关凭证主体——确认该主体与 tyac- 主体 owner 一致时的对账/审计口径，不一致时是否需网关凭证选用主体 owner 的会话令牌 | PN-B 传输实现**阻塞待 C-4① 定案**（不得按原双凭证方向实现）；③ 决定 REST 回报身份策略与 R-2/R-6 断言口径 | 本机融合网关实测（AL-4 同款环境）。后端代码事实已核实：WS `_resolve_credential_principal` 命中即走 `get_loginuser_by_userid(owner_user_id)`，**不依赖网关登录头**（service.py:1678-1683 注释明示）；`get_websocket_loginuser` 让位网关头仅发生在凭证分支未命中时。R5 D-WS"WS 只认 Authorization"结论**恢复有效**（本机实测：未带 Bearer 头 302→登录页）；此前"query 认证为网关既有能力"的用户口径与 WS 握手实测不符，可能仅覆盖 HTTP 下载类端点 |

## 7. 真实验收矩阵（实施完成后执行，环境沿用 AL-4/TS-9 本机融合网关）

| 编号 | 场景 | 预期 |
|------|------|------|
| R-1 | tyac- 凭证 worker 上线（**经融合网关**，不允许直连后端；传输组合待 C-4① 重新定案——SDK 已统一 Bearer 头，原 D5 query+header 双凭证方向作废，见决策基线 D5 落地补记） | connection.ready 含 principal_id；平台主体列表显示 assistant 在线；后端身份为 tyac- 主体 owner 账号（非网关凭证默认主体） |
| R-1b | apiKey/jwt worker 上线（自报 agentbot） | 建连成功；ready 含 principal_id；平台主体列表显示该服务账号 agentbot 在线 |
| R-2 | tyac- worker 发起 chat（**协同 WS 通道**，tyac- 凭证分支生效；REST 对话通道身份受网关头压制，归属口径待 C-4③） | ChatSession.principal_id 归属该 assistant 主体（非人类 default）；apiKey/jwt worker 归属其 agentbot 主体 |
| R-3 | 人类桌面 send_todo → 该 worker（assistant 与 agentbot 各一轮） | todo 投递、执行、结果回报；来源方收到 task_result 通知 |
| R-4 | 账号凭证形态 createTodo → 另一 assistant | 201 + taskId；目标执行；幂等键重复 → 409 |
| R-5 | worker 收 task_result 通知（PN-A） | Hook 观察 + 只读对账 GET 发生且仅一次；无写操作 |
| R-6 | 凭证重置踢线 | worker 停止自动重连 + onError；更换凭证重启后恢复 |
| R-7 | persistentToken 零配置回归 | 默认行为与改造前一致（client-type=text、desktop 终端主体、无 principal 归属注入） |
| R-7b | persistentToken 自报 assistant/agentbot | SDK 侧 IllegalArgumentException，零连接发起 |

## 8. 风险与回退

- **persistentToken 默认路径零行为变化**（text + desktop 终端主体），R-7 为守门测试；**apiKey/jwt 默认路径为有意变更**（text→agentbot 自报 + principal 归属注入，2026-12-03 用户修订）：后端对服务账号本就解析 agentbot 主体，主体归属不变，变化仅在自报语义与 chat 归属显式化，R-1b/R-2 覆盖；任一批次回归失败可单独 revert 该 Phase 提交。
- PN-A 对账严格只读，最坏情况是多余 GET 与日志，无副作用风险。
- PN-B 时序风险（ready 前首条消息）用惰性读取规避；若真实验收发现归属仍丢失，回退为"tyac- 形态下等待 ready 后再放行首条 chat"（需评估启动延迟，列为备选而非默认）。
- 每 Phase 独立提交，提交信息格式沿用 `feat: PN-x …` / `docs: …`；全仓 `./mvnw test` 作为每批次合入门禁。

## 9. 交付物清单

- 代码：WorkerHook / DigitalWorker / TaskResultReconciler（PN-A）；WorkerAuth / WorkerConfig(.Loader) / DigitalWorkerMain / CollaborationPlugin / TaiyiAgent(.Builder) / ChatRequest 赋值链（PN-B）；WORKER_CAPABILITIES / isAgentSessionTask / taskFromPayload（PN-C）；ClientDirectoryClient 或 PrincipalClient / DigitalWorker.dispatchTodo（PN-D）。
- 测试：各 Phase  listed 单测 + 协议对照更新 + 全仓回归。
- 文档：docs/skills.md 修正、digital-worker.md / collaboration.md 增补、S 系列报告补登记、AGENTS.md 登记。
- 验收：§7 矩阵真实验收报告（落盘 `.github/prompts/acceptance-taiyiflowJavaSdk-principal-notification.prompt.md`）。