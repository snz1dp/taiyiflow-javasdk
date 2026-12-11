# Plan: Java SDK 服务端优雅停机主动冻结恢复对齐（S 系列之后的 GS 系列）

- 日期：2026-12-03
- 状态：**GS-A–GS-D SDK 侧已实施（2026-12-03）；GS-E R2 worker MANUAL 恢复轮已于 2026-12-04 真实平台收口（r2t 轮 10/10 PASS，本机融合网关 + :7865 测试后端）**，期间修复 D-GS-RESUME-REG（resumeAgentLoop 重投撞 core 注册表）并加固 resume 通知 ack 终态去重与恢复 request_type 回传，全仓回归 1047 tests 通过；报告见 `acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md`。本文是 Java SDK 侧唯一权威实施计划，后续进展只更新本文
- 上游权威：`../taiyiflow-dev/.github/prompts/plan-agentLoopGracefulShutdownAndClientRecovery.prompt.md`（后端批次 1–4 与 Electron E1–E3 / CLI C1–C3 已实施，提交：后端 `261a3ae770`、Electron `cca2f0d4`、CLI `37679e6`+`d172439`，分支 `feature/agent-loop-graceful-shutdown`，未推送）
- 参照实现：Electron `cca2f0d4`（`agent-loop-control.js` 谓词 / SSE+WS lifecycle 接线 / `remote-run-observer.js` networkFreezeSeen / `useAgentLoopExecution.js` origin 转交）
- 影响模块：`taiyiflow-sdk-core`（主）、`taiyiflow-sdk-worker`（回归+补测）、`taiyiflow-sdk-collaboration`（观察项）；starter/plugins/browser 预期零改动
- 注意：上游计划 §2 明确「不改 Java SDK」，本计划是 Java SDK 侧的**独立跟进对齐**，不修改上游计划语义

## 1. 目标

后端实例收到 SIGTERM 进入 draining 后，会对本 worker 持有的每个 run 立即网络冻结：
`agent_loop_network_freeze_requested` → `agent_loop_checkpoint_created(network, ready)` → 原流 close（**不带** `run_finished:true`），随后协同/隧道 WS 以 1012 关闭，新 HTTP 一律 503 `server_draining`。Java SDK 作为控制者（TaiyiAgent 会话）与数字人执行体（DigitalWorker）必须：

1. 把服务端**主动**冻结（无 `error` 字段）识别为可恢复断连，落 `DISCONNECTED`，绝不落 `DONE`/`ERROR`/`PAUSED`。
2. freeze 事件丢失/乱序时，network checkpoint 事件本身也能证明冻结（补判定入口）。
3. 冻结后的 close 即使携带 `run_finished:true`（attach 订阅收口、跨实例重放）也不得误判完成——冻结标记优先（对齐 CLI `d172439` 修正）。
4. 恢复走既有有界通道：AUTO `recover()`（8 次、2–60s 退避）/ Worker `recoverDisconnectedSessions()`（connection.ready 恢复轮）/ 平台 `agent_loop.resume_requested` 通知；503 `server_draining`、`Retry-After`、1012、connection refused 全部按可重试处理，不重放 start、不重发用户输入。
5. user pause / cancel / tool_suspend 优先级不变；MANUAL 策略语义不变（外部驱动恢复）。

## 2. 非目标与不变量

- 不新增 `maintenance`/`server_paused` 等第三种暂停原因，不新增 `SessionState` 枚举值（复用 DISCONNECTED）。
- 不新增独立恢复接口；不改 `RecoveryPolicy` 语义：MANUAL 下主动冻结仍等外部驱动（worker 恢复轮/平台通知/调用方 resume()），不为停机把 MANUAL 改成自动。
- 不让 attach/观察路径获得执行权或自行 resume（worker `watchAdoptedOutcome` 只观察终态）。
- 不改普通 `EventError` 的重试策略；本期只保证「明确网络冻结信号后」的判定正确。
- 不保存 run 级实例 URL；多实例切换依赖平台负载均衡与共享状态（约束 8/10 不变）。
- 不绕过 taskId 幂等、resume lease、checkpoint 对账与 `isAutomaticRecoverySafe` 防重放。
- 协同 WS 既有无限有界重连（5s 起指数、60s 封顶）已天然吸收 1012，不重写。

