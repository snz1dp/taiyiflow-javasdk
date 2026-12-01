# R5 边界验收报告（批次 3–5：AH–AL）

> 状态：**执行中**（2026-11-29 起）
> 前置：批次 1（AD 远程 CDP）与批次 2（AG 容器形态）已各自出报告并通过。
> 本报告按计划 §十 要求逐项记录"通过/失败/待环境"三态；本地单测通过不计入真实验收。

## 一、批次 3 进度总览

| 用例 | 状态 | 证据 |
|---|---|---|
| AH-1 首帧九字段快照 | ✅ 通过 | `/tmp/tyf_r5/b3/ah-run6.log`（TOTAL 32 PASS 32） |
| AH-2 client_instructions 目录供应 | ✅ 通过 | 同上；默认不扫 home/workspace，显式目录（instr-approved）供应、诱饵目录（instr-home-decoy）不泄漏 |
| AH-3 attach/resume 首帧不漂移 | ✅ 通过 | 同上；attach 复用原 run_id、resume 携带 checkpoint id/version，tools/skills 快照一致（null≡[]），resume 不重发 instructions |
| AI-1 长工具不误判（短 idle 推导） | ✅ 通过 | `/tmp/tyf_r5/b3/ai1-run9.log`（TOTAL 5 PASS 5）：idle=5s，工具声明 90s 实际阻塞 20s，executions=1、toolMillis=20003、state=DONE、模型回传真实 elapsed_ms=20003 |
| AI-2 tool-calls 对账（Outbox 补传） | ✅ 通过（2026-12-01，attach→resume 全链路 + resume 对照各 13/13） | attach 模式 `/tmp/tyf_r5/b3/ai2-attach-run33.log`（TOTAL 13 PASS 13）、resume 对照 `/tmp/tyf_r5/b3/ai2-resume-run7.log`（TOTAL 13 PASS 13）。修复 SDK 缺陷 D-AI2-SNAPSHOT（attach 到 ready 快照误判 DONE）后，attach（回放+Outbox 冲刷，落 DISCONNECTED）→ 探测 ready checkpoint → `resume(cp)` 全链路：不重执行（executions=1/redispatches=0）、run DONE、模型回传 marker、平台记录 success/payload 一致、Outbox drain 全过。原 D-AI2-ATTACH"后端重派发缺陷"定性作废（见 §二），全链路下未复现重执行 |
| AI-3 notification.v1 闭环 | ✅ 通过（2026-12-01，16/16） | online `/tmp/tyf_r5/b3/ai3-online-run2.log`（8/8）、backlog `/tmp/tyf_r5/b3/ai3-backlog-run2.log`（4/4）、read `/tmp/tyf_r5/b3/ai3-read-run1.log`（4/4）。在线：真实任务终态触发 `notification.v1` deliver（category=task/event_type=task.finished，payload 含 task_id/status）→ SDK 自动 ack（`notification.ack`）→ 平台 `acked_at` 落库；离线积压：worker 离线期间产生通知，重连后 REST recent 兜底拉取 + deliver 补投 + ack 闭环；已读：`POST notifications/read` 后 `read_at` 落库、recent 不再返回未读。capability `notification.v1` 与实现一致。观察项 OBS-2：REST recent 兜底仅覆盖 unread，已 ack 未 read 的通知不重复投递（符合契约，非缺陷） |
| AI-4 子任务取消契约 | ✅ 通过（2026-12-01，7/7 + 幂等/pending 对照） | running 场景 `/tmp/tyf_r5/b3/ai4-fixed-run1.log`（TOTAL 7 PASS 7）：平台真实派单（REST create→WS task.dispatch）→ handler 阻塞执行 → REST `POST /collaborations/{id}/cancel`（request_id）→ WS `task.cancel` 送达 → handler 被 interrupt → cancelled 确认恰一次 → 平台终态 cancelled（version 5）、无 success/failed 回报、executions=1。重复 cancel 幂等：同 request_id 与异 request_id 二次 cancel 均不改终态（仍 cancelled/version 5/原 request_id）。pending 对照：先 cancel 后 worker 上线，平台 `cancelled_before_dispatch` 终态、重连后不派发（NO_DISPATCH）。修复 SDK 缺陷 D-AI4-CANCEL（见 §二）后复验通过；`TaskExecutorTest` 15/15 |

## 二、缺陷修复记录

