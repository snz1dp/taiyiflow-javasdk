# C-6b 跨账号审批链三轮验收执行方案（2026-12-12 拟定）

> 本文是 `plan-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`（验收计划）的**执行落地方案**，把计划 §3 的三轮断言矩阵转化为可直接执行的 harness 骨架、环境前置检查、执行步骤与回退预案。计划文档定义「验什么」，本文定义「怎么验」。

## 0. 方案定位与边界

- **被验对象**：真实 `DigitalWorker`（Java SDK）接入本机融合网关，跨账号审批链三轮顺序验收。
- **SDK 主代码**：验收全程**零改动**（harness 为临时夹具，不随 SDK 发布）。
- **环境**：本机融合网关直连 `http://localhost:7860`（tyac- 凭证可独立完成 worker 全链路，C6b 报告 §4-1 已验证）。
- **Flow**：`cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **收口标准**：三轮断言全过 → 报告沉淀 + AGENTS.md 登记 + drift-gap §5.4 C-6b 行关闭。

## 1. 关键技术核实结论（2026-12-12 逐行取证，作为方案依据）

### 1.1 send_todo 是服务端内置工具，注入有门禁（Round B/C 核心风险）

- `send_todo` **不是 SDK 注册工具**，是服务端内置工具（`BUILTIN_SEND_TODO_TOOL`），由 `merge_builtin_client_task_tools` 按门禁注入（`processing/tool_supply.py:339-380`）。
- 注入门禁 `should_enable_builtin_client_task_tools`（`tool_supply.py:318-336`）：
  - **仅 `client_type ∈ {web, dialogue}` 时注入**；
  - 且 `available_tools` 不含 `c_local_schedule_list`（含则判为桌面端，不注入）。
- **worker 首帧 `client_type` 默认 `device`，C6b 报告用 `desktop`**——两者都**不触发** `send_todo` 注入。
- **结论**：Round B/C 的源 worker（assistant）若要模型真实调用 `send_todo`，harness 必须把 worker 首帧 `client_type` 覆盖为 `web`（`DigitalWorker.Builder.clientType("web")`，`DigitalWorker.java:1368`）。`clientType`（首帧）与 `collaborationClientType`（握手自报）分离，互不冲突。
- **反证点**：若源 worker 用 `desktop`，模型调不到 `send_todo`，挂起不触发，Round B/C 超时——harness 须先验证 `send_todo` 在工具清单内（见 §3 前置探针）。

### 1.2 跨账号挂起判定（后端语义，与计划 §1 一致）

- `ensure_principal_delivery_allowed`（`agent_principal/service.py:419-473`）：
  - `same_owner = source.owner_user_id == target.owner_user_id`；
  - `approval_required = not same_owner AND (_assistant_cross_owner OR approval_rules 命中)`；
  - `_assistant_cross_owner`（:415-416）= `source.kind==assistant AND owner 不同`。
- **assistant 主体跨账号派发恒挂起**（不看目标 `require_owner_approval` 配置）；非 assistant 主体需目标配置 `require_owner_approval`。
- `send_todo` 内（`client_task_tools.py:1610`）：`approval_required AND source.kind != assistant` → 直接 `PermissionError`（非 assistant 跨账号无审批通道）；assistant 跨账号 → 走 `_todo_dispatch_approval` 挂起。
- **Round B/C 源 worker 必须是 assistant 主体**（账号 100000），才能触发跨账号挂起而非被拒。

### 1.3 审批投票与 waiting 接口（逐行核实）

- **waiting 列表**：`GET /api/v1/run/tool-calls/waiting?limit&offset`（`endpoints.py:541-570`），响应 `SuspendedToolCallResponse`（`schemas.py:1581-1604`）含 `run_id`/`call_id`/`session_id`/`tool_name`/`requester_user_id`/`approver_user_ids`/`approval{mode,min,reject_min}`/`tally`/`status`。
- **审批投票**：`POST /api/v1/run/tool-calls/{run_id}/{call_id}/decisions`（`endpoints.py:572-604`），body `SuspendedToolCallDecisionRequest{decision:approve|reject, comment?, result?}`，响应 `outcome:pending|approved|rejected`/`tally`/`changed`/`ready`。
- **quorum 模式**：直接回填被 409 `approval_vote_required` 拒绝，必须投票（计划 §1 已核实）。
- **审批人登记**：`persist_resolved_suspension_approvers`（`agent_client.py`）按发起主体解析审批目标；agentbot 发起的挂起经派活人反查（`tool_results.py:696-760`）。

### 1.4 child 标识与派活人反查（Round A 核心）

- `child_session_id`/`child_run_id` 在 `dispatch_todo_task` 内 `uuid4()` 生成（`client_task_tools.py:1698-1699`），注释「机器人在这两个标识下的运行用于反查派活人」。
- SDK `AgentSessionTaskHandler`（:193-194, :228-229）：todo 任务 `task.sessionId = task.childSessionId`，`request.setRunId(task.childRunId)`——worker 执行会话/运行号即平台 child 标识。
- 派活人反查 `_human_requester_user_id`（`tool_results.py:696-727`）：按 `child_session_id/child_run_id` 匹配协同任务 → `source_principal_id` 背后的人（agentbot 来源不算派活人，回落部门负责人）。
- **Round A 断言**：worker 执行会话 == 平台 `child_session_id`、执行运行号 == `child_run_id`、waiting 列表可处理审批人 == 派活方 100002（经 child 标识反查，非回落部门负责人）。

## 2. 环境与主体（执行前须逐项确认）

| 角色 | 主体/账号 | 形态 | 凭证来源 |
|---|---|---|---|
| 源 worker（Round B/C） | assistant `8f6125ac-f493-5d87-87a3-11d51a98c54b`（账号 100000） | worker（tyac- 接入凭证，collabType=assistant） | `.snz1dp/tmp/c6b-approval/tyac-assistant.token` |
| 目标 worker（Round A/B） | C6b agentbot `e6d38ff9-99ea-5550-9dc4-1b998bca184b`（账号 100002） | worker（tyac- 接入凭证，collabType=agentbot） | `.snz1dp/tmp/c6b-approval/tyac-agentbot.token` |
| 源侧派发方 | root（userid 100000，assistant 所有者） | 账号凭证 REST（`X-Credential-Userid/Username` 头） | 无需 token 文件 |
| 审批人（Round B/C） | root（userid 100002，C6b 所有者） | 账号凭证 REST 投票 | 无需 token 文件 |

**凭证有效性前置检查**（harness 启动前 fail-fast）：
1. 两个 token 文件存在且以 `tyac-` 开头；
2. R-6 凭证重置会使旧 tyac- 失效——失效时 fail-fast 并提示按 PN-B R-6 报告流程重新签发；
3. 网关 `http://localhost:7860` 可达（`GET /config` 探针）。