## 3. 已核实现状（取证索引，2026-12-03）

### 3.1 后端协议面（../taiyiflow-dev，分支 feature/agent-loop-graceful-shutdown）

- freeze 事件载荷（`services/agent_loop/control.py:_publish_network_freeze_event`）：`name=agent_loop_network_freeze_requested` + `session_id/run_id/execution_attempt_id/run_status=network_freezing/pause_reason=network/requires_user_resume=false/retry_after=1/checkpoint_id=null/request_id=null`；以 `event: message` 封套发布。
- checkpoint 事件沿用 `agent_loop_checkpoint_created`：`checkpoint_status=ready/pause_reason=network/requires_user_resume=false`。
- 原始 start/resume 流冻结后的 close **不带** `run_finished:true`（上游计划 §3.1 明确不得改）；attach close 是订阅结束标记，可能带 `run_finished:true`。
- draining 门禁（`main.py` DrainingAdmissionMiddleware）：HTTP 503 + `Retry-After: 1` + body `{"error":"服务正在重启，请稍后重试","type":"server_draining","retry_after":1}`；新业务 WS 握手后立即 1012；`/health` liveness 200、`/api/health_check` readiness 503。
- 停机收口（`services/client/service.py:close_connections_for_shutdown`）：协同/主 CLI/隧道 WS 去重后 `close(1012, "service restart")`。
- Gunicorn master 先关 listener：drain 窗口后新连接是 **connection refused**，客户端必须与 503 同等有界重试。
- 排空预算：30s drain / 45s 应用 graceful / 60s 容器宽限；单实例重启总时长需小于客户端恢复预算（SDK 8 次退避约 2–8 分钟量级，覆盖充分）。

### 3.2 Java SDK 已具备（可复用，不重写）

- `AgentSessionImpl.recover()`（:1293）：AUTO 有界恢复，`listResumable` → `selectCheckpoint` → ready 且非 user/waiting → `resume(checkpoint)`；`recoveryBackoff`（:1420）2–60s 指数抖动；`recoveryMaxAttempts=8`（TaiyiAgent Builder 默认）。
- `beginDisconnect`（:1254）→ DISCONNECTED + AUTO 且 `isAutomaticRecoverySafe` 才自动 recover；MANUAL 等外部驱动。
- `handleStreamClose`（:1177）既有防误判优先级：PAUSING+serverClose→PAUSED；outstandingSuspensions→WAITING；`isSnapshotResumable`（attach ready 快照）→DISCONNECTED；无 serverClose 的 EOF→beginDisconnect。
- `RunContext`：run/checkpoint/attempt/event_id 追踪、waiting/uncertain 集合、attach 快照判定（D-AI2-CONSUMED 已修）。
- `RestClient.RestException`：`isNonRecoverable` 只列 400/401/402/403/404/422，**503 已按可重试**进入 recover 退避；`getDetailCode()` 已解析结构化 detail。
- `CloseCodes.describe(1012)` → "Unknown close code: 1012"，不在 `isNonRecoverableClose` 清单 → beginDisconnect 可重试（语义已对，仅描述缺失）。
- Worker：`recoverDisconnectedSessions()`（connection.ready 恢复轮，MANUAL 也生效）、`awaitRecovery()`（DISCONNECTED 不判失败，2026-12-03 断连假失败整改已落地）、`watchAdoptedOutcome`（DISCONNECTED 保持 pending）、平台 `resumeAgentLoop` 通知驱动 `resume(checkpoint)`。
- 协同 WS：`CollaborationPlugin.scheduleReconnect` 对任意 close（含 1012）与 onError 有界指数重连（5s×2^n 封顶 60s，无限轮次），ready 后触发 worker 恢复轮。
- 既有测试：`AgentSessionRecoveryTest.networkFreezeCheckpointDoesNotPauseSession`（network checkpoint + **EOF** → DISCONNECTED）、`attachToReadySnapshotSettlesDisconnectedNotDone` 等。

### 3.3 缺口（对照 Electron cca2f0d4 逐条核实）

