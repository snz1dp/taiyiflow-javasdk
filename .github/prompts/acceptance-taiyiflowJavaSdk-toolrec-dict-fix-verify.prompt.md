# D-TOOLREC-DICT 后端修复 SDK 侧真实复验报告

- 日期：2026-12-05
- 被验对象：taiyiflow-dev `d03ccdaa98`（fix(mcp_tool): 工具调用记录首插改为重建实例，修复内置工具字典结果入库失败），分支 `feature/agent-loop-graceful-shutdown`，本机融合网关部署
- 复验依据：`proposal-taiyiflowDev-toolcallrecord-dict-insert-fix.prompt.md` §8.5 SDK 复验清单（R-3 降级 OBS 的观察项恢复为正式断言）
- 环境：本机融合网关（http://localhost/taiyi/composer + /taiyi/backend），flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`，账号凭证（SSO Bearer）+ assistant tyac- 叠加凭证
- 结论：**10/10 PASS，提案 §8.5 清单 5 项全部恢复为正式断言并通过；SDK 零改动零缺陷**
- **2026-12-06 更正**：§3-1「`tool_call_status` 不进发起端 SSE」已随后端桥接失效，详见 §3-1 末尾更正；10/10 PASS 的结果矩阵不受影响。

## 1. 复验设计

harness：`/tmp/tyf_r3/ToolrecVerify.java`（临时验证程序，不入 SDK 仓库）。

- Round A：人类 web chat（SDK TaiyiAgent，client_type=web）驱动服务端内置 `send_todo`（dict 结果首插场景）→ assistant worker（DigitalWorker + tyac- 凭证）真实执行 todo 任务。
- Round B：同形态 web chat 驱动内置 `list_collaboration_tasks`（另一 dict 结果内置工具）。
- 断言通道（run2 取证后定案，见 §3）：
  - `tool_call_status` 在 **attach 观察端**验证（SseStreamClient，execution_mode=attach，observer 角色）；
  - messageId/taskId/记录断言以**平台 REST 权威**提取（messages 列表 → message 级 tool-calls），不依赖发起端流。

## 2. 结果矩阵（10/10 PASS）

| 项 | 断言 | 对应清单 | 结果 | 证据 |
|----|------|----------|------|------|
| A-0 | 来源会话正常完成 | — | PASS | await 240s 内 finish |
| A-1 | attach 观察端收到 tool_call_status(send_todo) success，result 含 task_id 且与平台记录一致 | #2 | PASS | run dbe7b699，观察端捕获 status=success |
| A-2 | 平台工具记录存在，message 级查询 200 非 404 | #1/#3 | PASS | message b6be8ea0 total=1 |
| A-3 | result 为 JSON 字符串且可解析出 task_id；result_token_count>0 | #4 | PASS | tokenCount=392（run2 取证同口径） |
| A-4 | 记录 tool_type=built_in / via_client=false / status=success | — | PASS | REST 记录字段全符 |
| A-5 | todo 任务真实执行 SUCCESS，平台终态 success（任务本体回归） | §5-5 端到端 | PASS | worker onTaskFinish=SUCCESS + 平台 status=success |
| B-0 | 来源会话正常完成 | — | PASS | — |
| B-1 | attach 观察端 tool_call_status(list_collaboration_tasks) success，result 含 tasks | #5 | PASS | run 2a172d80 捕获 |
| B-2 | 平台工具记录存在且 result 为 JSON str（含 total） | #5 | PASS | total=5 |
| B-3 | result_token_count>0；status=success | — | PASS | — |

## 3. 关键口径定案（复验过程中新发现，建议回填提案）

