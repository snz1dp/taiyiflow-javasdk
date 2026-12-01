# Proposal: TaiyiFlow Java SDK — AI-2 attach 模式工具重派发与检查点冲突对齐提案

> **文档定位**：本提案由 Java SDK 仓 R5 边界验收批次 3（AI-2 tool-calls 对账）真实平台验收产出，编号 **D-AI2-ATTACH**（见 `acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md` §二）。与 H1/M2 安全对齐提案不同，本议题**涉及后端 producer loop 行为与 client_tool 事件协议**，不是纯客户端权限收紧；按「协议事实以 `../taiyiflow-dev` 后端代码为准」原则，修复须在后端定案，Java/Python SDK 按同一语义跟随，不在任一 SDK 单方面演化出去重逻辑。
>
> **状态**：**已重定性（2026-12-01 下午）——原缺陷定性作废，降级为观察项**。设计口径对齐结论：**网络冻结后 run 不会自己继续，必须 `execution_mode=resume + checkpoint_id`**；AI-2 原期望「仅 attach 就能让模型继续」是错的，正确顺序是 **attach（回放 + Outbox 冲刷）→ resume**。run17 剩余 3 项 FAIL 系验证程序仅 attach 未 resume 所致，不是后端缺陷定案。详见下方 §〇.1 口径修正；原分析保留存档。**本提案不构成任何 SDK「能力已实现」的说明，也不擅自修改后端。**
>
> **基线**：Java `41c096e`（main，2026-12-01）；后端 taiyiflow-dev 本机 127.0.0.1:7861（flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`）。
>
> **权威依据**：`../taiyiflow-dev` 后端代码（协议权威）；`../taiyiflow-pythonsdk` 镜像跟随参照。所有结论附代码证据与可复现探针（`/tmp/tyf_r5/b3/`）。

---

## 〇.1 口径修正（2026-12-01，权威，取代下方原结论）

**网络冻结后 run 不会自己继续，必须 `execution_mode=resume + checkpoint_id`。正确顺序：attach（回放 + Outbox 冲刷）→ resume。**

修正后的代码事实链（taiyiflow-dev 逐行核实）：

1. **attach 是纯观察端接入**（`services/agent_loop/events.py attach_agent_loop_run`）：回放历史事件 + 订阅后续事件，本身不驱动执行、不重派发工具。attach 不在 `freeze_on_disconnect` 集合（`endpoints.py:1036`）是设计：断连期间 producer loop 若仍健康则继续推进，attach 只是重新观察。
2. **network freeze 后 loop 停止**：`request_session_network_freeze`（session/crud.py:804）置 `network_freezing`，loop 到控制点写 network checkpoint 后以 `AgentLoopNetworkFrozenError` 非错误收尾（process.py:3708 注释明确「等待客户端重连后经 resume 重发本轮」）。**没有任何机制让冻结的 run 在 attach 后自行继续。**
3. **client_offline 是补偿通道**：冻结时非终态 client 工具统一置 `client_offline`（`fail_agent_loop_tool_calls_on_freeze`），它是唯一允许迟到真实结果覆写的终态（agent_client.py:1567-1606，覆写 success 并记 `compensated_at`）。Outbox 补传正是走这条通道。
4. **resume 对已结算 call 不重派发**：runtime.py:734-740 恢复集合含 `success`（含补偿覆写后）与 `client_offline`，直接恢复结果。attach 冲刷 → 平台 success → resume 恢复 → 模型继续，全链路语义自洽，**无需后端改动**。
5. **SDK AUTO 恢复已符合该口径**：`AgentSessionImpl.recover` 优先 `listResumable` 选 usable checkpoint 走 resume（execution_mode=resume + checkpoint_id），仅原 run 活跃且无可用检查点时才 attach。缺口在验证程序 `B3Ai2Verify.java` attach 分支：只 `session.attach()` 即等 run 完成，冻结场景未补 resume。

**处置**：
- D-AI2-ATTACH 原「后端 attach 重派发缺陷」定性**作废**；§三方案 A/B 与 §四决策点不再需要后端定案（保留存档）。
- run17「attach 后同 call 实时重派发 + 第 2 次执行」保留为**观察项 OBS-AI2**：若修正后的 attach→resume 全链路下仍复现重执行（executions>1），再重启本议题。
- **待办（已完成 2026-12-01）**：`B3Ai2Verify.java` attach 分支已修正为 attach（冲刷）→ 探测 ready checkpoint → `resume(cp)` 全链路，resume 对照分支同样经 attach 冲刷后 resume。重跑 attach run33 13/13、resume run7 13/13 全过，**executions=1、redispatches=0，OBS-AI2 未复现**，确认为 run17 竞态产物。过程中发现并修复 SDK 侧缺陷 D-AI2-SNAPSHOT（attach 到 network-freeze ready 快照被 `handleStreamClose` 误判 DONE；新增 run_snapshot 权威态识别，attach 落 DISCONNECTED 可恢复态、resume 消费快照后终态权威），详见 `acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md` §二。本议题维持关闭（非后端缺陷）。

---

## 〇、结论摘要（原始，已被 §〇.1 取代，保留存档）

| 编号 | 缺口 | 严重度 | 现状 | 建议 |
|------|------|--------|------|------|
| D-AI2-ATTACH | attach 模式断连不冻结 producer loop，客户端 Outbox 补传成功（平台 success）后，producer loop 仍重派发同一 call_id 工具；SDK 无 call_id 去重遂重新执行，最终 network freeze 检查点冲突 → run ERROR | 高（AI-2「不重新执行工具」核心承诺失效；真实平台必现于模型空响应诱因下） | 后端 attach `freeze_on_disconnect=False`；client_tool 事件不带 attempt_id/重派发标识；Java/Python SDK 均无去重 | 后端 attach 补偿后不重派发已结算 call（方案 A），或重派发携带标识 + SDK 条件重放（方案 B） |

本议题**改变后端 attach 恢复行为或 client_tool 事件协议**，须后端定案；SDK 侧去重只有在后端提供充分标识后才安全可行。

---

## 一、现状与证据

### 1.1 验收场景（AI-2 权威定义）

计划 `plan-taiyiflowJavaSdk-r5-boundary-acceptance.prompt.md` §AI-2：

> tool-calls 对账：制造「已执行未回传」（回报前断连），重启后走 Outbox 补传 → **不重新执行工具，平台结果一致**。

attach 模式语义（验证程序注释与后端代码一致）：attach 断连**不冻结** server run（`freeze_on_disconnect` 只覆盖 start/resume），run 仍 waiting；`attach()` → `replayPendingToolResults` → `flushNow` 补偿，模型继续。

### 1.2 后端关键代码

- `api/v1/endpoints.py:1035-1036`：
  ```python
  preserve_producer = input_request.execution_mode in {"start", "attach", "resume"}
  freeze_on_disconnect = input_request.execution_mode in {"start", "resume"}
  ```
  → attach 保留 producer 但**不冻结**。
- `services/agent_loop/events.py:1498` `attach_agent_loop_run`：纯观察端接入，replay 历史事件 + 订阅后续事件，**本身不重派发工具**。重派发来自仍在运行的 producer loop。
- `provider/openai/openai_wrapper.py:2765`：模型空响应抛 `No generation chunks were returned`，兜底重试（偶发诱因）。
- `services/agent_loop/checkpoint.py:159-172`：创建检查点时若已存在 active 检查点且非幂等/合法 replace → `AgentLoopCheckpointConflictError`。
- `services/mcp_tool/service.py:1165-1178` `_dispatch_client_tool` 事件 payload：
  ```python
  "context": {"session_id": ..., "run_id": ..., "message_id": ..., "user_id": ...}
  ```
  **不含 execution_attempt_id，无重派发标识。**
- 对照：checkpoint **resume** 路径 `services/agent_loop/runtime.py:734-740` 对已 `success` 的 call **直接恢复结果、不重派发**——这是正确语义，attach 路径未享有同等待遇。

### 1.3 SDK 关键代码（Java，Python 同构）

- `core/session/AgentSessionImpl.java:1849` `handleClientToolEvent`：收到 client_tool 即无条件 `dispatcher.dispatch` 执行，**无 call_id 去重**。注释明确 WAITING 冻结下「新到/迟到的工具事件仍执行并回传」（有意设计）。
- `core/session/AgentSessionImpl.java:696` `replayPendingToolResults`：attach 时先 `reporter.flushNow()`（同步补传，成功即 `outbox.delete`）+ `pruneAcknowledgedToolResults`。
- `transport/envelope/ClientToolCallParser.java`：只解析 id/name/arguments/flow_id/session_id/run_id/message_id，**不解析 attempt_id**。
- `core/session/RunContext.java`：只跟踪 waitingCallIds/uncertainCallIds，无「已结算 call」集合。

### 1.4 真实平台实测（2026-12-01，run17，TOTAL 12 PASS 9）

```text
PASS collaboration_presence_ready / tool_executed_once_phase1 (executions=1)
PASS disconnected_after_report_failure (state=DISCONNECTED)
PASS outbox_retained_result / outbox_payload_is_final_result / marker_persisted
PASS platform_record_success / platform_result_identical / outbox_drained (remaining=0)
FAIL no_reexecution        :: executions=2
FAIL run_completed         :: state=ERROR (AgentLoopCheckpointConflictError)
FAIL model_got_marker      :: 模型未回传 marker
```

attach 后事件流（实时 `tool_call_status` 证明非历史 replay）：
```
attach-flow → run_snapshot → start-flow → 模型推理 → tool_call
→ tool_call_status(实时) → client_tool(同 call_id) → [TOOL] executed(第2次)
→ agent_loop_network_freeze_requested → agent_loop_checkpoint_created
→ retry "No generation chunks were returned" → error AgentLoopCheckpointConflictError → close
```

事后 REST 查询冲突检查点 `66abb1f7`：`status=ready`，`waiting/pending/uncertain` 全空——工具结果已干净结算，run 却因检查点冲突崩溃。

---

## 二、影响面

- 任何 attach 模式恢复「已执行未回传」工具的场景：若 producer loop 在断连期间继续推进（模型重试/network freeze），补偿结果无法阻止重派发，工具被重新执行（副作用重复），run 因检查点冲突 ERROR。
- AI-2「不重新执行工具，平台结果一致」核心承诺在 attach 路径失效（resume 路径因 checkpoint 恢复对 success call 不重派发，预期不受影响，待对照验证）。
- 该缺口是**后端 attach 恢复行为边界**，非 SDK 移植偏差；SDK 无去重是有意设计（支持 uncertain/迟到工具/跨 attempt 重试），修复须后端定案。

---

## 三、建议方案（待后端决策）

### 方案 A（推荐）：后端 attach 补偿后不重派发已结算 call

producer loop 在 attach 客户端补传结果落库（平台 `success`）后，应像 checkpoint resume 路径（`runtime.py:734-740`）一样**直接恢复结果、不重派发**。需后端在 producer loop 的 origin-offline 等待/重派发判定中，识别「该 call 已被客户端补偿为终态」并跳过重派发。

- 优点：不改 client_tool 事件协议，SDK 无需改动；语义与 resume 路径统一。
- 风险：需后端确认 producer loop 重派发的精确触发条件与补偿落库的时序竞态窗口。

### 方案 B：重派发携带标识 + SDK 条件重放

后端 client_tool 事件 context 增加 `execution_attempt_id` 与 `redispatch=true` 标识；SDK 在「本地 Outbox 已有该 call 确定结果 且 同 attempt 且 标记重派发」时**重放结果而非重新执行**。

- 优点：SDK 可安全区分合法重执行与重派发。
- 代价：**协议变更**（client_tool 事件新增字段），Java/Python/Electron 三端解析与去重逻辑同步；须保留 uncertain/迟到工具/跨 attempt 的合法重执行不被误去重。

### 不推荐：SDK 单方面简单去重

「同 call_id 跳过」会破坏 uncertain 重执行、tool_suspend 迟到工具回传、跨 attempt 重试；且后端事件缺标识，SDK 无法可靠区分。**不在任一 SDK 单方面实施。**

---

## 四、决策记录（待填）

| 决策点 | 选项 | 结论 | 定案人/日期 |
|---|---|---|---|
| D-AI2-1 | 方案 A（后端不重派发） / 方案 B（协议标识+SDK重放） | **作废**：口径修正后冻结 run 须 attach→resume，resume 路径本就不重派发已结算 call，无需后端改动（见 §〇.1） | 口径对齐 2026-12-01 |
| D-AI2-2 | 若方案 B，client_tool 事件新增字段命名与三端解析口径 | **作废**（随 D-AI2-1） | 口径对齐 2026-12-01 |

---

## 五、测试与验收（定案后）

- 后端：attach 补偿后 producer loop 不重派发已结算 call 的回归用例；模型空响应诱因下 attach 恢复无检查点冲突。
- Java/Python：AI-2 attach 重跑 → 12/12 PASS（executions=1、state=DONE、模型回传 marker、Outbox drain）；resume 模式对照通过。
- 若方案 B：三端 client_tool 解析新增字段对照测试；uncertain/迟到工具/跨 attempt 合法重执行回归不变。
- 真实复验：`/tmp/tyf_r5/b3/B3Ai2Verify.java attach|resume`，日志归档本报告。

---

## 六、当前验证设施修复（本仓侧，已完成，与本提案后端定案无关）

1. 故障代理 `ai2_fault_proxy.py` 切流时机：等 client_tool 事件**完整块（含空行 `\n\n`）**转发后才切流（Java `SseStreamClient` 逐行解析遇空行才派发事件）。
2. 验证程序工具 handler `AtomicBoolean` 守卫只 arm 一次 block flag（避免恢复阶段第 2 次执行又拦截回报）。

修复后 AI-2 attach 前半段 8 项 + outbox_drained 共 9 项 PASS；剩余 3 项待本提案后端定案。