- **G-1（高）主动 freeze 事件不识别**：`StreamEvent` 无 `agent_loop_network_freeze_requested` 谓词；`handleStreamEvent`（:1765）对该事件只走 `runContext.update` + StreamHook 透传，不标记冻结。Electron 对应 `isServerInitiatedNetworkFreeze`（name 主判定 + type/code/status/run_status=network_freezing 兼容，排除 user pause）。
- **G-2（高）冻结后 server close 误判 DONE**：freeze → network checkpoint → close 序列中，若 close 携带 `run_finished:true`（attach 订阅收口/重放）或未来后端形态变化，`handleStreamClose` 无 network 冻结分支，`serverCloseReceived=true` 直落 `completeDone`。现状原始流 close 不带 run_finished 时靠 `!serverCloseReceived` EOF 分支侥幸正确——**判定依赖传输形态而非冻结事实**，与上游「任何单一消息不是唯一事实源」冲突。Electron/CLI 均已改为**冻结标记优先于 run_finished:true**（CLI d172439 修正）。
- **G-3（高）network checkpoint + server close 同样误判**：`isUserPauseCheckpoint`/`isToolSuspendCheckpoint` 有分支，`pause_reason=network && requires_user_resume=false` 的 checkpoint-created 无分支；freeze 事件丢失时（跨实例 publish 失败）checkpoint 是唯一信号，随后 close 若带 run_finished:true 即误判 DONE。既有测试只覆盖 EOF 形态，未覆盖 close 哨兵形态。
- **G-4（中）retry_after 不消费**：freeze 载荷与 503 body/`Retry-After` 头的 `retry_after` 均未解析；现走固定 2s 起退避。上游口径「retry_after 只是提示，客户端仍执行自己的有界退避」——按提示下限对齐即可，非必须精确遵从。
- **G-5（低）1012 无协议描述**：`CloseCodes` 缺 `SERVICE_RESTART=1012` 常量与 describe 文案；日志/关闭原因显示 "Unknown close code: 1012"，不利排障与对照单测。
- **G-6（中）worker/协同侧无回归证据**：1012 协同断连 → 重连 → ready 恢复轮 → DISCONNECTED 会话 resume 的全链路、以及「冻结 close 带 run_finished:true 时 execute() 循环不误报任务成功」均无测试；`watchAdoptedOutcome` 对 DONE 的采信依赖 core 判定正确（G-2/G-3 修复后自然成立，需反证测试锁定）。
- **G-7（低）SSE 503 错误体透传**：`SseStreamClient` 非 2xx 时包 `RestException(status, errorBody)`，`server_draining` 的 `type/retry_after` 可经 `getDetail()` 取到但无人消费；与 G-4 合并处理。

### 3.4 明确不需要改的（防过度实施）

- attach 观察端独立 networkFreezeSeen（Electron E2/CLI C2）：Java 的 attach 复用同一 `AgentSessionImpl` 状态机与 `RunContext`，G-2/G-3 的冻结标记天然覆盖 attach 流；`isSnapshotResumable` 分支保留。不存在独立 observer 类，无需新增。
- origin 判定转交（Electron `restoreOriginNetworkRecovery`）：Java 会话即原控制者（client_id/device_id 由 SDK 自持），worker 收养路径走平台通知 + `attachWaiting`，无「非 origin 观察端」形态。
- 协同 WS 重连、心跳、kicked 处理：已满足，零改动。
- `StreamIdleWatchdog`、resume lease、`CheckpointToolResultsAdapter` 对账：零改动。

## 4. 设计定案（推荐，实施前可复议）

