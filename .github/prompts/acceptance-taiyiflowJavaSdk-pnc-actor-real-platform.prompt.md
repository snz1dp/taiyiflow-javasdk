# PN-C 增补「todo 调用者身份转发」真实平台验收报告（2026-12-12）

- **被验对象**：PN-C 增补实施（2026-12-08 落地）——`CollaborationPlugin.taskFromPayload` 顶层 `source_principal_type/source_principal_id` 解析、`AgentSessionTaskHandler.todoChatRequest` 条件注入 `actor_principal_id`（`sessionPrincipalIdSupplier` + `sameOwnerProbe` 双接线点）、`DigitalWorker` 两步只读同账号探针装配。SDK HEAD `c48c05d`，**验收全程 SDK 主代码零改动零缺陷**。
- **环境**：本机融合网关（`http://localhost/taiyi/composer`），Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`，账号 root（userid `100000`）。
- **结论**：**28/28 PASS × 2 轮（run3/run4）**，A/B/C 三轮全链路（web chat 派发 → todo 执行 → 平台终态 → 会话/actor 归属 REST 权威核对）真实走通。**P 系列 R-1~R-8 与本增补真实验收全部收口，无悬空验收项。**

## 1. 主体与凭证形态

| 角色 | 主体 ID | 形态 |
|---|---|---|
| root 人类桌面默认主体 | `82a7756e-85a4-5404-8488-5defdbb75959` | desktop（web chat 来源） |
| assistant 主体 | `8f6125ac-f493-5d87-87a3-11d51a98c54b` | assistant（web chat 来源 / C 轮 worker） |
| agentbot 主体（R-4 留存） | `fa536bfb-e180-5b03-b1c4-1943d96f20ba` | agentbot（A/B 轮 worker） |

- 来源侧：账号凭证（网关 JWT）REST/SSE web chat，驱动服务端内置 `send_todo`（与 R-3 同构）。
- 执行侧：`DigitalWorker`（ASSISTANT/AGENTBOT 角色）网关 JWT + tyac- 双凭证叠加建协同 WS（R-1b 既定口径），todo 执行走 `AgentSessionTaskHandler`。
- taskId 提取：协同任务列表 REST 权威（R-3 既定 harness 口径）。
- **actor 归属权威面**：chat-session REST（`ChatSession.actor_principal_id`）；message 列表序列化器不携带该字段，不可作断言面。

## 2. 验收矩阵与结果（run3 / run4 各 28/28）

### A 轮：同账号 assistant web chat → agentbot worker（转发正证，11 项）

| 项 | 断言 | 结果 |
|---|---|---|
| A-0 | worker ready，会话主体=agentbot | PASS ×2 |
| A-1a | 来源 chat 流正常关闭 | PASS ×2 |
| A-1c | todo 任务平台创建（REST 权威提取 taskId） | PASS ×2 |
| A-3a | kind=todo / principal=agentbot / source=agent/assistant | PASS ×2 |
| A-3b | request_mode=ask 显式透传 / flow 一致 | PASS ×2 |
| A-4a | 本地执行终态 SUCCESS | PASS ×2 |
| A-4b | TaskDispatch 观察字段 mode/srcType/srcId 与 payload 一致 | PASS ×2 |
| A-4c | 平台终态 success | PASS ×2 |
| A-4e | result.text 非空（真实回复） | PASS ×2 |
| A-4d | 执行会话 principal=agentbot | PASS ×2 |
| **A-6** | **执行会话 `actor_principal_id`=assistant 主体**（探针 TRUE → 首帧注入 → 后端归属校验放行落库） | **PASS ×2** |

run3 taskId `e771806d-7bef-4a12-9f83-8e7401a30817`；run4 taskId `3f7c0d74-91a1-400c-b7bc-8138557a1b06`。

### B 轮：root 人类桌面 web chat → agentbot worker（无证据不转发反证，9 项）

| 项 | 断言 | 结果 |
|---|---|---|
| B-0 | worker ready | PASS ×2 |
| B-1a/B-1c | 来源 chat 关闭 / todo 创建 | PASS ×2 |
| B-3a | source=agent/desktop 默认主体 ID（后端 send_todo 缺省口径，见 §3-1） | PASS ×2 |
| B-4a/B-4b | 本地 SUCCESS / dispatch 观察字段一致 | PASS ×2 |
| B-4c/B-4d | 平台 success / 会话 principal=agentbot | PASS ×2 |
| **B-6** | **执行会话 actor=agentbot 会话主体（回落，未注入）** | **PASS ×2** |

探针证据（worker 日志，run3/run4 各一条）：
`Todo … caller principal 82a7756e-… not forwarded as actor_principal_id (same-owner probe result: null); backend will attribute the run to the session principal`
——desktop 主体从不作为任务**执行方**出现，两步只读探针第②步无归属证明 → null → 不注入不阻塞，正是 sameOwnerProbe 设计语义。

run3 taskId `272da06f-be5c-4184-8f5d-19637b7c600d`；run4 taskId `9956cabe-bfc0-4ac2-9f54-caeb709f0a58`。

### C 轮：assistant 自派自 → assistant worker（自身派发跳过反证，8 项）

| 项 | 断言 | 结果 |
|---|---|---|
| C-0/C-1a/C-1c | worker ready / chat 关闭 / todo 创建 | PASS ×2 |
| C-3a | source==target==assistant 主体 | PASS ×2 |
| C-4a/C-4c/C-4d | 本地 SUCCESS / 平台 success / 会话 principal=assistant | PASS ×2 |
| **C-6** | **actor=assistant 会话主体（source==会话主体 → 跳过探针与注入，后端默认归属）** | **PASS ×2** |

run3 taskId `dc7d4dd4-e8db-4ed5-bdac-7f1f4fc2114c`；run4 taskId `487741ed-c4f6-4175-92e1-a3a5c1836429`。

## 3. 关键口径与定性

### 3-1 口径修正：send_todo 来源形态恒为 agent（run2 harness 断言错误，非 SDK 缺陷）

run2 首轮 26/28，2 个 FAIL（B-3a/B-4b）为 harness 预期错误：初版按「人类桌面来源=user 形态裸 userid」断言，但后端 `dispatch_todo_task` 的 `source_principal_type` 缺省恒为 `agent`（`send_todo` 不传该参数）——人类桌面 web chat 的来源主体是 **desktop 默认主体的真实 principal ID**（agent 形态）。「user 形态裸 userid」仅出现在其他派发路径（create_task 归一化）。**跨账号/无证据的反证点在探针结果（null → 不注入）而非来源形态字段**；SDK 的「仅 agent 形态转发」守卫与探针证据链共同保证不冒充。修正断言后 run3/run4 全绿。计划 §3 增补段与 AGENTS.md 已同步该口径。

### 3-2 OBS-ACTOR-1（非阻塞观察项）

C 轮出现 PN-A 只读对账告警：`Platform terminal status success differs from local RUNNING for task …（read-only, no action）`——终态通知先于本地执行状态落定的时序窗口，对账按设计只读不动作，不影响任务终态与归属。已知语义，非缺陷。

### 3-3 环境与卫生

- 临时凭证（网关 JWT + assistant/agentbot tyac-）仅存工作区 `.snz1dp/tmp/at-acceptance/`（非产物临时目录），验收后已删除（sso.token / tyac.token / tyac-agentbot.token）。
- run3/run4 日志 grep 凭证片段 **0 命中**（零凭证泄漏）。
- todo 任务均真实终态（平台 success），无遗留调度；留存主体（assistant/agentbot/desktop）为既有主体，未新建未删除。
- harness `PncActorReal.java` 为临时验收夹具，不随 SDK 发布。

## 4. 回归

全仓 `./mvnw test`：**1280 tests，0 failures，0 errors，1 skipped（既有），BUILD SUCCESS**（2026-12-12，HEAD `c48c05d`，主代码零改动）。

## 5. 文档回填

- PN 计划 §3 增补段两处（验收收口 + 口径修正）、§10 遗留待办③、新增 2026-12-12 变更记录。
- AGENTS.md：PN-C 增补段收口标注 + PN-D2 遗留清单更正 + 本报告索引登记。
- `review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §1-1/建议 3、`review-taiyiflowJavaSdk-post-xd-attention-gap.prompt.md` L-1 三处：悬空验收标注收口。
- `docs/digital-worker.md`「todo 任务接收执行（PN-C）」补「调用者身份转发」条目（探针语义 + send_todo 来源形态口径）。

## 6. 遗留（均非阻塞）

- C-2 最终排期确认（后端倾向维持不扩展，设计原则口径）。
- ~~C-6b 后端答复（跨账号审批链执行端真实验收待答复后另行安排）~~ **C-6b 已于 2026-12-12 三轮真实验收收口 28/28 PASS，C-6b 关闭**（报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`）；C-6a 已于 2026-12-12 确认为终态口径（REST 派发面跨账号 403，不补挂起审批）。
- REST 通知面结构化 payload 扩展（ClientNoticeCreate，2026-12-12 用户确认不扩展，已关闭）。