## 3. harness 设计（`.snz1dp/tmp/c6b-approval/C6bApprovalChain.java`）

### 3.1 复用与扩展

- **复用** `C6bWorkerExec.java` 的 worker 启动骨架（`WorkerAuth.apiKey(占位).withPrincipalCredential(tyac)` + `DigitalWorker.builder()` + `WorkerHook` 观察 `onTaskStart/onTaskFinish/onTaskWaiting`）。
- **扩展**：
  - 双 worker 并行（源 assistant + 目标 agentbot），各自独立 `CompletableFuture` 观察终态；
  - `onTaskWaiting(taskId, waitingCallIds)` 观察挂起（Round A/B/C 均依赖）；
  - 账号凭证 REST 客户端（`X-Credential-Userid/Username` 头）用于派发 todo、查 waiting、投票、查任务列表/会话详情；
  - 三轮顺序执行，任一轮 FAIL 记录后继续（不阻断后续轮）。

### 3.2 关键参数覆盖（Round B/C 必须）

```java
// 源 worker（assistant）——首帧 client_type 必须覆盖为 web，触发 send_todo 注入
DigitalWorker.builder()
    .baseUrl(BIZ)
    .auth(WorkerAuth.apiKey("placeholder").withPrincipalCredential(assistantTyac))
    .identity(WorkerIdentity.of("c6b-src", "C6b 源验证"))
    .role(WorkerRole.COLLABORATION_WORKER)
    .collaborationClientType("assistant")   // 握手自报 assistant
    .clientType("web")                       // 首帧 web → 触发 send_todo 注入（§1.1）
    .enableRequestUserAction()               // Round A 需要（request_user_action 挂起）
    .defaultFlowId(FLOW)
    .recoveryPolicy(RecoveryPolicy.MANUAL)
    .permissionPolicy(PermissionPolicy.AUTO)
    ...

// 目标 worker（C6b agentbot）——Round A/B 执行方
DigitalWorker.builder()
    ...
    .collaborationClientType("agentbot")
    .clientType("desktop")                   // 目标只执行 todo，不派发，desktop 即可
    ...
```

### 3.3 前置探针（Round B/C 启动前必跑）