1. **`tool_call_status` 不进发起端 SSE，只进内存通道与 attach 订阅者**（**2026-12-05 复验时点的后端语义，已于 2026-12-06 失效，见本条末更正**）。
   后端 `process.py:1384` 注释明确：`publish_agent_loop_event` 只进内存通道与 attach 订阅者，不进发起端 SSE 队列。`save_tool_call_record` 内的 `publish_agent_loop_tool_call_status` 走的就是这条通道。
   - 影响：R-3 验收时 OBS 项 `tool_call_status observed=false` 的归因**不完整**——即使后端修复落地，发起端流上也观察不到该事件；正确观察通道是 attach（observer 角色，`_is_observer_visible` 放行 tool_call_status）。
   - SDK 影响：`StreamHook.onToolCallStatus` 在发起端会话上**永远不会触发**（对内置工具服务端调用而言）；消费方若需该事件须另开 attach 观察端。这是后端设计语义，非 SDK 缺陷。
   - **2026-12-06 更正（后端桥接，上述两条「影响」仅适用于被验对象 `d03ccdaa98`）**：后端在 taiyiflow-dev 分支 `feature/agent-loop-graceful-shutdown` 把通道内的 `tool_call_status` 全量回投发起端队列（`services/agent_loop/events.py` 的 `_bridge_to_origin`；本机发布与跨实例广播均覆盖，载荷与 attach 观察端一致；后端改动于 2026-12-06 提交为 taiyiflow-dev `592f5db65e`，**仅单元测试验证、未做真实环境复验**）。自此：
     - 发起端（start/resume）流上**能**观察到 `tool_call_status`，消费方不必另开 attach 观察端；attach 观察端行为不变。
     - SDK 侧零改动即正确消费：`AgentSessionImpl.handleStreamEvent` 先通知 `StreamHook.onToolCallStatus`，不当作正文；`RunContext` 把 `waiting`/`uncertain` 记为未决挂起，终态状态（success 等）移除。回归用例 `AgentSessionToolSuspendTest.bridgedInFlightStatusesDoNotDisturbOriginRun`（仅单元测试）。
     - R-3 的 OBS 项 -1b 在部署新后端后可在来源流内重新观察，届时可恢复为正式断言。**【2026-12-06 已真实环境复验恢复为正式断言并通过，见 §6】**
2. **`tool_call_status` 事件的 `result` 为 JSON 字符串**（与 REST 记录同口径，d03ccdaa98 落库序列化后发布），消费方解析需兼容 TextNode（本次 harness 已兼容 ObjectNode/TextNode 双形态）。
3. **messageId 提取口径**：发起端流无 message_id 事件时，以 messages 列表（sender=Machine）→ message 级 tool-calls REST 为权威，查询 200 非 404 即清单 #3 通过。

## 4. 过程记录

- run1（21:44）：首版 harness，断言通道选错（发起端流等 tool_call_status），2 PASS / 8 FAIL；但平台记录已落库（send_todo success、tokenCount=392），修复本体生效。
- run2（21:50）：加事件取证，确认发起端流只有 start-flow/模型节点事件，无 tool_call_status；逐行核实后端事件链路后定案 §3 口径。
- run3（22:02）：改 attach 观察端 + REST 权威提取，8 PASS / 2 FAIL；剩余 2 FAIL 为 result 字符串形态解析问题（§3-2）。
- run4（22:29）：SSO 令牌过期（401 + WS 握手失败），刷新令牌。
- run5（22:32）：10/10 PASS，复验收口。

## 5. 环境备注

- 验收期间 root 账号存在 1 个 executing 会话（`a4cf2d77`，pg 后端 pid 619602 存活、租约持续续租），为平台正常执行态，非 harness 泄漏；harness 自身会话全部正常释放。
- R-3 报告（acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md）中 OBS 项的「blocked by D-TOOLREC-DICT」表述以本报告 §3-1 口径为准更正：该观察项的不可达是**通道语义**，记录落库失败才是缺陷；两者均已闭环。（2026-12-06 更正：通道语义一项已随后端桥接改变，见 §3-1 末更正。）

## 6. OBS -1b 真实环境复验（2026-12-06，后端桥接 `592f5db65e` 部署后）

