# C-6b 跨账号审批链执行端真实验收计划（2026-12-12 立项）

## 0. 背景与目标

`review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §5.4 外部确认项 **C-6b** 的核查结论指出「只有 Java worker 介入才能验到的三处」：

1. **child 标识下的执行与派活人反查在真实环境闭环**（基础链路已由 `acceptance-taiyiflowJavaSdk-c6b-worker-exec.prompt.md` 9/9 PASS 验证，但 PN-C 未断言 child 会话号/运行号，反查未真实取证）；
2. **发起派活的助理运行在 Java worker 上时，工具挂起暂停 → 审批通过后服务端恢复**；
3. **审批通过那一刻的目标在线重校验**（离线 → 派发失败）。

本计划将三处收敛为**三轮顺序验收**（同一环境、同一 harness、一次执行），全部收口后 C-6b 关闭。

## 1. 关键后端语义（已逐行核实，2026-12-12）

| 语义 | 代码位置 | 结论 |
|---|---|---|
| send_todo 跨账号挂起 | `client_task_tools.py:1603-1613` | `approval_required = not same_owner AND (_assistant_cross_owner OR approval_rules)`；`_assistant_cross_owner = source.kind==assistant AND owner 不同`。**assistant 主体跨账号派发恒挂起**（1610 行对 assistant 放行不报错），非 assistant 主体需目标配置 `require_owner_approval` |
| 挂起结构 | `client_task_tools.py:1464-1510` | `Action.SUSPEND`，result 含 `principal_dispatch`（DISPATCH_PLAN_KEY）+ `approvers`（目标主体 owner_user_id 列表）+ `approval={mode:quorum,min:1}` |
| 审批通过派发 | `approval.py:_dispatch_approved_plan → dispatch_approved_todo` | 审批通过后服务端按挂起暂存参数重新校验并下发；`child_session_id/child_run_id` 在 `dispatch_todo_task` 内 `uuid4()` 生成（`client_task_tools.py:1698-1699`，注释「机器人在这两个标识下的运行用于反查派活人」） |
| 派发失败文案 | `approval.py:221` | `审批已通过，但待办派发失败：{error}`（fail_if_offline 且目标离线时 error=「目标主体当前离线，无法派发待办。」） |
| 派活人反查 | `tool_results.py:696-727` | `_human_requester_user_id` 按 `child_session_id/child_run_id` 匹配协同任务 → `source_principal_id` 背后的人（agentbot 来源不算派活人，回落部门负责人） |
| 审批人登记 | `tool_results.py:730-760` | agentbot 主体发起的挂起调用，审批目标经发起主体解析（含派活人反查），`persist_resolved_suspension_approvers` 登记为可处理人 |
| 审批投票接口 | `endpoints.py:572-577` | `POST /api/v1/run/tool-calls/{run_id}/{call_id}/decisions`，body `{decision, comment, result}`；quorum 模式直接回填被 409 `approval_vote_required` 拒绝，必须投票 |
| waiting 列表 | `endpoints.py:540-555` | `GET /api/v1/run/tool-calls/waiting?limit&offset`，返回含 `approver_user_ids`/`requester_user_id`/`run_id`/`call_id` |
| 任务序列化 | `service.py:3602-3603` | 任务记录含 `child_session_id`/`child_run_id`/`source_principal_type`/`source_principal_id` |
| assistant 派发限制 | `client_task_tools.py:1597-1602` | assistant 主体仅其所有者本人可派发任务 → 源 worker 的 todo 必须由 assistant 所有者账号（100000）派发 |

## 2. 环境与主体

| 角色 | 主体/账号 | 形态 | 凭证 |
|---|---|---|---|
| 源 worker（Round B/C） | assistant `8f6125ac-f493-5d87-87a3-11d51a98c54b`（账号 100000） | worker（tyac- 接入凭证，collabType=assistant） | `.snz1dp/tmp/c6b-approval/tyac-assistant.token` |
| 目标 worker（Round A/B） | C6b agentbot `e6d38ff9-99ea-5550-9dc4-1b998bca184b`（账号 100002） | worker（tyac- 接入凭证，collabType=agentbot） | `.snz1dp/tmp/c6b-approval/tyac-agentbot.token` |
| 源侧派发方 | root（userid 100000，assistant 所有者） | 账号凭证 REST（直连 `X-Credential-Userid/Username` 头） | 无需 token 文件 |
| 审批人（Round B/C） | root（userid 100002，C6b 所有者） | 账号凭证 REST 投票 | 无需 token 文件 |

- **网关形态**：本机融合网关直连 `http://localhost:7860`（tyac- 凭证可独立完成 worker 全链路，C6b 报告 §4-1 已验证；直连账号 REST 用 `X-Credential-Userid/Username` 头，C6bWorkerExec 已验证）。
- **Flow**：`cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **凭证有效性前置检查**：R-6 凭证重置会使旧 tyac- 失效；harness 启动前校验 token 文件存在且以 `tyac-` 开头，失效时 fail-fast 并提示重新签发（参照 PN-B R-6 报告流程）。

## 3. 三轮设计与断言矩阵

### Round A — child 标识执行 + 派活人反查（C6b worker 独立执行）

链路：100002 账号凭证派发 todo（prompt 指示模型调用 `request_user_action`）→ C6b worker 执行 → 工具声明 SUSPEND（`enableRequestUserAction()` 注册，工具自身携带 SuspendMetadata，无需 takeover hook）→ 平台冻结（tool_suspend checkpoint）→ 反查审批人 → 投票通过 → worker 恢复 → 终态。

| 项 | 断言 | 取证 |
|---|---|---|
| A-0 | worker connection.ready，principal=C6b | `worker.principalId()` |
| A-1 | todo 任务创建（平台权威） | `POST /principals/todos` 返回 |
| A-2 | dispatch 携带 child_session_id/child_run_id 非空 | `TaskDispatch.childSessionId/childRunId` |
| A-3 | **worker 执行会话 == 平台 child_session_id**（核查结论第 1 处） | `GET /sessions/{child_session_id}` 存在且 principal=C6b |
| A-4 | **worker 执行运行号 == 平台 child_run_id** | todoChatRequest setRunId(childRunId)；会话详情/消息流交叉核对 |
| A-5 | worker 进入 WAITING（onTaskWaiting 触发），任务保持 RUNNING 不回报终态 | `WorkerHook.onTaskWaiting` + 平台任务 status 非终态 |
| A-6 | **派活人反查闭环**：waiting 列表中该挂起调用的可处理审批人 == 派活方 100002（经 child 标识反查，而非回落部门负责人） | 100002 凭证 `GET /run/tool-calls/waiting` 命中该 call（能命中即证明 100002 被登记为可处理人） |
| A-7 | 投票通过后 worker 恢复，任务终态 success | 100002 凭证 `POST /decisions` approve → `w.done` SUCCESS → 平台 success |

### Round B — Java worker 助理发起 send_todo → 挂起 → 审批 → 服务端恢复（核查结论第 2 处）

链路：100000 账号凭证派发 todo 给 assistant 主体（prompt 指示模型调用 `send_todo` 派给 C6b，`delivery_policy=fail_if_offline`）→ 源 worker（assistant）执行 → send_todo 跨账号 SUSPEND（assistant 跨账号恒挂起）→ 源 worker onTaskWaiting → **审批人 100002 投票 approve** → 平台 `dispatch_approved_todo` 下发目标 + resume 通知 → 源 worker 恢复终态 + 目标 worker（C6b）收 dispatch 执行终态。

| 项 | 断言 | 取证 |
|---|---|---|
| B-0 | 源 worker（assistant）ready，principal=assistant | `worker.principalId()` |
| B-1 | 目标 worker（C6b）ready | 同上 |
| B-2 | 源 todo 任务创建，send_todo 挂起（源 worker onTaskWaiting） | `WorkerHook.onTaskWaiting` |
| B-3 | 挂起调用出现在 100002 的 waiting 列表（审批人=目标 owner） | `GET /run/tool-calls/waiting` |
| B-4 | 审批人投票 approve 成功（quorum min=1） | `POST /decisions` 返回 outcome=approved |
| B-5 | **审批通过后目标任务创建**，source_principal_type=agent / source_principal_id=assistant | 任务列表按唯一 prompt 标记匹配 |
| B-6 | 目标 worker 收 dispatch 并执行到终态 success，result.text 含标记 | `w.done` + 平台终态 |
| B-7 | **源 worker 收到 resume 通知并恢复，任务终态到达**（核查结论第 2 处核心） | 源 `w.done` 完成（SUCCESS 或任意终态） |
| B-8 | 源 worker 执行会话 actor_principal_id 转发正确（同账号 assistant→assistant 不转发，按 PN-C 口径回落会话主体） | `GET /sessions/{child_session_id}` 的 actor_principal_id |

### Round C — 审批通过时目标在线重校验（核查结论第 3 处）

链路：复用 Round B 挂起链路，但**目标 worker 不启动（离线）**→ 100002 投票 approve → `dispatch_approved_todo` 重校验目标离线（fail_if_offline）→ 挂起调用以失败终结（`审批已通过，但待办派发失败：目标主体当前离线`）→ 源 worker 恢复终态。

| 项 | 断言 | 取证 |
|---|---|---|
| C-0 | 源 worker ready + send_todo 挂起（同 B-2/B-3） | 同上 |
| C-1 | 投票 approve 成功 | `POST /decisions` |
| C-2 | **无孤儿任务**：平台不存在本轮源会话派发给 C6b 的 todo 任务 | 任务列表按唯一 prompt 标记匹配为空 |
| C-3 | 源 worker 恢复且任务终态到达（挂起调用以失败结果终结，模型收到失败信息后收尾） | 源 `w.done` 完成；终态状态记录（success/failed 均接受，重点是恢复链路走通） |
| C-4 | 源 worker 会话收尾文本含失败语义（软断言，记录实际行为） | 会话消息 REST 提取末段文本，含「离线」或「派发失败」或「失败」 |

## 4. 执行顺序与依赖

```mermaid
graph LR
    A["Round A：C6b 独立执行 + child 标识 + 反查"] --> B["Round B：assistant 源挂起 → 审批 → 双 worker 恢复"]
    B --> C["Round C：目标离线重校验（不启动目标 worker）"]
    C --> D["报告沉淀 + AGENTS.md 登记 + drift-gap C-6b 关闭"]