### D-CAP：能力快照名字形态不一致导致长工具被拒（AI-1 阻塞缺陷）

- **现象**：AI-1 run7 中工具执行 0 次，模型收到 `Tool is not present in the subtask capability snapshot`。
- **根因**（前后端代码双向核实）：
  - SDK 首帧 `available_tools` 按 Electron 口径上报客户端形态名 `c_local_r5_long_probe`（`ToolCatalog.clientToolNames`）；
  - 后端 `load_client_mcp_tool_meta`（taiyiflow-dev `services/mcp_tool/utils.py`）匹配 `c_{server}_{tool}` 后，`_dispatch_client_tool` 下发的 `function.name` 是**裸本地名** `r5_long_probe`；
  - `ToolDispatcher` 能力快照校验用裸名查只含 `c_local_` 形态的集合 → 误拒。
- **修复**：
  - `ToolCatalog` 新增 `localClientToolName`/`isLocalClientForm`；`visible()` 同时接受两种形态；
  - `ToolDispatcher.capabilityAllows()`：裸名命中或 `c_local_{裸名}` 命中即放行；null 仍为不限、空集仍全拒、无关名仍拒（不放宽安全）。
- **对照单测**：`ToolDispatcherTest` 新增 `capabilitySnapshotAcceptsClientFormOfBareLocalToolName`、`capabilitySnapshotStillRejectsUnrelatedClientFormNames`；既有 `capabilitySnapshotCannotBeBypassedByTakeoverHook` 保持通过。
- **回归**：`./mvnw test` 全仓通过（core 438 项含新增；BUILD SUCCESS）。
- **真实复验**：`./mvnw install` 后重跑 AI-1 → run9 5/5 全过。

### D-RETRY-TEST：retry 快照断言过时（顺带修复的测试缺陷）

- `AgentSessionRetryRepeatTest.retryPreservesExplicitClientTypeAndToolSnapshot` 仍按旧契约断言 `available_tools[0].name`，与 D-TOOLS 契约（定义移入 `client_mcp_servers`、`available_tools` 只携带派生名）冲突。已更新断言为 `c_local_server_side_tool` + `client_mcp_servers.local[0].name`，并校验 retry 与首帧一致。非产品缺陷。

### D-AI2-SNAPSHOT：attach 到 network-freeze ready 快照被误判 DONE（AI-2 阻塞缺陷，已修复 2026-12-01）

- **现象**：口径修正后重跑 attach→resume 全链路，attach 阶段即落 `DONE`（`[ATTACH] settledEarly=true state=DONE`），验证程序据此跳过 resume，模型未继续、无 marker（`AI2-model_got_marker` FAIL）。
- **根因**（前后端代码 + 流事件三方核实）：
  - 网络冻结后 attach，后端回放 `run_snapshot`（`run_status=ready` + `checkpoint.status=ready`、`resume_stage=request_model`、waiting/uncertain 全空、`requires_user_resume=false`），随后以 `close {run_finished:true}` 收尾——`run_finished=true` 仅表示**订阅结束**（producer loop 未在 executing），**不代表模型已继续**；
  - SDK `handleStreamClose` 对 `serverCloseReceived && !hasOutstandingSuspensions()` 一律 `completeDone`。冻结快照的 waiting/uncertain 为空（call 已置 `client_offline`），`hasOutstandingSuspensions()=false` → 误判 DONE；
  - 此前 attach 分支能"碰巧"继续，是因为偶发竞态下 run 仍活跃（run_status=running）走了正常完成；稳定冻结场景必现误判。
- **修复**（本仓侧，已完成）：
  - `StreamEvent` 新增 `isRunSnapshot()/getRunStatus()/getSnapshotCheckpoint()`；
  - `RunContext` 记录 attach 快照权威态：`snapshotRunStatus` + `snapshotCheckpointResumable`（ready 且非 user-resume、waiting/uncertain 空）+ `snapshotConsumed`；`isSnapshotResumable()` 仅在 `run_status=ready && checkpoint ready && !consumed` 为真；`begin()` 重置；
  - `handleStreamClose` 在 `completeDone` 前增加分支：`serverCloseReceived && isSnapshotResumable()` → `beginDisconnect("attach-snapshot-resumable")`（落 DISCONNECTED 可恢复态，MANUAL 由调用方探测 checkpoint 后 resume，AUTO 直接 recover→resume）；
  - `startExecution` 仅在 `execution_mode=resume/restart` 时 `consumeSnapshot()`——attach 自身保留快照可观察，resume 开始后快照失效，其终态 close 权威落 DONE（避免 resume 后再次误判 DISCONNECTED）。
