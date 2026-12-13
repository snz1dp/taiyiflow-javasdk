# Java SDK 协同主体链路外部确认项清单（C-1 / C-2 / C-5）

- 日期：2026-12-09（后端答复：2026-12-10，taiyiflow-dev 工作区逐行取证）
- 提交方：taiyiflow-javasdk（PN 系列协同主体对齐）
- 接收方：taiyiflow-dev 后端团队
- 关联计划：`plan-taiyiflowJavaSdk-principal-notification-alignment.prompt.md` §4 确认清单
- 取证基线：taiyiflow-dev `feature/agent-loop-graceful-shutdown` 分支（2026-12-09 本地代码逐行核对）
- 优先级：三项均为**非阻塞**（SDK 侧已按保守口径实施，确认后才扩展），但影响产品能力完整度

---

## 一、背景

Java SDK 的 PN 系列（协同主体身份与通知/待办链路对齐）已完成 PN-A~PN-E 全部 SDK 侧实施，真实验收 R-1~R-7 全部收口。剩余三项外部确认项，均涉及**后端能力开放或口径定义**，SDK 侧无法单方面实施。

三项确认项的当前状态：

| 编号 | 主题 | SDK 侧现状 | 阻塞程度 |
|------|------|-----------|----------|
| C-1 | assistant 主体主动发通知 | **SDK 已实施**（`PrincipalClient.createNotice` + `DigitalWorker.sendNotice`，2026-12-10） | **已收口**：后端 REST 端点已实施（见 §二实施完成），SDK 侧 PN-D2 已落地 |
| C-2 | tyac- 凭证调用 principals REST | 本地拒绝（零 HTTP 请求，明确报错） | 非阻塞；后端倾向维持不扩展（见 §三答复） |
| C-5 | 跨账号 agentbot 来源归属证明 | 恒不转发 actor_principal_id | **已关闭（2026-12-10）**：后端证实为反冒充设计终态口径（见 §四答复），SDK 文档与计划已回填 |

---

## 二、C-1：assistant 主体主动发通知的 REST 口径

### 问题

后台数字助理（assistant）目前只能**被动接收**通知（task_result 等），不能**主动创建**通知发给其他人或主体。Java SDK 的 PN-D 首期已实现 todos 派发与 notification-policy 读写，但通知发送通道（PN-D2）暂缓。

### 取证事实

| # | 事实 | 代码位置 |
|---|------|---------|
| F1 | 后端现有通知创建入口为**管理员接口** `POST /client/notifications`，需要 `CLIENT_NOTIFICATION_MANAGER_ROLE` 或 `CLIENT_NOTIFICATION_MANAGER_ADD_ROLE` 角色 | `api/v1/client_notification_manager.py:120-168` |
| F2 | 该接口使用 `create_admin_notification`，sender 为当前管理员用户，audience 为指定用户/部门/全部 | `services/client/notifications.py` |
| F3 | assistant 主体的 tyac- 凭证白名单不含 `/client/notifications`（也不含任何通知创建路径） | `services/auth/utils.py:67-74` |
| F4 | 协同任务终态通知（task_result）方向恒为「执行→来源」，由平台自动创建，非用户/主体主动创建 | R-5 真实验收已确认 |

### 需要后端确认的问题

**Q1**：是否为 assistant 主体开放 REST 通知创建口径？

- 选项 A：开放新接口（如 `POST /agents/client/principals/{id}/notifications`），允许 assistant 以其主体身份向指定目标发通知
- 选项 B：不开放，assistant 只能通过派发 todo（todo 完成后结果自动通知回派发方）间接"通知"
- 选项 C：开放但限制目标范围（如只能向 owner 本人发通知）

**Q2**：若开放（Q1=A/C），鉴权口径是什么？

- 选项 A：tyac- 凭证白名单扩展覆盖新路径
- 选项 B：仅账号凭证（API Key / JWT / persistentToken）可调用，tyac- 不可
- 选项 C：其他

**Q3**：若开放，通知的 sender_principal_id 如何确定？

