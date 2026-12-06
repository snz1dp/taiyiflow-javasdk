# PN-C R-3 真实平台验收报告（人类桌面 send_todo → assistant / agentbot worker）

- 日期：2026-12-05
- 环境：本机融合网关（`http://localhost/taiyi/composer` 用户通道 / `http://localhost/taiyi/backend` 服务通道），禁止直连后端
- 被验对象：PN-C SDK 侧实施（能力串 `task.todo.v1, coordination.v1`、`isAgentSessionTask` todo 分支、`todoChatRequest` 显式透传 `request_mode`、`boundFlowId` 跨 flow 守卫、`TaskDispatch` 观察字段）
- 结论：**22/22 PASS（A/B 两轮 × 11 项），SDK 零改动零缺陷**；发现并登记 1 个**后端缺陷 D-TOOLREC-DICT**（非 SDK，阻塞工具记录落表与 tool_call_status 发布，不影响 todo 任务本体；**已于 2026-12-05 经后端修复 `d03ccdaa98` 并 SDK 侧复验 10/10 PASS 闭环**，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`）。**OBS 项 -1b（来源流 tool_call_status）已于 2026-12-06 随后端桥接 `592f5db65e` 恢复为正式断言，真实环境复验 12/12 PASS（含发起端流直接观察 A-1b/B-1b），见复验报告 §6。**

---

## 1. 验收形态

与 R-4（账号凭证 REST-only `createTodo`）互补，R-3 验证**人类桌面经真实 chat 驱动服务端内置工具 `send_todo`** 的派发链路：

- **来源方**：`TaiyiAgent.clientType("web")` + `request_type=agent` 真实 chat。服务端按 tool_supply 门禁（web/dialogue 且非桌面端）注入内置工具 `send_todo`，由 LLM 真实调用完成派发——非 REST 直发。
- **目标方**：`DigitalWorker`（PN-B tyac- 叠加形态：网关凭证 Bearer + 主体 tyac- 独立头），首帧 `client_type=desktop`，`defaultFlowId=FLOW`，`RecoveryPolicy.MANUAL` / `PermissionPolicy.AUTO`。assistant 与 agentbot 各一轮。
- **提示词**（严格约束 LLM 参数）：`target_principal_id=<目标主体>`、`prompt="请只回复两个字：收到。不要调用任何工具。"`、`request_mode="ask"`、`delivery_policy="fail_if_offline"`、`expires_in_seconds=300`。

固定标识：
- FLOW = `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`
- root 桌面默认主体 = `82a7756e-85a4-5404-8488-5defdbb75959`
- assistant 主体 = `8f6125ac-f493-5d87-87a3-11d51a98c54b`
- agentbot 主体 = `fa536bfb-e180-5b03-b1c4-1943d96f20ba`

## 2. 断言矩阵与结果（每轮 11 项，A/B 同构）

| 编号 | 断言 | A（assistant） | B（agentbot） |
|------|------|------|------|
| -0 | worker ready，`principalId()` == 目标主体 | PASS | PASS |
| -1a | 来源 web chat 真实结束（await 240s 内） | PASS | PASS |
| -1c | `send_todo` 真实创建 todo 任务（平台权威，按 source_session_id 提取） | PASS | PASS |
| -3a | `task_kind=todo` & `principal_id=目标` & `source_principal_id=root 桌面默认` | PASS | PASS |
| -3b | `command_payload.request_mode=ask` & `flow_id=FLOW`（显式透传） | PASS | PASS |
| -4a | 目标 todo 真实执行 → `TaskExecutionState.SUCCESS` | PASS | PASS |
| -4b | `TaskDispatch` 观察 `requestMode=ask` / `flowId=FLOW` / `taskKind=todo` | PASS | PASS |
| -4c | 平台任务终态 `success` | PASS | PASS |
| -4d | 执行会话 `principal_id` 归属目标主体（非人类 default） | PASS | PASS |
| -5a | 来源方主体收到 `task_result` 通知（REST 兜底） | PASS | PASS |
| -5b | 通知 payload 终态 `status=success` & `senderPrincipalId=目标` | PASS | PASS |

**观察项（OBS）处置状态：**
- **-1b：已恢复为正式断言并通过（2026-12-06 真实环境复验）。** 后端 `592f5db65e` 把通道内 `tool_call_status` 全量回投发起端队列后，来源流内可直接观察 `tool_call_status(send_todo)` success 且 result 含 task_id（与平台记录一致），无需另开 attach 观察端。复验 harness 新增 A-1b/B-1b 断言（发起端流直接观察）+ A-1/B-1（attach 观察端对照），**12/12 PASS**，详见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md` §6。
- -2a：平台工具记录查询 404 已随 D-TOOLREC-DICT 修复（`d03ccdaa98`）闭环，message 级工具记录可查（200 非 404），见复验报告 A-2/B-2。

## 3. 平台权威取证（REST 复核）