- **D1（冻结标记载体）= A（推荐）**：`RunContext` 新增 `networkFreezeSeen` 布尔（synchronized 既有风格），在 `update(StreamEvent)` 中按 G-1/G-3 谓词置位；`begin(chatRequest)` 清零（新执行开始，旧冻结事实失效——对齐 D-AI2-CONSUMED「新观察取代旧观察」）；`consumeNetworkFreeze()` 在 `beginDisconnect` 接受冻结断连时消费清零（一次冻结只驱动一次断连判定，重连后新冻结重新置位）。备选 B：AgentSessionImpl volatile 字段——否决，run 身份追踪已集中在 RunContext，分离会引入 run 切换清理遗漏。
- **D2（close 优先级）= A（推荐）**：`handleStreamClose` 在既有 PAUSING/suspensions/snapshot 分支**之后**、`completeDone` 之前插入：`serverCloseReceived && runContext.isNetworkFreezeSeen()` → `beginDisconnect(generation, "network-freeze", null)`。user pause/cancel/tool_suspend 优先级不变（冻结请求在后端本就返回 controlled 不覆盖）。`settleAfterStreamClose` 同步补该分支（工具执行中流被冻结收口的场景）。
- **D3（retry_after 消费）= A（推荐）**：freeze/checkpoint 事件与 503 `server_draining` 的 `retry_after`（含 `Retry-After` 头）作为**退避下限提示**：`recoveryBackoff` 首轮 delay 取 `max(既有抖动值, retry_after)`，上限仍受 `recoveryMaxBackoff` 约束；不缩短既有退避、不放大重试次数。解析失败静默忽略。备选 B：完全忽略——可接受但排障时 1s 提示与 2s 起步差异小，成本低顺带实现。
- **D4（MANUAL 语义）= A（推荐，维持现状）**：主动冻结落 DISCONNECTED 后，MANUAL 不自动 recover；worker 形态由 connection.ready 恢复轮/平台通知驱动（已有），纯 TaiyiAgent 形态由调用方 `resume()`。不为停机新增自动恢复开关。
- **D5（1012 常量化）= A**：`CloseCodes.SERVICE_RESTART=1012` + describe("Service restart (server draining)")；`isError(1012)=false` 维持（<4000），不进 `isNonRecoverableClose`。对照单测同步（开发约定：协议模型改动必须同步对照单测）。

## 5. 实施批次

### 批次 GS-A：协议模型与谓词（core/envelope）

涉及：`StreamEvent.java`、`EventConstants.java`（如需常量）、`CloseCodes.java`、对照测试 `StreamEventTest`/`CloseCodesTest`。

1. `StreamEvent.isNetworkFreezeRequested()`：`isNamedMessage("agent_loop_network_freeze_requested")`；兼容形态 `type/code/status/run_status == "network_freezing"`（对齐 Electron 谓词，排除 `name=agent_loop_pause_requested` 与 `pause_reason=user`）。
2. `StreamEvent.isNetworkResumableCheckpoint()`：`isCheckpointCreated() && pause_reason=network && requires_user_resume=false`（布尔解析用 `asBoolean(true)` 缺省保守——缺字段不当作可自动恢复；与 Electron `=== false` 严格判定对齐）。
3. `StreamEvent.getRetryAfterSeconds()`：named data `retry_after` 数值解析，非法返回 null。
4. `CloseCodes.SERVICE_RESTART=1012` + describe 文案（D5）。
5. 对照单测：与后端 `_publish_network_freeze_event` 载荷逐字段比对（含 checkpoint_id=null/request_id=null）；1012 描述与 isError 边界。

### 批次 GS-B：会话状态机接线（core/session）

涉及：`RunContext.java`、`AgentSessionImpl.java`。

1. `RunContext.networkFreezeSeen`：`update(StreamEvent)` 中 freeze 谓词或 network-resumable checkpoint 谓词置位（沿用既有 run_id 归属过滤——他 run 事件不得置位）；`begin()` 清零；新增 `isNetworkFreezeSeen()/consumeNetworkFreeze()`。
2. `handleStreamEvent`：freeze/network checkpoint 事件**不改写状态、不取消工具**（在途工具由后端冻结时终结，迟到结果按既有 late-result 防线丢弃），仅标记 + StreamHook 透传（保持零 Hook 兼容）。
3. `handleStreamClose`：按 D2 插入冻结分支（snapshot 分支之后、terminalStreamError 判定之前——冻结是确定性可恢复事实，优先于残留 terminal error 的 failRecovery；若 terminalStreamError 为 license 类仍走 failRecovery，见测试 T-B7）。
4. `settleAfterStreamClose`：补冻结分支，顺序与 close-handler 一致。
5. `beginDisconnect` 接受 "network-freeze" 原因时 `consumeNetworkFreeze()`；`recover()` 内 `startExecution` 开启新执行时经 `begin()` 自然清零。
6. D3：`recover()` 首轮退避消费最近一次冻结/503 的 retry_after 提示（`RestException.getDetail()`/`Retry-After` 头解析在 RestClient 或 recover 内就地完成，不扩 RestClient 公共面）。