- 选项 A：服务端从凭证身份解析（与 todos 派发一致，不可自报）
- 选项 B：请求体可声明（需归属校验）

### SDK 侧计划

确认前不实施。确认后按后端口径补充 PN-D2 实施细节，预计改动面：`PrincipalClient` 新增通知创建方法 + `DigitalWorker` 暴露发送入口 + 单测。

### 后端答复（2026-12-10，taiyiflow-dev 工作区取证）

**先纠正一项取证遗漏**：后端并非只有管理员通知入口。主体级主动通知服务**已存在**——`create_principal_notice`（`services/client/notifications.py:499`），且已有两条现成调用通道：

| # | 补充事实 | 代码位置 |
|---|---------|---------|
| F5 | `create_principal_notice` 以 `source_principal` → `target_principal` 创建通知，`sender_principal_id` 由服务端从 source_principal 写入（不可自报）；内置跨账号审批（`ensure_principal_delivery_allowed`，未过审批抛 PermissionError）、目标策略频控（`max_notice_per_hour`）、dedup_key 幂等、离线排队 | `services/client/notifications.py:499-680` |
| F6 | 运行时内置工具 `send_notice`（`p_send_notice`）已把该服务暴露给 agent：assistant 在会话执行中即可主动发通知，source 从会话连接身份解析（`_resolve_source_principal`） | `services/mcp_tool/plugins_func/functions/client_task_tools.py:1354`、`utils/constants.py:516` |
| F7 | `send_notice` 工具按客户端类型门禁注入：仅 web/dialogue 模式 + agent 请求注入（`merge_builtin_client_task_tools`），tyac- headless worker 的 REST 执行链路是否注入取决于其 client_type，SDK 需按实际执行请求核对 | `processing/tool_supply.py:339-380` |
| F8 | REST 层确实没有主体级通知创建端点；`/agents/client/principals` 路由下只有 todos、notification-policy、credential | `api/v1/agent_principal_client.py`（全文件核对） |

**Q1 答复**：能力已存在（服务层 + 运行时工具），缺的只是 REST 包装。**后端倾向选项 A**：新增 `POST /agents/client/principals/notices`（沿用 todos 的命名风格），薄包装 `create_principal_notice`，不新造通知逻辑。是否排期实施属产品决策，待后端团队确认排期；口径本身已可锁定。

**Q2 答复**：若开放 REST，鉴权建议对齐 todos 现状——首期仅账号凭证（tyac- 白名单不动，与 C-2 联动决策）；后续若 C-2 扩展白名单，可同步覆盖 notices 路径。

**Q3 答复**：**选项 A，且已是既成事实**：`create_principal_notice` 的 `sender_principal_id` 恒由服务端从 source_principal 写入（`notifications.py:620`），请求体无声明入口。新 REST 端点将沿用：账号凭证形态从 `resolve_human_principal` 解析（与 todos 派发一致）。

**对 SDK 的影响**：PN-D2 无需等待新通知体系，只需等待一个薄 REST 端点；若 assistant 走会话执行链路且工具已注入，现在就能通过 `send_notice` 工具主动发通知（无需 SDK 改动）。

### 后端实施完成（2026-12-10）

**C-1 已实施收口**，REST 端点已落地并通过全量单测：

| 项 | 内容 |
|---|------|
| 端点 | `POST /api/v1/agents/client/principals/notices`（201，薄包装 `create_principal_notice`） |
| 鉴权 | 账号凭证（API Key / JWT / persistentToken）；tyac- 白名单未动（与 C-2 口径一致） |
| sender | 服务端从 `resolve_human_principal` 解析，请求体不可声明（Q3=A 落地） |
| 请求体 | target_principal_id、text 必填；intent/channel/title/ttl_seconds/dedup_key/correlation_id/deliver_when_offline 可选 |
| 服务层裁决 | 跨账号审批、免打扰、频控、dedup 幂等、通道选择全部复用既有服务，API 层零重复逻辑 |
| 错误口径 | 400 参数/频控；403 审批未过/名单拒绝/tyac-；404 目标不存在 |
| 代码 | `api/v1/agent_principal_client.py`（ClientNoticeCreate / ClientNoticeRead / create_client_notice）；已提交 taiyiflow-dev `0a7e503680`（feature/background-attention，2026-12-10），并已合并入 `feature/agent-loop-graceful-shutdown`（merge `da2f9b6b31`，2026-12-10 核实端点/单测/文档三文件均在目标分支） |
| 测试 | `tests/unit/api/v1/test_agent_principal_notice_api.py` 6 用例；全量单测 4260 passed 无新增失败 |
| 文档 | taiyiflow-dev `doc/backend/api/协同主体通知接口.md` |