**探针 P-1：send_todo 注入验证**——源 worker（client_type=web）启动后，先发一条探测 chat（prompt 指示模型列出可用工具或尝试调用 `send_todo`），确认 `send_todo` 在工具清单内。若不在，fail-fast 提示 client_type 覆盖未生效，不进入正式三轮。

### 3.4 三轮执行骨架

```
Round A（C6b 独立执行 + child 标识 + 反查）
  1. 启动目标 worker（C6b agentbot，client_type=desktop）→ 等 connection.ready，principal=C6b（A-0）
  2. 100002 账号凭证派发 todo（prompt 指示模型调用 request_user_action，登录场景）（A-1）
  3. 断言 dispatch 携带 child_session_id/child_run_id 非空（A-2）
  4. 断言 worker 执行会话 == child_session_id、运行号 == child_run_id（A-3/A-4）
  5. 断言 worker onTaskWaiting 触发，任务保持 RUNNING 不回报终态（A-5）
  6. 100002 凭证 GET /run/tool-calls/waiting 命中该 call → 证明 100002 被登记为可处理审批人（A-6，派活人反查闭环）
  7. 100002 凭证 POST /decisions approve → worker 恢复 → 终态 success（A-7）

Round B（assistant 源挂起 → 审批 → 双 worker 恢复）
  1. 启动源 worker（assistant，client_type=web）+ 目标 worker（C6b）→ 均 ready（B-0/B-1）
  2. 100000 账号凭证派发 todo 给 assistant 主体（prompt 指示模型调用 send_todo 派给 C6b，delivery_policy=fail_if_offline）
  3. 源 worker onTaskWaiting（send_todo 跨账号 SUSPEND）（B-2）
  4. 100002 凭证 GET /run/tool-calls/waiting 命中（审批人=目标 owner）（B-3）
  5. 100002 凭证 POST /decisions approve（quorum min=1）→ outcome=approved（B-4）
  6. 断言目标任务创建，source_principal_type=agent / source_principal_id=assistant（B-5）
  7. 目标 worker 收 dispatch 执行到终态 success，result.text 含标记（B-6）
  8. 源 worker 收 resume 通知恢复，任务终态到达（B-7，核查结论第 2 处核心）
  9. 断言源 worker 执行会话 actor_principal_id 转发正确（同账号 assistant→assistant 不转发，回落会话主体）（B-8）

Round C（目标离线重校验）
  1. 启动源 worker（assistant）→ ready + send_todo 挂起（同 B-2/B-3）
     【关键：目标 worker（C6b）不启动，保持离线】
  2. 100002 凭证 POST /decisions approve（C-1）
  3. 断言无孤儿任务：平台不存在本轮源会话派发给 C6b 的 todo 任务（C-2）
  4. 源 worker 恢复且任务终态到达（挂起调用以失败结果终结）（C-3）
  5. 源 worker 会话收尾文本含失败语义（软断言，记录实际行为）（C-4）
```

### 3.5 超时与失败处理

- 单轮超时上限 240s（模型不稳定调用目标工具时挂起不触发）；超时记录 FAIL 后继续下一轮。
- prompt 用强指令模板（PN-C 已验证有效），严格约束 LLM 参数（target_principal_id/prompt/request_mode/delivery_policy/expires_in_seconds）。
- 投票 403（账号凭证非审批人）→ 确认 100002 是 C6b 主体 owner；waiting 列表命中即证明审批人登记正确。

## 4. 执行步骤（顺序）

```mermaid
graph TD
    S0["前置：凭证有效性检查 + 网关可达探针"] --> S1["编译 harness（零主代码改动）"]
    S1 --> S2["前置探针 P-1：send_todo 注入验证（client_type=web）"]
    S2 -->|通过| R1["Round A：C6b 独立执行 + child 标识 + 反查（7 项）"]
    S2 -->|失败| FIX["fail-fast：检查 client_type 覆盖 / 凭证 / 网关"]
    R1 --> R2["Round B：assistant 源挂起 → 审批 → 双 worker 恢复（9 项）"]
    R2 --> R3["Round C：目标离线重校验（5 项，目标 worker 不启动）"]
    R3 --> S3["汇总：三轮断言统计"]
    S3 --> S4["报告沉淀 + AGENTS.md 登记 + drift-gap C-6b 关闭"]
```