### 批次 GS-C：worker 与协同回归（worker/collaboration，预期零主代码改动）

1. 反证测试：冻结 close（含 run_finished:true 形态）后 `execute()` 循环不得回报任务 success——`watchAdoptedOutcome`/run 循环对 DONE 的采信以 core 判定为前提。
2. 全链路测试：协同 WS 收 1012 → scheduleReconnect → connection.ready → `recoverDisconnectedSessions()` → DISCONNECTED 会话 `resume()`（MANUAL 下生效）→ 任务继续不假失败。
3. `awaitRecovery` 与冻结分支组合：DISCONNECTED("network-freeze") 期间 cancel/detach/invalidate 出口保持可达（复用断连假失败整改的测试骨架）。
4. 平台 `agent_loop.resume_requested` 通知与本地冻结恢复竞争：resume lease + `resumeGates` 去重只建立一个 resume（既有机制，补断言）。

### 批次 GS-D：测试矩阵（新增/扩展）

`AgentSessionRecoveryTest`（或新 `AgentSessionNetworkFreezeTest`）表驱动，SSE/WS 双传输镜像：

- T-B1 freeze → network checkpoint → close（无 run_finished）→ DISCONNECTED；AUTO 下第二请求 `execution_mode=resume`、input 为空、run_id 不变、checkpoint_id 正确。
- T-B2 freeze → checkpoint → close（**run_finished:true**）→ 仍 DISCONNECTED（G-2 核心反证；修复前该用例必须失败，留存取证）。
- T-B3 仅 network checkpoint（freeze 丢失）→ close（两种形态）→ DISCONNECTED（G-3）。
- T-B4 乱序：checkpoint 先于 freeze；freeze 后直接 EOF 无 close——均 DISCONNECTED。
- T-B5 重复 freeze + checkpoint + close 只触发一次断连/一次 recover（generation 与 lease 去重）。
- T-B6 user pause 在 freeze 前/后到达：PAUSING/PAUSED 优先，不自动恢复；`pause_reason=user` 的 checkpoint 不置冻结标记；cancel 同理。
- T-B7 license/401/403 等确定性失败仍 failRecovery，不被冻结标记吞掉。
- T-B8 attach 流：freeze + close(run_finished:true) → DISCONNECTED；既有 ready-snapshot 分支回归不破坏（D-AI2-CONSUMED 用例保持通过）。
- T-B9 503 `server_draining`（REST probe 与 SSE 建流两路）→ 有界退避不重放 start；retry_after 提示生效且不超 maxBackoff；8 次耗尽 → ERROR "Recovery attempts exhausted"。
- T-B10 1012 WS  close → beginDisconnect 可重试；4001/4003 等仍不可重试。
- T-B11 工具执行中冻结收口（settleAfterStreamClose 路径）：TOOL_CALLING → DISCONNECTED，迟到结果按既有防线处理。
- T-C1~C4 即批次 GS-C 各项。
- 回归：`./mvnw test`（全仓当前基线 999+ tests），重点 `AgentSessionRecoveryTest`/`AgentSessionExecutionControlTest`/`AgentSessionToolSuspendTest`/`AgentSessionTaskHandlerTest`/`WorkerRuntimeTest`/`StreamEventTest`。

### 批次 GS-E：真实平台验收（依赖后端分支部署）

前置：`feature/agent-loop-graceful-shutdown` 后端在本机融合网关环境部署（Gunicorn 形态），复用 DF-*/TS-* 夹具（/tmp/tyf_dflow、/tmp/tyf_ts 模式）。

- R-1 单实例：长任务进入模型流后 `podman stop --time 60`（SIGTERM）；断言 SDK 收 freeze+checkpoint、close 非 run_finished、DISCONNECTED；重启后 AUTO 经原网关地址 resume 成功；无第二个 start、无重复用户消息、已完成工具不重跑（ReportOutbox 对账）。
- R-2 worker 形态：同上但 MANUAL + 协同恢复轮驱动；任务平台终态 success，无假失败/假成功。
- R-3 draining 窗口：停机瞬间新 chat() 收 503 server_draining / connection refused，均有界重试；readiness 503、liveness 200。
- R-4 边界：user pause 与 SIGTERM 并发（用户优先）；客户端工具在途冻结；恢复期间再次重启；30s 排空超时 run 走租约回收不误报。
- R-5 协同 1012：停机收口阶段协同 WS 1012 → 重连 → ready → 恢复轮全链路日志取证。
- 验收报告落 `.github/prompts/acceptance-taiyiflowJavaSdk-graceful-shutdown.prompt.md`，AGENTS.md 登记。