```

- Round A 可独立执行；Round B 依赖 A 验证的凭证/启动模式；Round C 复用 B 的挂起链路但目标离线。
- 三轮在同一 harness 内顺序执行，任一轮 FAIL 不阻断后续轮（记录后继续），最终汇总。

## 5. 风险与回退

| 风险 | 影响 | 回退 |
|---|---|---|
| 旧 tyac- 凭证被 R-6 重置失效 | 全部轮次无法启动 worker | 执行前重新签发（harness 前置校验 fail-fast 提示） |
| 模型不稳定调用目标工具（send_todo/request_user_action） | 挂起不触发，轮次超时 | prompt 用强指令模板（PN-C 已验证有效）；超时上限 240s，失败记录后继续 |
| assistant 主体 contact_policy 拒绝跨账号 | Round B 派发被拒 | 检查 `ensure_principal_delivery_allowed` 黑名单/白名单配置，必要时调整 C6b 的 contact_policy |
| Round C 目标离线后平台行为与预期不符 | C-2/C-3 断言失败 | 记录实际行为定性（后端缺陷或口径差异），不阻塞报告 |
| 审批投票 403（账号凭证非审批人） | B-4/C-1 失败 | 确认 100002 是 C6b 主体 owner；waiting 列表命中即证明审批人登记正确 |

## 6. 产出物清单

1. **harness**：`.snz1dp/tmp/c6b-approval/C6bApprovalChain.java`（三轮合一，临时夹具不随 SDK 发布）
2. **验收报告**：`.github/prompts/acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`（执行后沉淀）
3. **AGENTS.md 登记**：计划文档索引条目 + 执行后更新 C6b 报告条目
4. **drift-gap 回填**：§5.4 C-6b 行更新为「已关闭」（三轮收口后）
5. **可复用技能**：`c6b-approval-chain-acceptance`（执行步骤沉淀，下次复用）

## 7. 完成定义

- [ ] harness 编译通过（与 SDK 现有 API 兼容，零主代码改动）
- [ ] Round A 7 项断言全过（child 标识 + 反查闭环）
- [ ] Round B 9 项断言全过（挂起 → 审批 → 服务端恢复）
- [ ] Round C 5 项断言全过（离线重校验，无孤儿任务）
- [ ] 验收报告沉淀 + AGENTS.md 登记 + drift-gap C-6b 关闭