**目标**：把 R-3 的 OBS 项 -1b（来源流 `tool_call_status` 未观察到）恢复为正式断言，真实验证后端桥接 `592f5db65e`（通道内 `tool_call_status` 全量回投发起端队列）在真实环境生效。此前该桥接仅单元测试验证（回归用例 `AgentSessionToolSuspendTest.bridgedInFlightStatusesDoNotDisturbOriginRun`），未做真实环境复验。

**被验对象**：taiyiflow-dev `592f5db65e`（分支 `feature/agent-loop-graceful-shutdown`），本机融合网关部署（gunicorn :7860，进程启动晚于提交时间，已加载桥接代码）。

**harness**：`/tmp/tyf_r3/ToolrecVerifyOrigin.java`（基于 v3 `ToolrecVerify.java` 改造，临时验证程序，不入 SDK 仓库）。核心差异：
- 新增**发起端流直接观察**断言 A-1b/B-1b：来源会话 `StreamHook.onEvent` 内 `event.isToolCallStatus()` → `onToolCallStatus` 直接捕获，验证桥接后发起端流能收到 `tool_call_status`，无需另开 attach。
- 保留 attach 观察端断言 A-1/B-1 作为对照，验证桥接后两通道一致。
- 原 10 项断言（工具记录、result JSON、token_count、todo 任务本体执行）保持不变，验证无回归。

**结果矩阵（12/12 PASS，exit=0）**：

| 项 | 断言 | 结果 | 证据 |
|----|------|------|------|
| A-0 | 来源会话正常完成 | PASS | await 240s 内 finish |
| A-1 | attach 观察端 tool_call_status(send_todo) success + task_id（对照） | PASS | 观察端捕获 status=success |
| **A-1b** | **发起端流直接收到 tool_call_status(send_todo) success + task_id（OBS -1b 恢复）** | **PASS** | `[origin-stream] tool_call_status received: send_todo status=success`，task_id 与平台记录一致 |
| A-2 | 平台工具记录存在，message 级查询 200 非 404 | PASS | message 1d22c282 total=1 |
| A-3 | result JSON 字符串可解析 task_id；result_token_count>0 | PASS | — |
| A-4 | 记录 tool_type=built_in / via_client=false / status=success | PASS | — |
| A-5 | todo 任务真实执行 SUCCESS（平台终态 success） | PASS | worker onTaskFinish=SUCCESS |
| B-0 | 来源会话正常完成 | PASS | — |
| B-1 | attach 观察端 tool_call_status(list_collaboration_tasks) success + tasks（对照） | PASS | — |
| **B-1b** | **发起端流直接收到 tool_call_status(list_collaboration_tasks) success + tasks（OBS -1b 恢复）** | **PASS** | `[origin-stream] tool_call_status received: list_collaboration_tasks status=success` |
| B-2 | 平台工具记录存在且 result JSON 字符串含 total | PASS | — |
| B-3 | result_token_count>0；status=success | PASS | — |

**关键结论**：
1. **后端桥接 `592f5db65e` 真实环境生效**：发起端（start）流上可直接观察 `tool_call_status`，载荷与 attach 观察端一致（status=success、result 含 task_id/tasks）。R-3 的 OBS -1b 正式恢复为断言并通过。
2. **SDK 零改动即正确消费**：`AgentSessionImpl.handleStreamEvent` 的 `isToolCallStatus()` 分支只调 `notifyToolCallStatus` 派发 `StreamHook.onToolCallStatus`，不干扰正文/挂起/终态判定；发起端流与 attach 观察端双通道一致收到事件，无副作用（与单测 `bridgedInFlightStatusesDoNotDisturbOriginRun` 语义一致）。
3. **无回归**：原 10 项断言全部保持 PASS，D-TOOLREC-DICT 修复（`d03ccdaa98`）与桥接（`592f5db65e`）叠加后工具记录落库、result 序列化、todo 任务本体执行均正常。

**环境备注**：复验前 SSO 令牌过期（302），经 `get_sso_token` 刷新；`setup_targets.py` 重置 assistant/agentbot tyac 凭证（R-6 凭证重置会使旧 tyac 失效，须重新签发，与既有口径一致）。harness 自身会话全部正常释放，无泄漏。