## 6. 风险与开放问题

- **O-1 后端分支未合并/未部署**：GS-A~D 可先行（协议字段向后兼容，旧后端行为不变）；GS-E 必须等部署。发布顺序对齐上游 §11：先发 SDK 兼容改动，再依赖后端排空能力。
- **O-2 close 形态契约**：上游承诺原始流冻结 close 不带 run_finished:true，但 attach/重放可能带；本计划按「冻结标记优先」实现（与 CLI d172439 修正一致），不依赖该承诺。
- **O-3 requires_user_resume 缺省**：Electron 严格 `=== false`；Java 谓词对缺字段保守不置位（D1 已定），避免旧后端 network checkpoint 缺字段时误自动恢复。
- **O-4 与 S 系列（schedule 安全）/PN 系列无耦合**：改动面不重叠，可并行推进。

## 7. 完成定义

- [x] GS-A 协议谓词 + CloseCodes 对照单测通过。
- [x] GS-B 冻结标记 + close 优先级落地，T-B2/T-B3 反证用例修复前失败、修复后通过。
- [x] GS-C worker/协同零主代码改动 + 全链路回归通过。
- [x] GS-D 全仓 `./mvnw test` BUILD SUCCESS，无既有语义回归（user pause/tool_suspend/D-AI2-CONSUMED/断连假失败整改用例全绿）。
- [x] GS-E R2 worker MANUAL 恢复轮真实平台验收（2026-12-04，r2t 轮 10/10 PASS），报告落盘 `acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md`；期间修复 D-GS-RESUME-REG（重投复用/驱逐 core 注册会话）、resume 通知去重改为 ack 终态口径、恢复帧补 request_type。R-1/R-3/R-4/R-5 如需全矩阵复跑按报告环境项执行。
- [x] 本文更新实施状态、实际偏离与未闭环项。

## 8. 实施记录（2026-12-03，GS-A–GS-D 收口）

### 8.1 实际改动面

主代码（4 文件，全部 core；worker/collaboration/plugins/browser/starter **零主代码改动**，符合预期）：

- `transport/envelope/StreamEvent.java`：`isNetworkFreezeRequested()`（name 主判定 + run_status/status/type/code=network_freezing 兼容形态，排除 pause_reason=user）、`isNetworkResumableCheckpoint()`（pause_reason=network 且 **显式布尔 false**，缺字段保守不置位，Electron `=== false` 严格对齐）、`getRetryAfterSeconds()`（非负整数解析，非法 null）。
- `transport/envelope/CloseCodes.java`：`SERVICE_RESTART=1012` + describe("Service restart (server draining)")；isError(1012)=false 维持。
- `core/session/RunContext.java`：`networkFreezeSeen` + `retryAfterHintSeconds`；update(StreamEvent) 按谓词置位（沿用 run_id 归属过滤，他 run 事件不置位）；begin() 清零；`isNetworkFreezeSeen()/consumeNetworkFreeze()/getRetryAfterHintSeconds()/noteRetryAfterHint()`。
- `core/session/AgentSessionImpl.java`：
  - `handleStreamClose`：冻结分支插在 snapshot 分支之后、terminalStreamError 判定之前（D2）；**license 终态例外**——`terminalErrorType()` 为 license 码时不走冻结分支，仍 failRecovery（T-B7）；其余残留流错误不掩盖持久冻结事实，由检查点探测决定可恢复性。
  - `beginDisconnect`：CAS 成功后 `consumeNetworkFreeze()`（一次冻结驱动一次断连判定）+ `noteDrainingRetryAfter(error)`。
  - `startExecution`：resume/restart 模式 `consumeNetworkFreeze()`（与 consumeSnapshot 同位；attach 保留冻结观察）。
  - `recoveryBackoff`：retry_after 提示作首轮及后续退避**下限**，受 recoveryMaxBackoff 封顶，不缩短既有退避、不改重试次数（D3）。
  - `noteDrainingRetryAfter`：仅 HTTP 503 结构化 detail 的 retry_after；recover() probeError 路径同步消费。
  - `settleAfterStreamClose` 无需单独插分支：其 else 委托 handleStreamClose，冻结分支自然覆盖（T-B11 验证）。