**SDK 侧可启动 PN-D2**：`PrincipalClient` 新增 `createNotice(ClientNoticeCreate)` 方法 + `DigitalWorker` 暴露发送入口 + 单测，按上表口径实施即可，无剩余待决项。

> **SDK 侧实施完成（2026-12-10）**：PN-D2 已落地——`PrincipalClient.NoticeCreate` record（字段与后端 `ClientNoticeCreate` 逐一对照，无 sender 字段）+ `createNotice()` + `DigitalWorker.sendNotice()`（tyac- 形态本地拒绝零 HTTP，与 C-2 同一边界）；本地预检 intent/channel/ttl，可选字段缺省不发送由后端默认；通知无任务生命周期，不登记派发状态、不参与 task_result 对账。单测 PrincipalClientTest +4、DigitalWorkerTodoDispatchTest +1 并扩展 tyac- 反证，全仓 `./mvnw test` BUILD SUCCESS。文档 `docs/digital-worker.md`「todos 派发、通知策略与主体通知（PN-D / PN-D2）」章节与 PN 计划 §4/§6/§10 已同步回填。**C-1 全链路闭环，无遗留待决项**；~~PN-D2 真实平台验收待排期（可顺带覆盖 R-5 档 b 真实可达性）~~ **PN-D2 真实平台验收已于 2026-12-10 收口（R-8，16/16 PASS × 2 轮，报告 `acceptance-taiyiflowJavaSdk-pnd2-r8-real-platform.prompt.md`）；档 b 口径修正：后端 `ClientNoticeCreate` 无 payload 字段，REST sendNotice 的 task_result 通知 payload={} 不触发档 b，本机网关形态组合下档 b 真实全链路不可达，维持单测覆盖收口**。

---

## 三、C-2：tyac- 凭证白名单是否扩展覆盖 principals REST

### 问题

以 tyac- 主体凭证上线的 worker（assistant/agentbot），当前调用 `/agents/client/principals/*` 下的 REST 接口（todos 派发、notification-policy 读写）会被 403 拒绝。SDK 侧已实现本地拒绝（零 HTTP 请求，抛 IllegalStateException 带指引），账号凭证形态先行可用。

### 取证事实

| # | 事实 | 代码位置 |
|---|------|---------|
| F1 | tyac- REST 白名单当前为：`/run/`、`/sessions`、`/agents/flows/`、`/agents/upload/`、`/agents/download/`、`/agents/client/call/`、`/agents/client/collaborations`、`/config`（精确） | `services/auth/utils.py:67-74` |
| F2 | `/agents/client/principals` 不在白名单内，tyac- 形态调用返回 403「接入凭证仅可用于执行协同任务，无权调用该接口」 | 同上 |
| F3 | SDK 侧 `PrincipalClient` 的 `createTodo`/`getNotificationPolicy`/`updateNotificationPolicy` 在 tyac- 形态下本地抛异常，不发起 HTTP 请求 | PN-D 实施记录 |
| F4 | R-4 真实验收（2026-12-04）已确认：账号凭证形态 REST-only 派发 todos → 本账号 agentbot 真实执行，12/12 PASS | 验收报告 |

### 需要后端确认的问题

**Q1**：是否扩展 tyac- 白名单覆盖以下路径？

- `POST /agents/client/principals/todos`（派发待办）
- `GET /agents/client/principals/{id}/notification-policy`（查询通知策略）
- `PUT /agents/client/principals/{id}/notification-policy`（更新通知策略）