- **对照单测**：`RunContextTest` 新增 7 项（ready 快照可恢复 / running 不可恢复 / waiting 不可恢复 / user-resume 不可恢复 / 无 checkpoint 不可恢复 / consume 后失效 / begin 重置）；`AgentSessionRecoveryTest` 新增 3 项（attach ready 快照落 DISCONNECTED 非 DONE / attach running 快照仍 DONE / attach→resume 后 DONE 且 resume 首帧携带 checkpoint id/version）。
- **回归**：`./mvnw test` 全仓 839 项通过（0 失败 0 错误 1 跳过；BUILD SUCCESS）。
- **真实复验**：attach 模式 run33 13/13、resume 对照 run7 13/13 全过；全链路下 executions=1、redispatches=0，未复现 run17 的"重派发"现象（印证原 D-AI2-ATTACH 系竞态产物）。

### D-AI2-ATTACH：【已重定性 2026-12-01】原"attach 重派发缺陷"实为验证口径错误——冻结后必须 attach→resume

> **口径修正（2026-12-01，权威）**：网络冻结后 run **不会自己继续**，必须 `execution_mode=resume + checkpoint_id` 才能驱动模型继续。原 AI-2 验证程序期望"仅 attach 就能让模型继续"是**错的**；正确顺序是 **attach（回放 + Outbox 冲刷）→ resume**。run17 的 FAIL 3 项（executions=2 / run ERROR / 无 marker）系仅 attach 未 resume、恰逢断连窗口内偶发 network freeze 的竞态产物，**不构成后端缺陷定案**。跨 SDK 提案 `proposal-taiyiflowJavaSdk-ai2-attach-redispatch.prompt.md` 已按此重定性（见该文档 §〇 修正）。以下原始分析保留作过程记录。
>
> **修正后的代码事实链**（taiyiflow-dev 逐行核实）：
> 1. attach 是纯观察端接入（`events.py attach_agent_loop_run`）：回放历史 + 订阅后续事件，本身不驱动执行；`endpoints.py:1036` attach 不在 `freeze_on_disconnect` 集合，断连期间 producer loop 若仍健康则继续推进——这是设计而非缺陷。
> 2. 若断连窗口内发生 network freeze（如模型空响应兜底重试触发），`request_session_network_freeze`（session/crud.py:804）置 `network_freezing`，loop 执行到控制点写 network checkpoint 后**停止**（`AgentLoopNetworkFrozenError` 非错误收尾，process.py:3708 注释明确"等待客户端重连后经 resume 重发本轮"）。
> 3. 冻结时非终态 client 工具统一置 `client_offline`（`fail_agent_loop_tool_calls_on_freeze`），**该状态是唯一允许迟到真实结果补偿覆写的终态**（agent_client.py:1567-1606，覆写为 success 并记 `compensated_at`）——这正是 Outbox 补传的设计通道。
> 4. resume 路径（runtime.py:734-740）对已 `success`（含补偿覆写后）的 call **直接恢复结果、不重派发**；`client_offline` 也在恢复集合内。因此 attach 冲刷 Outbox → 平台 success → resume 恢复结果 → 模型继续，全链路语义自洽。
> 5. SDK AUTO 恢复（`AgentSessionImpl.recover`）已实现该顺序语义：优先 `listResumable` 选 usable checkpoint 走 `buildResumeRequest`（execution_mode=resume + checkpoint_id），仅原 run 仍活跃且无可用检查点时才 attach。缺口仅在**验证程序**：attach 分支只调 `session.attach()` 即等待 run 完成，未在冻结场景下补 resume。
>
> **待办（已完成 2026-12-01）**：`B3Ai2Verify.java` attach 分支已修正为 attach（冲刷）→ 探测 ready checkpoint → `resume(cp)` 全链路；resume 对照分支同样经 attach 冲刷 Outbox 后 resume（network-freeze checkpoint 的 waiting/uncertain 为空，resume.tool_results 不携带结果，迟到结果走 client/call/result 补偿通道）。重跑 attach run33 13/13、resume run7 13/13 全过。过程中发现并修复 SDK 缺陷 D-AI2-SNAPSHOT（attach ready 快照误判 DONE，见上）。run17"attach 后同 call 实时重派发"在全链路下未复现，确认为竞态观察项，提案 `proposal-taiyiflowJavaSdk-ai2-attach-redispatch.prompt.md` 维持重定性（非后端缺陷）。