1. **前置检查**：凭证文件存在且 `tyac-` 开头；网关 `/config` 可达；Flow 存在。
2. **编译 harness**：`javac` 编译 `C6bApprovalChain.java`（classpath 含 SDK 各模块 jar），确认与现有 API 兼容、零主代码改动。
3. **前置探针 P-1**：源 worker（client_type=web）启动，验证 `send_todo` 在工具清单内。
4. **Round A**：独立执行，验证 child 标识 + 派活人反查。
5. **Round B**：依赖 A 验证的凭证/启动模式，验证挂起→审批→服务端恢复。
6. **Round C**：复用 B 挂起链路，目标 worker 不启动，验证离线重校验。
7. **汇总与沉淀**：统计三轮断言，落报告，登记 AGENTS.md，关闭 drift-gap C-6b。

## 5. 风险与回退

| 风险 | 影响 | 回退 |
|---|---|---|
| 旧 tyac- 凭证被 R-6 重置失效 | 全部轮次无法启动 worker | 执行前重新签发（harness 前置校验 fail-fast 提示） |
| **源 worker client_type=desktop 导致 send_todo 不注入** | Round B/C 挂起不触发，超时 | **harness 必须 clientType("web")**；前置探针 P-1 验证；失败 fail-fast |
| 模型不稳定调用目标工具（send_todo/request_user_action） | 挂起不触发，轮次超时 | prompt 强指令模板；超时 240s，失败记录后继续 |
| assistant 主体 contact_policy 拒绝跨账号 | Round B 派发被拒 | 检查 `ensure_principal_delivery_allowed` 黑名单/白名单配置，必要时调整 C6b 的 contact_policy |
| Round C 目标离线后平台行为与预期不符 | C-2/C-3 断言失败 | 记录实际行为定性（后端缺陷或口径差异），不阻塞报告 |
| 审批投票 403（账号凭证非审批人） | B-4/C-1 失败 | 确认 100002 是 C6b 主体 owner；waiting 列表命中即证明审批人登记正确 |
| 源 worker 执行会话 actor_principal_id 转发异常 | B-8 失败 | 按 PN-C 口径：同账号 assistant→assistant 不转发，回落会话主体；记录实际值 |

## 6. 产出物清单

1. **harness**：`.snz1dp/tmp/c6b-approval/C6bApprovalChain.java`（三轮合一，临时夹具不随 SDK 发布）。
2. **验收报告**：`.github/prompts/acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`（执行后沉淀）。
3. **AGENTS.md 登记**：计划文档索引条目 + 执行后更新 C6b 报告条目。
4. **drift-gap 回填**：`review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §5.4 C-6b 行更新为「已关闭」（三轮收口后）。
5. **可复用技能**：`c6b-approval-chain-acceptance`（执行步骤沉淀，下次复用）。

## 7. 完成定义（与计划 §7 对齐）

- [ ] harness 编译通过（与 SDK 现有 API 兼容，零主代码改动）
- [ ] 前置探针 P-1 通过（send_todo 注入验证，client_type=web）
- [ ] Round A 7 项断言全过（child 标识 + 反查闭环）
- [ ] Round B 9 项断言全过（挂起 → 审批 → 服务端恢复）
- [ ] Round C 5 项断言全过（离线重校验，无孤儿任务）
- [ ] 验收报告沉淀 + AGENTS.md 登记 + drift-gap C-6b 关闭

## 8. 与既有验收的关系

- **基础链路已验证**：`acceptance-taiyiflowJavaSdk-c6b-worker-exec.prompt.md` 9/9 PASS（run1）验证了「Java worker 作为执行方接入平台并真实执行 todo 任务」的基础链路（C6b agentbot，100002 派发）。
- **本方案覆盖增量**：C-6b 三处中第一处（child 标识执行闭环）的**反查断言**（A-6 派活人反查）+ 第二处（助理运行在 Java worker 上时工具挂起→审批→服务端恢复）+ 第三处（审批通过那一刻目标在线重校验）。
- **不能单独关闭 C-6b**：基础链路报告未覆盖反查断言与第二、三处，本方案三轮全部收口后 C-6b 才关闭。

## 9. 变更记录

- 2026-12-12：拟定执行方案。逐行核实后端语义（send_todo 注入门禁 `tool_supply.py:318-336`、跨账号挂起判定 `agent_principal/service.py:415-473`、waiting/decisions 接口 `endpoints.py:541-604`、child 标识反查 `tool_results.py:696-760`）；识别 Round B/C 核心风险（源 worker client_type 必须覆盖为 web 触发 send_todo 注入）；设计 harness 骨架（双 worker 并行 + 前置探针 + 三轮顺序执行）；落盘本方案，未改动任何代码。