**Q2**：若扩展，安全口径如何？

- 选项 A：assistant 主体的 tyac- 凭证可调用（owner 本人派发给自己的助理）
- 选项 B：agentbot 主体的 tyac- 凭证可调用（机器人向其他主体派发）
- 选项 C：全部不扩展，维持账号凭证专用（当前口径）
- 选项 D：扩展但加额外校验（如仅允许向白名单内目标派发）

**Q3**：若扩展，派发准入（`ensure_principal_delivery_allowed`）是否仍生效？

- 即：tyac- 凭证派发 todo 时，跨账号审批流程是否仍走？

### SDK 侧计划

确认前维持本地拒绝。确认后若扩展（Q1=A/B），SDK 移除本地拒绝逻辑，改为直接调用 REST + 错误透传；若不扩展（Q1=C），SDK 维持现状，文档标注"tyac- 形态不支持派发"。

### 后端答复（2026-12-10，taiyiflow-dev 工作区取证）

**白名单现状核实**：与 SDK 取证一致（`services/auth/utils.py:67-84`），另补充两点 SDK 清单未覆盖的事实：

| # | 补充事实 | 代码位置 |
|---|---------|---------|
| F5 | 白名单之外还有**人工操作拒绝清单**：`/run/tool-calls/` 前缀与 `/tool-results` 后缀即使落在放行前缀内也拒绝（审批投票/挂起回填必须人亲自操作）。任何白名单扩展都不能绕过该设计原则 | `services/auth/utils.py:80-83` |
| F6 | tyac- 凭证解析账号时，助理落到 owner 本人、机器人落到其服务账号（`_principal_credential_loginuser`）。即 tyac- 形态下调 REST，`current_user` 就是主体所属账号 | `services/auth/utils.py:127-140` |
| F7 | `create_client_todo` 的 source_principal **硬编码**为 `resolve_human_principal(current_user.userid, is_service_account=False)`，`source_principal_type` 恒为 `user`——即使扩展白名单，tyac- 派发的 todo 来源也会被记成「账号的人类桌面主体」而非 assistant/agentbot 主体本身 | `api/v1/agent_principal_client.py:163-178` |
| F8 | notification-policy 读写均校验 `principal.owner_user_id == current_user.userid`，非本人主体一律 404。结合 F6，assistant tyac- 调 policy 接口在归属校验上天然成立（owner 本人），仅被白名单挡住 | `api/v1/agent_principal_client.py:88-140` |

**Q1/Q2 答复（后端口径建议，排期待产品确认）**：**倾向选项 C（维持不扩展）**，理由：

1. F7 表明现有 todos REST 是「人派发」语义，直接放行 tyac- 会产生错误的来源归属（记成人类主体），要扩展必须先把 source_principal 改为从凭证主体解析——这不是白名单一行改动，而是接口语义改造；
2. F5 的设计原则是「主体凭证只做执行，涉及人际授权的动作由人发起」，派发 todo 属于授权动作，与审批投票同类；
3. 账号凭证形态已验收可用（R-4 12/12 PASS），产品缺口小。

若产品后续要求 agentbot 自主派发（选项 B/D），正确路径是：新增主体语义的派发入口（source 从凭证解析，`source_principal_type` 用 principal 类型），而非在现有 `/todos` 上放行 tyac-。

**Q3 答复**：`ensure_principal_delivery_allowed` 在 `dispatch_todo_task` 服务层内部生效，与凭证形态无关——**任何形态派发都走跨账号审批，不会因白名单扩展而绕过**。这一点可以现在就锁定，无需等 Q1 决策。

**对 SDK 的影响**：维持本地拒绝是正确口径，且大概率是长期口径；建议 SDK 文档直接标注「tyac- 形态不支持派发（设计原则：授权动作用账号凭证）」，不必等最终排期。

---

## 四、C-5：跨账号 agentbot 派发 todo 时来源主体的归属证明口径

### 问题