| 轮 | taskId | task_kind | principal_id | source_principal_id | status | request_mode | result.text | 执行会话 |
|----|--------|-----------|--------------|---------------------|--------|--------------|-------------|----------|
| A | `5dfdafd7-41f1-4ffc-9e8c-f59cae38e2f8` | todo | 8f6125ac（assistant） | 82a7756e（root desktop） | success | ask | 收到 | 74ce036e… |
| B | `1ff5909e-aa95-472c-b68d-58e6e5501f38` | todo | fa536bfb（agentbot） | 82a7756e（root desktop） | success | ask | 收到 | 0216a94b… |

- 两轮 `result_payload.text` 均为「收到」，证明目标 worker 经 PN-C `AgentSessionTaskHandler` todo 分支真实执行并回报（非伪造终态）。
- `request_mode=ask` 由来源 LLM 显式传入 → 服务端落 `command_payload` → SDK `todoChatRequest` 透传 ChatRequest → `TaskDispatch.requestMode=ask` 观察一致，闭环验证 PN-C「显式透传 request_mode」缺口修复。
- 会话 `principal_id` 归属目标主体（A-4d/B-4d PASS），与 R-2 主体归属语义一致。
- `task_result` 通知由服务端消费 `notify_on_terminal=true` 发出（SDK 不自行发终态通知，约束 7 平台权威），来源方 REST 兜底到达且 payload 携带终态。

## 4. 后端缺陷 D-TOOLREC-DICT（非 SDK，登记不擅自修改）

**现象**：服务端内置工具（`via_client=False`，如 `send_todo`/`list_collaboration_tasks`）执行后，工具记录首次 INSERT 抛 `psycopg.ProgrammingError: cannot adapt type 'dict'`；`tool_call_status` 不发布、工具记录不落表、关联 message 行缺失（查询 404）。

**根因**（已逐行核实 + 最小探针复现）：
- 位置：`taiyiflow-dev/src/backend/base/taiyiflow/services/database/models/mcp_tool/utils.py` `save_tool_call_record`（约 199–205 行）。
- `record = record.model_copy()` 产生的副本与原实例**共享 `_sa_instance_state`**（SQLModel/Pydantic `model_copy` 浅拷贝语义）。
- 随后 `record.result = orjson.dumps(record.result).decode("utf-8")` 仅改写副本 `__dict__['result']` 为 str，但 SQLAlchemy flush 从共享的 `_sa_instance_state` 取属性值，仍为原始 **dict** → psycopg 无法适配 dict → INSERT 失败。
- 最小探针证实：`shares _sa_instance_state: True`；dict→str 赋值后 `sa.inspect(orig).attrs.result.value` 与 `sa.inspect(copy).attrs.result.value` 均为 dict，而 `copy.__dict__['result']` 为 str。全新实例直接赋 str 则正常。

**影响面**：所有 dict 结果的服务端内置工具记录落表与状态发布。**不影响 todo 任务本体**——派发（dispatch）先于记录保存（save），任务已真实创建并由目标执行成功。R-4 的 REST `createTodo` 形态不经此工具记录路径，故此前未暴露。

**修复方向（供后端团队，未实施）**：
- 方案 A：序列化后构造**全新** `ToolCallRecord` 实例（脱离共享 SA state）再 `session.add`；
- 方案 B：`model_copy` 后显式 `record._sa_instance_state = InstanceState(...)` 重置 / 或用 `session.merge` 语义；
- 方案 C：在 ORM 层为 `result` 列加 dict→JSON 字符串的 TypeDecorator，从根上避免手工序列化与 SA state 不一致。
- 建议补回归：dict 结果内置工具首次 INSERT 成功 + `tool_call_status` 发布 + 工具记录可查。

**SDK 侧应对**：harness 改以**平台协同任务列表 REST**（`/api/v1/agents/client/collaborations?task_kind=todo`，按 `source_session_id` + `principal_id` 过滤）权威提取 taskId，不依赖被阻塞的 `tool_call_status`/工具记录；观察类断言降级 OBS。SDK 主代码零改动。

## 5. 验收过程口径

- run1：4 PASS / 4 FAIL——4 个 FAIL 同源于 D-TOOLREC-DICT（taskId 经 tool_call_status 提取为空 → 提前 stop），非 SDK 缺陷；据此定位后端根因。
- run2：SSO 令牌过期 401（环境，刷新令牌后排除）。
- run3：A 轮任务实际 success（「收到」），harness 在 OBS 工具记录查询处因 404 未捕获异常崩溃（harness 自身问题，已加 try/catch）。
- run4：**22/22 PASS，exit=0**，A/B 两轮完整收口。

## 6. 结论

- **PN-C SDK 侧真实验收 R-3 收口**：人类桌面 `send_todo` → assistant/agentbot worker 的 todo 投递、执行、结果回报、来源方 `task_result` 通知全链路真实跑通，`request_mode` 显式透传与主体归属闭环验证，SDK 零改动零缺陷。
- **D-TOOLREC-DICT 为后端缺陷**，已固化根因与修复方向，登记待后端团队处理；不阻塞 R-3 SDK 侧结论（任务本体权威成功）。**【2026-12-05 更新：后端已修复（taiyiflow-dev `d03ccdaa98`），SDK 侧复验 10/10 PASS，缺陷闭环，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`】**
- R-3 收口后，P 系列真实验收剩余 **R-5（PN-A worker 收 task_result 通知只读对账）** 待执行；R-6（凭证重置踢线）按矩阵另列。