### 8.2 测试矩阵落地

- `StreamEventTest` +5（freeze 载荷逐字段对照后端 publisher、兼容形态、user pause 排除、显式 false 保守判定、retry_after 解析）；`CloseCodesTest` +1（1012 可恢复非 error）。
- `RunContextTest` +7（置位/他 run 过滤/user pause 不置位/consume 一次断言/begin 清零/hint 记录）。
- 新增 `AgentSessionNetworkFreezeTest` 14 项（SSE 夹具，镜像 AgentSessionRecoveryTest 风格）：T-B1（AUTO resume 契约：execution_mode=resume/空 input/同 run_id/checkpoint 版本）、**T-B2/T-B3 反证已留存**（stash 主代码后运行：`expected: <DISCONNECTED> but was: <DONE>` ×2，修复后全过）、T-B4 乱序×2、T-B5 重复冻结一次恢复+resume close 权威 DONE、T-B6 user pause 优先、T-B7 license 不被冻结吞掉、T-B8 attach 冻结→DISCONNECTED→resume DONE、T-B9 503 server_draining 有界重试+retry_after 下限（elapsed≥900ms 且 <6s）+耗尽 ERROR 不重放 start、T-B10 1012 分类可恢复、T-B11 工具执行中冻结收口 TOOL_CALLING→DISCONNECTED。
- `AgentSessionTaskHandlerTest` +4（GS-C）：冻结 close 带 run_finished:true 不假成功（反证）+恢复轮 resume、不带 run_finished 形态、冻结等待中 cancel 出口、平台 resume 通知 already_running 与恢复轮去重（恰一条 resume）。32/32 过。
- `CollaborationPluginTest` +1：1012 onClose → scheduleReconnect 且 plugin 不停止。14/14 过。
- WS 传输镜像说明：core 单测夹具为 SSE（与既有 RecoveryTest 一致）；WS 与 SSE 共用同一 SessionEventQueue→handleStreamClose 状态机，冻结判定与传输无关；1012 的 WS 侧分类经 CloseCodes.describe→isNonRecoverableClose 前缀断言覆盖（T-B10），真实 WS 1012 全链路留 GS-E R-5。

### 8.3 偏离与说明

- D2 细化：冻结分支对 **license 终态错误让位**（计划 T-B7 要求），通过 `terminalErrorType()` 判 license 码实现；非 license 残留错误不掩盖冻结事实（后端冻结时原流不会再发业务 error，残留错误多为传输噪声，检查点探测兜底）。
- D3 实现为**每轮退避下限**（非仅首轮）：hint 在 begin() 清零前持续有效，语义仍是有界提示，测试证实不超预算。
- T-B10 以分类断言 + EOF 共享路径覆盖（SSE 夹具无法注入裸 WS close code），真实 1012 链路归 GS-E R-5。
- 全仓回归：`./mvnw test` **BUILD SUCCESS，1038 tests（48+659+126+13+145+33+14），0 失败 0 错误，1 skip（既有）**；本次新增测试方法 32 项（StreamEvent 5 + CloseCodes 1 + RunContext 7 + AgentSessionNetworkFreezeTest 14 + worker 4 + 协同 1），其余计数差来自 PN-A 收口后未重新统计的基线漂移。

### 8.4 未闭环项

- ~~**GS-E（待环境）**：后端 `feature/agent-loop-graceful-shutdown` 未合并部署，R-1~R-5 真实平台验收待执行~~ **已收口（2026-12-04）**：GS-E R2 worker MANUAL 恢复轮真实平台验收 10/10 PASS（报告 `acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md`），R1/R3/R4a/R4b/R5 同夹具通过；修复 D-GS-RESUME-REG（resumeAgentLoop 重投撞 core 注册表→复用/驱逐）+ resume 通知 ack 终态去重 + 恢复帧补 request_type，全仓 1047 tests 通过。发布顺序对齐上游 §11（SDK 兼容改动先行，旧后端行为不变——所有新谓词对旧协议载荷均不触发）。（2026-12-11 AT-C L-3a 回填）