Java SDK 已实施「todo 调用者身份转发」：agent 主体派发的 todo 在目标 worker 执行时，chat 请求把派发方主体声明为 `actor_principal_id`，使平台会话归属保留「谁发起」的审计信息。

当前实现使用 `sameOwnerProbe`（两步只读平台取证）证明来源主体属于本 worker 账号：
1. GET 本任务平台记录，核对 `source_principal_*` 与派发 payload 一致；
2. GET 任务列表，找「来源主体作为执行方 principal_id 且 owner 同账号」的任务记录。

**跨账号场景**（agentbot A 的账号派发 todo 给 agentbot B，A 与 B 不属于同一账号）：探针无法证明归属，SDK 恒不转发 `actor_principal_id`，后端回落会话主体归属。

### 取证事实

| # | 事实 | 代码位置 |
|---|------|---------|
| F1 | 后端 `process.py:628-663` 校验 `actor_principal_id` 归属当前账号（`owner_user_id != current_user.userid` 即拒绝） | 逐行核实 |
| F2 | actor ≠ principal 时另需 `ensure_principal_delivery_allowed` 派发准入（跨账号审批未过即拒绝） | 同上 |
| F3 | SDK `sameOwnerProbe` 只认「同账号执行方证据」，跨账号来源恒不转发（返回 null → 不注入） | PN-C 增补实施记录 |
| F4 | 未转发时后端回落会话主体归属，执行不受影响，仅丢失「谁发起」审计信息 | 设计口径 |

### 需要后端确认的问题

**Q1**：跨账号 agentbot 派发 todo 时，是否存在权威的「来源主体归属查询」接口？

- 选项 A：存在（请提供路径与口径），SDK 扩展探针调用该接口
- 选项 B：不存在，跨账号场景恒不转发（当前口径），后端回落会话主体归属即可
- 选项 C：不需要查询接口，后端在 todo 执行时自动解析来源主体归属（SDK 无需转发）

**Q2**：若不存在（Q1=B），跨账号场景的审计信息是否可接受丢失？

- 即：agentbot A 派 todo 给 agentbot B，B 执行时 chat 归属落 B 的会话主体而非 A 的主体，产品上是否可接受？

**Q3**：若后端在 todo 执行时自动解析（Q1=C），解析口径是什么？

- 从 todo 记录的 `source_principal_id` 字段？
- 从派发时的凭证身份？
- 其他？

### SDK 侧计划

确认前维持恒不转发。确认后：
- Q1=A：SDK 扩展 sameOwnerProbe 调用归属查询接口；
- Q1=B：维持现状，文档标注跨账号审计限制；
- Q1=C：SDK 移除 actor_principal_id 转发逻辑（后端自动解析），简化实现。

### 后端答复（2026-12-10，taiyiflow-dev 工作区取证）

**Q1 答复：选项 B——不存在跨账号归属查询接口，且这是刻意的安全设计，不是能力缺口。**

| # | 补充事实 | 代码位置 |
|---|---------|---------|
| F5 | `actor_principal_id` 校验是**反冒充硬约束**：注释明确「发起主体必须属于当前账号，否则调用方可冒充他人主体写入消息/会话归属」。即使提供跨账号归属查询接口，SDK 拿到证明也无法通过该校验——校验依据是 `current_user`（执行方凭证账号），不是可转发的证明材料 | `processing/process.py:647-663` |
| F6 | actor ≠ principal 时还强制走 `ensure_principal_delivery_allowed`（intent=remote_task），跨账号审批未过直接拒绝执行。即「跨账号转发 actor」在当前后端语义下不是审计增强，而是会被拒绝的非法请求 | `processing/process.py:655-662` |
| F7 | 协同任务记录本身已持久化 `source_principal_type` / `source_principal_id`（`ClientCollaborationTaskRead` 含这两个字段，任务详情/列表 REST 可查）。「谁发起」的审计信息**保留在任务链路**，丢失的只是执行会话消息级的 actor 归属 | `api/v1/schemas.py:4917-4918`、`api/v1/agent_client.py:1391-1414` |