#### 原始分析（2026-12-01 上午，定性已被上文修正取代，保留存档）

- **现象**：AI-2 attach 模式 run17（`/tmp/tyf_r5/b3/ai2-attach-run17.log`，TOTAL 12 PASS 9）。工具执行一次→回报前断连→Outbox 保留→attach 补传成功（平台记录终态 `success`、payload 一致、Outbox drain）均通过；但 attach 后后端**重派发同一 call_id 的 client_tool**，SDK 重新执行（executions=2），随后 `AgentLoopCheckpointConflictError`（运行已存在活跃智能体循环检查点）→ run ERROR、模型未回传 marker。
- **根因**（前后端代码 + 日志 + REST 查询三方核实）：
  - attach 模式后端 `freeze_on_disconnect=False`（taiyiflow-dev `api/v1/endpoints.py:1036`），客户端断连期间 **producer loop 不冻结、继续推进**；
  - 模型偶发空响应触发 `No generation chunks were returned` 兜底重试（`provider/openai/openai_wrapper.py:2765`）→ network freeze → 创建检查点；
  - SDK attach 时 `replayPendingToolResults`→`flushNow` 同步补传结果成功（平台 `success`），但**未能阻止 producer loop 重派发同一 call**（attach 后出现实时 `tool_call_status` 事件，证明是实时重派发而非历史 replay）；
  - SDK `handleClientToolEvent`（`core/session/AgentSessionImpl.java:1849`）**无 call_id 去重**，收到重派发即重新执行；
  - 第 2 次执行后 network freeze 再创建检查点，与已 active 检查点冲突（`services/agent_loop/checkpoint.py:171`）→ ERROR。
  - 事后 REST 查询冲突检查点为 `ready` 且 `waiting/pending/uncertain` 全空——工具结果其实已干净结算，run 却因检查点冲突崩溃。
- **验证设施修复（本仓侧，已完成）**：
  - 故障代理 `ai2_fault_proxy.py` 切流时机：必须等 client_tool 事件**完整块（event 行+data 行+空行 `\n\n`）**转发后才切流，否则 Java `SseStreamClient` 逐行解析遇空行才派发事件，会丢失 client_tool 致工具不执行；
  - 验证程序工具 handler 用 `AtomicBoolean` 守卫**只 arm 一次 block flag**，避免恢复阶段第 2 次执行又拦截回报（修复后 `outbox_drained` 转 PASS）。
- **SDK 去重可行性评估（结论：单方面加去重不安全）**：
  - SDK 无 call_id 去重是**有意设计**——支持 uncertain 重执行、tool_suspend 迟到工具回传（`handleClientToolEvent` 注释明确 WAITING 冻结下迟到工具仍须执行）、跨 execution_attempt 重试；简单"同 call_id 跳过"会破坏这些合法场景；
  - 后端 `_dispatch_client_tool`（`services/mcp_tool/service.py:1165`）构造的 client_tool 事件 context **只含 session_id/run_id/message_id/user_id，不含 execution_attempt_id 也无重派发标识**；SDK `ClientToolCallParser` 同样只解析这些字段 → SDK **无法区分**"合法重执行"与"应去重的重派发"。
- **处置**：真正修复点在后端（attach 模式 producer loop 不应在结果已补偿后重派发同 call，或重派发须携带 attempt_id/重派发标识供 SDK 识别）。已整理为跨 SDK 对齐提案 `proposal-taiyiflowJavaSdk-ai2-attach-redispatch.prompt.md`，**待后端定案**；本仓不擅自改后端、不单方面加 SDK 去重。resume 模式（start-mode freeze→checkpoint 恢复，后端对 success call 不重派发）待执行以对照。

### D-AI4-CANCEL：cancelled 终态确认走 REST PATCH 被后端 422 拒绝（AI-4 阻塞缺陷，已修复 2026-12-01）