### 8.5 GS-E 前置复核（2026-12-03 深夜，用户定案本轮继续挂起）

对 GS-E 环境前置与协议对照做了收口前复核，结论：**SDK 侧无遗留改动，GS-E 仅差后端部署**。

1. **后端分支现状**：`feature/agent-loop-graceful-shutdown` 本地与 origin 均在，HEAD `291e90be9f`（已 merge `feature/extplugins`，含 GS 立项后合并进来的新提交）；**未合入** `feature/extplugins`。本机 :7860 运行的是 `feature/extplugins` 的 VSCode debugpy + Gunicorn 调试会话（TaiyiflowUvicornWorker，workers=1），该分支 `main.py`/`server.py` 无 DrainingAdmissionMiddleware/排空逻辑——直接对其 SIGTERM 只会硬断连，不构成 GS-E 有效验收。
2. **部署路径已核实**（用户选择 defer，未执行）：分支差异 83 文件；运行面关键差异仅 `main.py`（+DrainingAdmissionMiddleware：HTTP 503 `server_draining`+`Retry-After:1`、WS 握手后 1012、`/health`+`/api/health_check` 放行）与 `server.py`（TaiyiflowServer.shutdown 先 `drain_local_agent_loops()` 再关连接；worker 5s 心跳防排空误判 timeout）。用户 `.vscode/launch.json` 已改为同款 gunicorn 启动参数（未提交），切分支重启调试会话即可部署。
3. **协议对照复核（对分支 HEAD，非立项时快照）**：`_publish_network_freeze_event` 载荷与 `StreamEventTest.NETWORK_FREEZE_REQUESTED_JSON` 逐字段一致（name/session_id/run_id/execution_attempt_id/run_status=network_freezing/pause_reason=network/requires_user_resume=false/retry_after=1/checkpoint_id=null/request_id=null，`event: message` 封套）；`shutdown.py` 常量 `SERVER_DRAINING_RETRY_AFTER_SECONDS=1`、默认排空 30s、`TAIYIFLOW_SHUTDOWN_DRAIN_TIMEOUT_SECONDS` 可调；`close_connections_for_shutdown` 以 `close(1012, "service restart")` 去重收口——均与 §3.1 取证一致，SDK 谓词/CloseCodes 无需跟随改动。
4. **在途工具冻结语义确认**：后端 `_request_network_freeze` 冻结成功时以 `pause_reason=network` 终结在途工具（`client_offline` + NETWORK_FREEZE_CLIENT_ERROR「网络恢复后客户端将尝试补报实际结果」）并中断回调；SDK 侧 late-result 防线（AgentSessionImpl 迟到结果丢弃 + CheckpointToolResultsAdapter 对账）语义匹配，GS-E R-4「客户端工具在途冻结」按此口径断言。
5. **回归复核（2026-12-04）**：收口提交 `29610d3` 后工作区干净，重跑全仓 `./mvnw test` **BUILD SUCCESS（exit 0）**，surefire 汇总 **1042 tests（core 659 + plugins 126 + browser 16 + collaboration 48 + worker 146 + starter 33 + examples 14），0 失败 0 错误，1 skip（既有）**。较 §8.3 的 1038 多 4 项，为收口后 worker 侧新增用例（含 DigitalWorkerDefaultFlowTest 5 项等）的基线漂移，非 GS 改动；GS 关键用例 AgentSessionNetworkFreezeTest 14 / AgentSessionTaskHandlerTest 32 / DigitalWorkerNotificationTest 9 全绿。

GS-E 执行清单（待用户切换后端分支后按 §5 批次 GS-E 执行）：R-1 单实例 SIGTERM 冻结恢复 / R-2 worker MANUAL 恢复轮 / R-3 draining 窗口 503+refused / R-4 边界并发 / R-5 协同 1012 全链路；夹具复用 DF-*/TS-* 模式，报告落 `acceptance-taiyiflowJavaSdk-graceful-shutdown.prompt.md`。