**Q2 答复**：可接受，且审计并未真正丢失——任务级 `source_principal_*` 字段完整保留派发方（F7），会话消息级回落执行方主体是反冒充设计的必然结果。产品上「谁发起」可通过任务记录追溯，无需消息级 actor。

**Q3 答复**：不适用（后端不会做「todo 执行时自动解析跨账号 actor」——那等价于绕过 F5 的反冒充校验）。若未来要做，正确形态是后端在**创建任务时**（派发方凭证在场）固化来源，执行时由后端从任务记录回填受信任的审计字段，而非信任执行方转发的声明；这属于后端内部改造，SDK 无需参与。

**对 SDK 的影响**：**恒不转发是终态口径，不是过渡方案**。建议：
1. `sameOwnerProbe` 维持现状（同账号场景转发仍有价值——通过 F5 校验且保留消息级 actor）；
2. 文档把跨账号限制从「待确认」改为「后端反冒充设计约束，审计经任务记录 source_principal_* 追溯」；
3. C-5 可关闭，无需等后端排期。

---

## 五、汇总与优先级建议

| 编号 | 主题 | 产品影响 | 建议优先级 | SDK 侧改动量 |
|------|------|----------|-----------|-------------|
| C-1 | assistant 主动发通知 | 中（产品能力缺口） | P1 | 中（新增客户端方法 + 接线） |
| C-2 | tyac- 白名单扩展 | 低（账号凭证先行可用） | P2 | 小（移除本地拒绝） |
| C-5 | 跨账号归属证明 | 低（审计信息丢失） | P2 | 小~中（视口径而定） |

**建议**：C-1 优先确认（产品能力缺口），C-2/C-5 可随后续迭代确认。三项均不阻塞当前 SDK 发布。

### 后端答复后的状态更新（2026-12-10）

| 编号 | 答复结论 | 剩余待决 | SDK 可立即执行的动作 |
|------|---------|---------|---------------------|
| C-1 | **已实施收口**：`POST /agents/client/principals/notices` 已落地（2026-12-10），sender 服务端解析、审批/频控/幂等复用服务层；全量单测通过 | 无 | ~~启动 PN-D2~~ **已完成（2026-12-10）**：PrincipalClient.createNotice + DigitalWorker.sendNotice + 单测，全仓回归通过 |
| C-2 | 倾向不扩展（选项 C）：todos REST 是「人派发」语义 + 主体凭证只做执行的设计原则；跨账号审批在任何形态下都生效（Q3 已锁定） | 最终排期确认（大概率维持现状） | ~~文档标注设计口径~~ **已完成（2026-12-10）**：digital-worker.md 边界小节 + DigitalWorker 异常指引均改为设计原则表述 |
| C-5 | **可关闭**：恒不转发是反冒充设计的终态口径；审计经任务记录 `source_principal_*` 追溯，未真正丢失 | 无 | ~~关闭 C-5，文档更新~~ **已完成（2026-12-10）**：PN 计划 §6 确认表标注关闭、digital-worker.md 边界小节更新、AGENTS.md 登记 |

**取证基线说明**：后端答复基于 taiyiflow-dev 当前工作区（2026-12-10）逐行核对，与 SDK 侧 `feature/agent-loop-graceful-shutdown` 基线（2026-12-09）在涉及文件上无口径差异。

---

## 六、联系方式

- SDK 侧对接人：Java SDK 开发团队
- 相关文档：
  - PN 计划：`.github/prompts/plan-taiyiflowJavaSdk-principal-notification-alignment.prompt.md`
  - P 系列审查：`.github/prompts/review-taiyiflowJavaSdk-principal-notification-gap.prompt.md`
  - R-4 验收报告：`.github/prompts/acceptance-taiyiflowJavaSdk-pnd-r4-real-platform.prompt.md`
  - R-5 验收报告：`.github/prompts/acceptance-taiyiflowJavaSdk-pna-r5-real-platform.prompt.md`

如需 SDK 侧补充更多取证细节或代码片段，请联系 Java SDK 开发团队。