- **现象**：AI-4 首轮真实验收中，worker 收到 `task.cancel` 并中断 handler 后，`PlatformTaskReporter.cancelled` 发 REST `PATCH /collaborations/{id}`（status=cancelled）被后端 **422** 拒绝；取消确认无法落库，任务停留在 acknowledged。
- **根因**（前后端代码双向核实）：
  - 后端 `ClientCollaborationTaskUpdate`（taiyiflow-dev `api/v1/client_collaboration.py`）的 status 枚举仅 `acknowledged/running/success/failed/offline`，**不含 cancelled**——REST PATCH 通道从 schema 层就不接受取消终态；
  - 取消终态的权威通道是协同 WS `task.status(status=cancelled)`：后端 `_resolve_feedback_status` 允许 cancelled 并幂等落库（Electron 同款口径）；
  - SDK `PlatformTaskReporter.cancelled` 误走 `reportTask` REST 路径（`tasks.cancelled`），且 `CollaborationPlugin.send` 对 null socket 静默返回，即使改走 WS 也可能静默丢确认。
- **修复**：
  - `PlatformTaskReporter` 新增 `CancelledStatusSender` SPI；非 schedule 任务的 cancelled 回报改为：REST 只读快照（幂等短路：已 cancelled 且 cancel_request_id 一致不重发；`requireMutable` 防覆写他态终态）→ 经发送器走 WS `task.status(status=cancelled, expected_version, status_payload.cancel_request_id)`；发送器未接线或 WS 不可用时**抛异常**进入 `REPORT_UNKNOWN`，`connection.ready` 后 `flushUnknownReports()` 补传，绝不静默丢弃；`reportTask` 移除 cancelled 分支；
  - `CollaborationPlugin.sendTaskStatus` 新增 4 参重载（携带 status_payload），WS 未建立（socket 为 null，与 send 实际投递条件一致）时抛 `IllegalStateException`；
  - `DigitalWorker` 构造时为默认 `PlatformTaskReporter` 接线发送器（collaboration 插件未启动时同样抛异常走补偿）；schedule 任务 cancelled 仍走 `reportSchedule`（run report 通道接受 cancelled，不变）。
- **对照单测**：`PlatformTaskReporterTest` 重写 cancelled 用例为 WS 通道断言（REST 只 GET 不 PATCH、重复回报不重发、无发送器抛异常、发送失败传播 + 终态快照幂等短路），6/6；`TaskExecutorTest` 15/15。
- **回归**：`./mvnw test` 全仓 **841 项** BUILD SUCCESS。
- **真实复验**：`ai4-fixed-run1.log` 7/7 全过，平台终态 cancelled（version 5，cancel_request_id 一致）；重复 cancel（同/异 request_id）与 pending 先取消场景均幂等一致。
- **文档**：`docs/execution-control.md` 子任务取消契约"执行方确认"条目已更新为 WS 通道口径。

## 三、遗留观察项

- **OBS-1（间歇零事件 + 看门狗超时）**：ai1-run5/6/8 出现首帧后 5–8s 内零流事件即触发 `Stream idle watchdog timed out`（executions=0）。run7/run9 同配置正常。初步归类为平台侧首事件延迟（模型思考期无 heartbeat 到达）与 5s 极短 idle 的叠加，非工具期误杀（AI-1 验收目标本身已通过）。后续若复现，需核对看门狗"注册工具时长下限"是否应在 run 开始即生效，而非仅在工具执行期生效；暂不阻塞批次 3。
- **OBS-2（notification.v1 观察面）**：REST recent 兜底仅返回 unread 通知；已 ack 未 read 的通知不会经 recent 重复投递（read 与 ack 是两个独立维度）。符合后端契约，非缺陷；验收程序需以 `acked_at`/`read_at` 分别断言，不能以 recent 返回空推断 ack 失败。

## 四、环境口径

- 平台：本机 taiyiflow-dev（127.0.0.1:7861），直连后端（X-Credential-* 身份），flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- 验收程序：`/tmp/tyf_r5/b3/B3AhVerify.java`、`B3Ai1Verify.java`、`B3Ai2Verify.java`、`B3Ai3Verify.java`（+`ai3_platform.py` 驱动）、`B3Ai4Verify.java`（+`ai4_platform.py` 驱动）；日志 `ah-run6.log`、`ai1-run9.log`、`ai2-attach-run33.log`、`ai2-resume-run7.log`、`ai3-online-run2.log`、`ai3-backlog-run2.log`、`ai3-read-run1.log`、`ai4-fixed-run1.log`。
- 副作用控制：独立会话前缀 `r5-b3-`，探针工具无业务副作用。