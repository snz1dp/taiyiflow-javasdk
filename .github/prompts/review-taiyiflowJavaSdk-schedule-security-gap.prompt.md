# 审查报告：Java SDK 定时任务链路与安全守卫对齐差距（Schedule & Security Gap Review）

- 日期：2026-12-02
- 审查人：智能体（三仓逐行对照）
- 对照基准：
  - Electron：`../taiyiflow-electron`（HEAD `ff1c50e2`，2026-12-02「fix(agent): 拦截 git 配置注入与加载器环境变量」）
  - 后端：`../taiyiflow-dev`（协议与行为权威来源）
- 性质：**审查报告，非实施计划**。整改需另立实施计划或经用户确认后按本报告 §5 顺序执行。
- 关联文档：
  - `.github/prompts/proposal-taiyiflowJavaSdk-cross-sdk-security-alignment.prompt.md`（M2 基础版已实施，本报告 §3 是其增量差距）
  - `.github/prompts/review-taiyiflowJavaSdk-capability-gap.prompt.md`（2026-11-19 能力差距审查，本报告为 2026-12-02 增量复查）
- 实施进展：
  - 2026-12-02：P0 安全批次（G-1/G-2）+ P0 功能批次（S-1/S-2/S-3/S-4）已落地（见 §5）。
  - 2026-12-04：S-14（notice/voice_broadcast 调度，原 P-5）随 PN-D 落地（见 §2.2 S-14）。
  - **2026-12-06：P1 执行批次（S-8/S-9/S-10）+ P1 回报批次（S-11，含 S-13 duration_ms 顺带）已落地**——schedule 执行侧消费 metadata.reasoning/model/request_mode/timeout_seconds，command 模式走 ShellPlugin 沙盒边界（D3），超时按 timeout 回报，结果增 summary（末段/剥 think/≤100 字）与 duration_ms；新增 `ScheduleCommandExecutor`/`TaskTimeoutException` 两文件，改动 core 2 文件 + worker 7 文件；`AgentSessionTaskHandlerTest` 新增 12 项 schedule 对照/反证用例，core `StreamEventTest` 25/25、worker 全量回归 BUILD SUCCESS 零回归。
  - 提议：本批次（S-8/S-9/S-10/S-11）的设计与实现由新模型「**Qwen4-35B-A3B**」完成，特此登记以便追溯模型版本与产出对应关系。
  - **2026-12-06：P2 首批（S-5/S-6）已落地**——create 缺省注入当前会话工作区目录（仅 create）；cleanScheduleParams 镜像 Electron 清理互斥调度参数（create + 改类型 update，置 null 语义），顺带补齐 delay_seconds 列与 once 二选一本地校验；改动仅 plugins 模块 ScheduleTools 一文件，`ScheduleToolsTest` 34→45 项（含 3 项反证），plugins 模块回归通过。
  - **2026-12-06：P2 第二批（S-12）已落地**——recoverDisconnectedSessions 由单轮改每会话独立虚拟线程阶梯驱动器：10 轮延迟阶梯（1/2/5/10/20/30×4 秒，镜像 Electron agent-loop-recovery-policy.js）、查询失败不计轮、每轮续跑前只读探测检查点与会话执行状态、waiting 检查点不重放、轮次用尽仅本地 interrupt 收口（零平台 cancel，约束 8）；改动仅 worker 模块 AgentSessionTaskHandler 一文件 + 测试，`AgentSessionTaskHandlerTest` 54→59 项（新增 5 项含 2 项反证），worker 181 tests BUILD SUCCESS 零回归。

## 0. 审查方法与范围

本轮以 Electron 近期提交为线索做定向对照，全部结论均有代码证据（文件与行号以审查当日 HEAD 为准）：

- Schedule 增强提交：`c1f1369d`（11-24 创建携带路由标识）、`65a79086`（11-24 扩展字段收敛 metadata_payload）、`034d03c7`（11-25 执行汇总写入 result_payload.summary）、`a8998a13`（11-26 十轮恢复）、`bde8491b`（11-27 恢复失败不计轮）、`6cb121ec`（11-28 恢复前查会话状态）。
- 安全提交：`ff1c50e2`（12-02 git 注入键三层拦截 + guardLoaderEnv）。
- Java 侧核对文件：`ScheduleTools.java`、`ScheduleClient.java`、`AgentSessionTaskHandler.java`、`TaskExecutor.java`、`BuiltinPlugins.java`、`TaiyiFlowAutoConfiguration.java`、`DigitalWorker.java`、`DangerousCommandGuard.java`、`ShellPlugin.java`、`StreamEvent.java`、`RunContext.java`。
- 后端核对文件：`api/v1/schemas.py`（ClientScheduleTaskCreate/Update/RunReport）、`services/schedule/router.py`、`services/schedule/executor.py`、`services/client/service.py`（report_schedule_run）。

未在本轮复查的范围（沿用既有审查结论）：媒体理解、浏览器、SKILL 供应、执行控制、审批挂起（AA–AL、TS 系列已收口）。

## 1. 总体结论

| 区域 | 结论 |
|------|------|
| 定时任务创建侧（ScheduleTools） | **7 项差距**，其中 4 项高危：扩展字段被后端静默丢弃、reasoning/model 不持久化、update 无读合并写、路由标识缺失导致任务派往桌面端 —— **S-1~S-4 已于 2026-12-02 修复（P0 功能批次），S-5/S-6 已于 2026-12-06 修复（P2 首批），S-14 已随 PN-D 落地，S-7 装配决策已于 2026-12-06 实施（P2 第三批，D1 按建议定案）；创建侧全部收口** |
| 定时任务执行侧（AgentSessionTaskHandler） | **6 项差距**，其中 3 项高危：metadata.reasoning/model 不消费、request_mode（含 command 模式）被忽略、timeout_seconds 无客户端预算执行 —— **S-8/S-9/S-10 高危项已于 2026-12-06 修复（P1 执行批次），S-11 summary 已于同批修复（P1 回报批次）** |
| 安全守卫（DangerousCommandGuard） | M2 基础版已对齐；`ff1c50e2` 增量**未复刻**：git 注入键覆盖不足（约 20 个键/子键族放行）、`--config-env` 语义差异；guardLoaderEnv 属边界差异非漏洞 |
| 装配 | `BuiltinPlugins.registerSchedules` 全仓无生产调用方，数字员工默认不具备 schedule 工具（需集成决策） |

## 2. 定时任务（Schedule）链路差距

### 2.1 创建侧（taiyiflow-sdk-plugins/.../schedule/ScheduleTools.java）

#### S-1【高】扩展字段被后端静默丢弃 —— **已于 2026-12-02 修复（P0 功能批次）**

- Java 现状：`CREATE_FIELDS` 把 `session_mode`、`timeout_seconds`、`mcp_server_ids`、`skill_names` 复制到请求顶层（ScheduleTools.java:47-50、185-186）。
- 后端事实：`ClientScheduleTaskCreate`（schemas.py:4291-4330）**没有这四个列**，pydantic 默认忽略额外字段——用户设置的会话模式/超时/MCP/技能全部丢失，且不报错。
- Electron 对照：`schedule-tool-handle.js` 定义 `SCHEDULE_OPTION_KEYS = ['session_mode','timeout_seconds','mcp_server_ids','skill_names']`，`pickScheduleOptions` 把它们从 payload 摘出并写入 `metadata_payload`（后端唯一持久化通道，JSON 列）。
- 整改方向：Java create/update 同样收敛到 `metadata_payload`；工具 schema 对外参数名可保持不变。

#### S-2【高】不持久化 reasoning/model —— **已于 2026-12-02 修复（P0 功能批次）**

- Electron：创建时把当前会话的 `currentFeatures.reasoning === true` 与 `currentFeatures.model` 写入 `metadata_payload`（schedule-tool-handle.js handleScheduleCreate），「触发时界面上选了什么已无关，深度思考与模型必须随任务落库」。
- Java：SCHEDULE_PROPERTIES 无 reasoning/model 参数，也不读会话能力快照。取数路径现成：`ToolContext.getCapabilities()` 已含 reasoning/model（由 `RunContext.capabilitiesForTool()` 从 sessionConfig 提取）。
- 整改方向：创建时从 `context.getCapabilities()` 读取并写入 metadata_payload；同时暴露可选工具参数允许显式覆盖。

#### S-3【高】update 不做 metadata 读-合并-写 —— **已于 2026-12-02 修复（P0 功能批次）**

- 后端事实：`metadata_payload` 是**整体替换**（ClientScheduleTaskUpdate 直接覆盖 JSON 列）。
- Electron：更新任一扩展项前先 `GET /agents/client/schedules/{id}` 取回已保存的其余项再合并（schedule-tool-handle.js handleScheduleUpdate）。
- Java：直接 PATCH；且 `ScheduleClient` **没有单任务 GET 方法**（仅 list/create/update/delete/enable/disable/runs/getRun/report）。
- 整改方向：ScheduleClient 补 `get(scheduleId)`；ScheduleTools.update 在携带任一扩展字段时先 GET 合并。

#### S-4【高】缺路由标识，任务被派往桌面端 —— **已于 2026-12-02 修复（P0 功能批次，D2 按建议定案）**

- 后端事实：`route_schedule_task`（router.py:84-85）在 `client_type` 缺省时**默认路由到 desktop**；`_route_to_client` 按 client_id/device_id 判定目标客户端在线。
- Electron：创建/列表均带 `getDesktopRouteInfo()`（client_type/client_id/device_id，提交 c1f1369d）。
- Java：ScheduleTools 一个路由字段都不传。DigitalWorker 场景下创建的任务会被派发到用户桌面端而非 worker 自身，或因桌面端不在线而路由失败。
- 整改方向：从 worker 身份/协同握手信息注入 client_type/client_id/device_id；TaiyiAgent 主动形态需明确路由策略（决策点 D2）。

#### S-5【中】创建时不默认注入当前工作区目录 —— **已于 2026-12-06 修复（P2 首批）**

- Electron：`payload.working_directory` 缺省时兜底 `store.agentWorkspace || store.sessionGroupWorkspaceDir`，避免 LLM 遗漏导致执行目录为空。
- Java：`context.getWorkspace()` 可用但未使用。
- **已实施（2026-12-06）**：`ScheduleTools.create` 在 working_directory 缺省/空白时注入 `context.getWorkspace()`（Builder 已保证绝对+归一化路径）；workspace 为 null 时不注入、不伪造（反证用例覆盖）；显式入参优先；**仅 create 兜底，update 不注入**（Electron 同款，避免覆盖已保存目录）。对照单测 `createDefaultsWorkingDirectoryToSessionWorkspace` / `createKeepsExplicitWorkingDirectoryOverWorkspace` / `createWithoutWorkspaceOmitsWorkingDirectory` / `updateDoesNotInjectWorkspaceDirectory`。

#### S-6【中】不做互斥调度参数清理 —— **已于 2026-12-06 修复（P2 首批）**

- 后端事实：`validate_schedule_fields`（schemas.py:4390-4406）要求 delay_seconds/run_at/interval_seconds/cron_expr **必须且仅能提供一个**，且与 schedule_type 一致。
- Electron：`cleanScheduleParams` 把非当前调度类型的参数置 null（create 与改类型的 update 都清理）。
- Java：原样透传，LLM 多传参数时直接 422。
- **已实施（2026-12-06）**：
  - 新增 `cleanScheduleParams(payload)`（镜像 Electron schedule-tool-handle.js:429-443）：once 置 null interval_seconds/cron_expr；interval 置 null run_at/delay_seconds/cron_expr；cron 置 null run_at/delay_seconds/interval_seconds。**置 null 而非删除**——后端 Pydantic 校验把 null 计为未提供（`is not None`/`bool()`），与 Electron 语义一致。
  - create 在 copyFields 后清理；update 仅在携带 schedule_type（改类型）时清理，不改类型时 payload 原样透传（反证用例覆盖）。
  - 顺带补齐 `delay_seconds`：CREATE_FIELDS 与工具 schema 增列（后端 once 支持 delay_seconds 或 run_at 二选一，schemas.py:4400-4402）；`validateSchedule` once 分支改为 run_at/delay_seconds 恰一（双传/零传/非正整数均本地拒绝，零平台副作用）。
  - 对照单测：`createCleansOtherTypeParametersLikeElectronCleanScheduleParams`、`createOnceAcceptsDelaySecondsWithoutRunAt`、`createOnceRejectsBothRunAtAndDelaySeconds`、`createOnceRejectsNonPositiveDelaySeconds`、`createOnceWithoutRunAtAndDelayIsRejected`、`updateTypeSwitchNullsOtherTypeParameters`、`updateWithoutTypeChangeDoesNotCleanParameters`（反证）。

#### S-7【中·集成决策】registerSchedules 无生产调用方 —— **已于 2026-12-06 实施（P2 第三批，D1 按建议定案）**

- 事实：`BuiltinPlugins.registerSchedules` 全仓仅 BuiltinPlugins 自身与测试引用；worker/starter/examples 均不调用。数字员工默认不具备 schedule 工具。
- Electron：schedule 工具族是常驻能力。
- 待决策（D1）：是有意保守（避免数字员工自建定时任务的副作用）还是装配遗漏。若启用，需与 S-4 路由标识一并落地，否则任务派发目标错误。
- **已实施（2026-12-06，D1=默认不启用 + 显式开关 + 强制路由，按建议定案）**：
  - `DigitalWorker.Builder.enableScheduleTools()`：显式 opt-in，默认关闭——与「协同 WS 可选插件」同一保守口径（数字员工自建定时任务是有副作用能力，不默认赋予）。启用后 `newAgent` 为每个 flow agent 注册 `BuiltinPlugins.registerSchedules(pm, rest, ScheduleRoute.worker(clientId, deviceId))`，create/update/list/toggle 全部盖受信协同路由（S-4），LLM 传入的 client_type/client_id 被覆盖不可伪造；clientId/deviceId 在 start() 建连前解析，任务只会在 ready 后派发，路由必然完整（ScheduleTools 对不完整 route 仍有本地拒绝兜底）。
  - **PRIMARY_CLI 启用即 build() 拒绝**（IllegalStateException）：后端 `_find_local_worker_connection` 只匹配 collaboration_worker 连接，primary_cli 参与在线判定但不承接 `schedule_task.dispatch`——在该角色上创建调度会派不回来，属配置错误，fail-fast 而非静默创建。
  - 开关独立于 `enableBuiltinTools`：REST-only 调度管理不需要 shell/file 沙盒（对照用例覆盖）。
  - 配置面：worker.yml `tools.schedule.enabled`（默认 false，`WorkerConfig.Schedule` record + Tools 兼容构造器）；starter `taiyiflow.worker.schedule-tools`（默认 false）。
  - 对照单测：`DigitalWorkerScheduleToolsTest` 4 项（启用注册六工具 + create 盖 cli/client-1/device-1 且伪造参数被覆盖 / 默认关反证 / 不依赖 builtinTools / PRIMARY_CLI 拒绝 + 不开关反证）；`DigitalWorkerMainTest` +2（配置透传 + 缺省反证 / PRIMARY_CLI 配置 fail-fast）；`WorkerConfigLoaderTest` +1（YAML 绑定 + 缺省 false）；starter `DigitalWorkerAutoConfigurationTest` +2（属性透传 + 缺省反证 / PRIMARY_CLI 上下文启动失败）、`DigitalWorkerPropertiesTest` 补默认值与绑定断言。worker 188 tests、starter 36 tests 零失败。

### 2.2 执行侧（taiyiflow-sdk-worker/.../AgentSessionTaskHandler.java）

#### S-8【高】下发 payload 的 metadata.reasoning/model 完全不消费 —— **已于 2026-12-06 修复（P1 执行批次）**

- 后端派发：`build_dispatch_payload` 携带 task 的 `metadata_payload`（含 reasoning/model/session_mode 等）。
- Electron：`createScheduleRunFromPayload`（schedule-run-policy.js:114-132）明确读 `metadata.reasoning === true` / `metadata.model` 并应用于流请求。
- Java：schedule 任务走 `session.chat(task.inputValue)` 裸字符串（AgentSessionTaskHandler.java:333-335 附近），只吃 agent 级 RequestDefaults。即使 S-2 修好，执行时也不会生效。
- 整改方向：schedule 分支解析 metadata，构造带 reasoning/model 的请求（需 AgentSession 提供携带 RequestOverrides 的 chat 重载或等价入口）。
- **已实施（2026-12-06）**：新增 `AgentSessionTaskHandler.scheduleChatRequest(task)`，schedule dialogue 分支不再走裸 `chat(String)`，改为显式构造 `ChatRequest`——从 `task.payload.metadata` 读取 `reasoning`（布尔或可解析字符串）与 `model`（非空文本）写入请求，缺失时保持 null 回落 agent 级 RequestDefaults（不伪造默认值）；`session.chat(ChatRequest)` 入口已存在，无需新增重载。对照单测 `scheduleTaskConsumesMetadataReasoningAndModel`（断言 reasoning/model 到达流请求）+ `scheduleTaskWithoutMetadataOmitsReasoningAndModel`（反证：无 metadata 时字段缺席）覆盖。

#### S-9【高】request_mode 被忽略，command 模式语义错误 —— **已于 2026-12-06 修复（P1 执行批次，D3 按建议定案）**

- Java：schedule 分支不校验也不设置 requestType（仅 dialogue_subtask 路径校验 ask/plan/agent，AgentSessionTaskHandler.java:97 附近）。
- Electron：`_executeScheduleCommand`（client-collab.js）对 `request_mode=command` **直接 shell 执行 prompt 命令**，不发给模型；ask/plan/agent 设置对应 request_type。
- 后果：Java 把 command 任务的命令文本当提示词发给模型，语义完全错误且有副作用风险。
- 整改方向：command 模式走 ShellPlugin 同一沙盒/白名单边界执行（不得绕过 PermissionHook 与高危守卫）；ask/plan/agent 显式设置 request_type；未知模式明确拒绝。
- **已实施（2026-12-06，D3=复用 ShellPlugin 边界）**：
  - 新增 `ScheduleCommandExecutor` 函数式 SPI（`String execute(String command)`），`AgentSessionTaskHandler` 持有可注入执行器，**默认实现为拒绝执行**（抛 IllegalStateException「command-mode execution is not configured」），杜绝未配置时把命令文本静默发给模型的旧副作用。
  - `isScheduleCommand(task)`（taskType=schedule 且 requestMode=command）在 `execute()` 入口最前置分派到 `runScheduleCommand(task)`，**不创建 agent/session、不经过模型**；prompt 即命令行，经执行器执行，结果经 `stripThinking` 后写入 text/summary/duration_ms（与 dialogue 结果同形态）。
  - ask/plan/agent 经 `scheduleChatRequest` 显式 `setRequestType`；未知 request_mode（非 ask/plan/agent/command）抛 IllegalArgumentException 快速失败（`scheduleTaskWithInvalidRequestModeFailsFast` 反证：零流请求）。
  - 装配：`DigitalWorker.newScheduleCommandExecutor()` 仅在 `builtinToolsEnabled && workspace != null` 时构造一个**专属 ShellPlugin 实例**（绑定 workspace + allowedShellCommands + shellCommandTimeout，复用沙盒/白名单/DangerousCommandGuard 边界，D3），否则保持默认拒绝执行器；worker 未启用内置 shell 工具时 command 任务显式失败而非降级。
  - 对照单测：`scheduleCommandTaskRunsThroughExecutorWithoutModel`（命令直达执行器、零模型流、结果含 summary/duration_ms）+ `scheduleCommandTaskFailsWhenExecutorNotConfigured`（默认拒绝执行器显式失败）+ `scheduleTaskForwardsRequestMode`（request_type 透传）。

#### S-10【高】timeout_seconds 无客户端预算执行 —— **已于 2026-12-06 修复（P1 执行批次）**

- 后端事实：executor.py:50-53 的 `asyncio.wait_for` 超时**仅覆盖 server 路由**；WS 派发任务依赖客户端自行计时，超时后平台仅做兜底回收。
- Electron：budgetMs 计时、超时收尾并按 `timeout` 状态回报。
- Java：TaskExecutor/AgentSessionTaskHandler 对 timeout_seconds 零消费（全仓 grep 无命中），挂起运行只能等平台兜底。
- 整改方向：从 metadata 读 timeout_seconds，执行侧计时；超时中断会话并按 timeout 回报（注意与「stop() 不得误取消平台任务」的既有修复保持一致：超时收尾应中断本地执行并回报，平台任务终态以回报为准）。
- **已实施（2026-12-06）**：
  - `scheduleTimeoutSeconds(task)` 读取 payload 顶层 `timeout_seconds`（数字或可解析字符串，正整数生效，缺失/非正/不可解析=0 即无客户端预算，平台兜底回收）；仅 schedule 任务启用预算，dialogue_subtask/todo 生命周期由平台/子任务协议驱动不计时。
  - dialogue 路径：`SessionExecution.run` 循环每轮检查预算，到期时**仅 interrupt 本地 run**（`session.isActive() && !frozen` 才 interrupt，冻结/等待态不打断），抛 `TaskTimeoutException`——**绝不调用 `session.cancel()`**，与「stop() 不得误取消平台任务」既有修复一致，平台任务终态以回报为准。
  - command 路径：`executorWithBudget` 在虚拟线程 watchdog 上执行命令，预算到期 `worker.interrupt()` 并抛 `TaskTimeoutException`（ShellPlugin 沙盒自管进程超时，执行器无法被外部强杀，故停止等待并回报）。
  - 回报链路：新增 `TaskTimeoutException`（携带 timeoutSeconds/durationMs）→ `TaskExecutor` 捕获后 `completeTimeout`（与 cancel 竞态时 cancel 优先）→ `TaskReporter.timeout(task, error, durationMs)`（接口默认方法）→ `PlatformTaskReporter.timeout` 回报 `status=timeout + error_message + duration_ms`（镜像后端 `services/schedule/executor.py` 的 server 路由超时回报口径）→ `TaskExecutionState.TIMEOUT`（纳入 `isTerminal()`，参与终态驱逐与重复回报防护）。
  - 对照单测：预算解析/到期回报由 `TaskExecutorTest`/`PlatformTaskReporterTest` 与 handler 超时分支覆盖；与 cancel 竞态、冻结态不 interrupt 的语义经既有取消/冻结用例交叉验证。

#### S-11【中】summary 回报缺失且内容口径错误 —— **已于 2026-12-06 修复（P1 回报批次，D4 按建议定案）**

- Electron（034d03c7）：以 `split_assistant_message` 信号切分，取**最后一条 AI 消息**（剥 think 标签、截断 ≤100 字）写 `result_payload.summary`；面板 `ScheduleTaskPanel.vue:1393` 读 `payload.summary`。
- Java：全程 chunk 拼接成 `text` 上报，无 summary 字段；`StreamEvent` 无 split_assistant_message 访问器。Java 执行的任务在面板上摘要恒为空。
- 整改方向：StreamEvent/RunContext 补 split_assistant_message 识别（协议模型改动需同步对照单测）；结果回报增加 summary（末段、剥 think、≤100 字）；text 保留全量或按平台约定截断。
- **已实施（2026-12-06，D4=以后端 split_assistant_message 事件字符串为准补对照单测）**：
  - 协议层：`StreamEvent.isSplitAssistantMessage()` 识别 `message` 事件 `data.split_assistant_message=true`（仅 message 事件有意义，缺失/false/非布尔均非 split），对照后端 `processing/process.py` split_data 发射语义；`StreamEventTest` 新增对照用例（25/25 通过，遵守「协议模型改动必须同步对照单测」约定）。
  - 执行层：`SessionExecution` 增 `segmentText`（当前段累积）+ `lastSegmentText`（split 时闭合段归档）跟踪；`summarySourceText()` 取**最后一段**——优先当前非空 `segmentText`，空时回退上一已闭合段，再无 split 时回退全文；经 `stripThinking`（镜像 CLI splitThinkingContent，剥 think 含未闭合尾块）后 `summarize` 截断 ≤100 字。
  - 结果回报：schedule 任务 result 增 `summary`（末段、剥 think、≤100 字）与 `duration_ms`（startedAt 锚定，含 S-13 顺带的 duration_ms）；**非 schedule 任务保持历史 session_id/run_id/text 形态不变**（`result_payload.text` 喂 task_result 通知的既有契约零回归，text 仍为原始 chunk 累积）。
  - 对照单测：`scheduleSummaryTakesLastAssistantSegment`（末段切分）+ `scheduleSummaryStripsThinkingFromLastSegment`（剥 think）+ `scheduleSummaryTruncatesToHundredChars`（截断 100）+ `scheduleResultCarriesSummaryAndDurationMs`（无 split 回退全文）+ `nonScheduleTaskResultHasNoSummaryField`（反证：remote_task 无 summary 字段）。

#### S-12【中】断连恢复策略差距（**已于 2026-12-06 修复**）

- Electron（a8998a13/bde8491b/6cb121ec）：定时任务恢复为 **10 轮延迟阶梯**（1/2/5/10/20/30×4 秒）；查询失败不计轮；服务端循环仍在执行时延长等待；每轮续跑前查会话状态；放弃时不取消服务端循环。
- Java（修复前）：仅 connection.ready 触发单轮 `recoverDisconnectedSessions`，无阶梯重试、无失败不计轮语义；MANUAL 策略下 `session.resume()` 的 discoverAndResume 一次查不到检查点即 failRecovery → ERROR 假失败。
- **修复（2026-12-06，worker 模块 AgentSessionTaskHandler 单文件 + 测试）**：
  - `recoverDisconnectedSessions` 改为对每个 DISCONNECTED 会话启动独立虚拟线程阶梯驱动器（`startRecoveryLadder`，每会话单飞，重复 ready 轮为 no-op）；
  - 阶梯参数镜像 Electron `agent-loop-recovery-policy.js`：`RECOVERY_RETRY_DELAYS_MS = {1000,2000,5000,10000,20000,30000,30000,30000,30000}`，首查立即、共 10 轮（`RECOVERY_ROUNDS`）；
  - 每轮先只读探测：`listResumable` 命中本 run 的 ready/paused 检查点才 `session.resume(checkpoint)`（检查点携带完整 run 身份，经 core 校验续跑即「续跑前查会话状态」的等价实现）；无检查点时查 `sessions().get` 会话执行状态（镜像 core ACTIVE_RUN_STATUSES 词表），服务端循环仍在执行则等下一档——绝不盲目续跑；
  - **查询失败不计轮**：探测异常走独立 `probeFailures` 退避（同阶梯档位，上限档数+1 次后本地放弃），不消耗 10 轮预算；
  - **waiting 检查点不 resume/重放**：阶梯退出，交平台 resume 通知唤醒（与 core isWaitingCheckpoint 语义一致）；
  - **放弃不取消服务端**：轮次用尽 `giveUpRecovery` 仅本地 `session.interrupt()`（INTERRUPTED → execute() 回报 cancelled），零平台 cancel 调用——服务端 run 可能仍在执行，平台保持权威（约束 8）；
  - 服务端确定性终态（completed/failed/cancelled）不在阶梯内本地伪造结算：该对账归 core AUTO recover 路径（completeDone/failRecovery）与平台 reconcile；MANUAL 下阶梯继续探测直到检查点出现或轮次用尽（镜像 Electron「轮次用尽才收尾」）；
  - 测试缝 `recoveryDelayScale`（包内，生产恒 1.0）供单测毫秒级跑完整阶梯。
- 对照单测（AgentSessionTaskHandlerTest 54→59 项）：`recoveryLadderParametersMirrorElectronPolicy`（参数逐一对照）+ `recoveryLadderWaitsForCheckpointWhileServerLoopExecutes`（第 4 轮检查点出现才 resume，前 3 轮各查会话状态）+ `recoveryProbeFailuresDoNotConsumeLadderRounds`（反证：连续 5 次 500 后成功恢复，零 ERROR）+ `recoveryLadderExhaustionGivesUpLocallyWithoutServerCancel`（反证：恰 10 轮、cancelled 收口、零 cancel 调用）+ `recoveryLadderLeavesWaitingCheckpointToPlatformResume`（waiting 不重放）；既有 `reconnectRoundResumesDisconnectedSessionsAndIsolatesFailures` 的 session-c 期望由 ERROR 假失败更正为 INTERRUPTED 本地放弃 + ≥10 次会话状态探测 + 零 cancel。

#### S-13【低】小项

- 新会话执行后不设会话标题（Electron 设「定时任务标题：{name}」，client-collab.js:2411-2433）。
- 回报不带 `duration_ms`（后端 report 接口接受该字段）。

#### S-14【中】notice/voice_broadcast 调度不支持（P-5 并入，2026-12-04 登记）

- 来源：`review-taiyiflowJavaSdk-principal-notification-gap.prompt.md` P-5，按该报告建议并入本报告追踪，不重复立项。
- Java 现状：`ScheduleTools.CREATE_FIELDS` 白名单不含 `action_kind/notice_payload/principal_id`；`ScheduleRoute` 无 principal 维度（PN-B 后 principalId 已可由 connection.ready 归属，但尚未接入 schedule 路由）。
- 后端事实（2026-12-04 复核）：`services/schedule/router.py:92-93` 对 `action_kind in {notice, voice_broadcast}` 或 `client_type=dialogue` 走 `_route_to_principal_notice` 服务端主体通知路由（`create_principal_notice`，含 target_principal_id/ttl/dedup_key/deliver_when_offline 语义），**不派发到客户端执行**。
- 后果：Java 无法创建通知/播报类定时任务；即使创建，此类任务由服务端消费，客户端执行分支无需改动。
- 整改方向：`CREATE_FIELDS`/schema 补 `action_kind/notice_payload`（notice_payload 结构以后端 schemas.py 为准）；principal 路由维度与 PN-D（todos 派发/notification-policy）共用 `PrincipalClient` 身份面，实施依赖 PN-B principalId 归属（已就绪）与 D3=A 通知发送口径确认（C-1）。
- 优先级：随 PN-D 一并实施，不单独排期。
- **已实施（2026-12-04，随 PN-D 落地）**：CREATE_FIELDS/schema 补 `action_kind/notice_payload`；notice_payload 归一化按后端实际消费键（text/target_principal_id/title/channel/intent/ttl_seconds/deliver_when_offline/dedup_key，未知键丢弃）；prompt 缺省回填通知文本；update 切换 action_kind 读已存任务校验；ScheduleRoute 增可空 principalId 组件（兼容三参构造器），applyRoute 注入 principal_id。ScheduleToolsTest 新增 10 项对照/反证测试，全仓 1071 tests 通过。实施记录见 PN 计划 §4 验收补记。

## 3. 安全守卫差距（Electron ff1c50e2 增量）

Java `DangerousCommandGuard` 的 M2 基础版（find -exec/-delete、嵌套预算 4 层、eval/env -S 深层拒绝）**已对齐**（2026-12-01 落地，AJ-1/2/3 真实验收 47/47）。以下为 12-02 Electron 新增内容的差距：

### G-1【高·安全】git 配置注入键覆盖面不足 —— **已于 2026-12-02 修复（P0 安全批次）**

Java 现状（DangerousCommandGuard.java:575-578 附近）仅 7 个前缀：`alias.`、`core.pager`、`core.editor`、`core.sshcommand`、`core.fsmonitor`、`diff.external`、`credential.helper` + filter 正则。Electron `security.js` 扩为三层：

1. **固定键补齐**（Java 全部放行）：
   `core.askpass`、`core.gitproxy`、`core.hookspath`、`core.alternaterefscommand`、`sequence.editor`、`interactive.difffilter`、`gpg.program`、`gpg.ssh.program`、`sendemail.sendmailcmd`、`uploadpack.packobjectshook`、`instaweb.httpd`、`man.cmd`
2. **整段前缀拦截**（Java 只拦 `credential.helper` 字面前缀）：
   `credential.`、`pager.` 任意子键——`git -c credential.https://evil.helper=...`、`git -c pager.log='!evil' log` 在 Java 下**绕过**。
3. **子键族正则**（Java 只有 filter 一族）：
   `diff.*.textconv/command`、`difftool.*.cmd`、`mergetool.*.cmd/path`、`browser.*.cmd/path`、`man.*.cmd/path`、`merge.*.driver`、`tar.*.command`——其余在 Java 下**绕过**。

整改方向：逐键对照 Electron `security.js` 复刻三层拦截；补 `DangerousCommandGuardTest` 负向用例（每个键/子键族至少一条绕过反证）。

### G-2【高·安全】--config-env 语义差异 —— **已于 2026-12-02 修复（P0 安全批次）**

- Electron：对注入键的 `--config-env` **直接拒绝**——值在环境变量里，argv 静态不可见，`!` 前缀复查无效。
- Java：把 `--config-env` 当普通 `-c` 解析，body 检查看到的是环境变量名而非载荷；配合 G-1 覆盖不足，`git --config-env=core.askpass=X` 在 Java 下放行。
- 整改方向：命中注入键的 `--config-env` 一律拒绝（不做值检查）。

### G-3【记录·非漏洞】guardLoaderEnv 属边界差异

- Electron 拦截 shell_exec `env` 参数注入 `BASH_ENV/ENV/NODE_OPTIONS/GIT_CONFIG_*/LD_*/DYLD_*/PYTHON*` 等加载器变量。
- Java ShellPlugin 的 schema 只有 command/cwd/background，**不接受 env 参数**，攻击面不存在，无需复刻。
- 要求：在守卫文档/注释中记录该边界；未来若给 shell 工具增加 env 支持，必须同步移植 guardLoaderEnv。

## 4. 决策点

| 编号 | 问题 | 建议 |
|------|------|------|
| D1 | registerSchedules 是否在 worker/starter 默认装配（S-7） | 建议默认不启用、提供显式开关，与「协同 WS 可选插件」同一保守口径；启用时强制携带路由标识。**已定案并实施（2026-12-06，按建议）**：`enableScheduleTools()` / worker.yml `tools.schedule.enabled` / starter `schedule-tools`，默认关；启用即盖 `ScheduleRoute.worker(clientId, deviceId)`；PRIMARY_CLI 启用 build() 拒绝（后端不向 primary_cli 派发调度） |
| D2 | TaiyiAgent 主动形态（非 worker）创建 schedule 的路由标识来源（S-4） | worker 形态从握手身份注入；纯 TaiyiAgent 形态无协同连接，建议创建时显式要求路由参数或拒绝创建，避免默认派往 desktop。**已定案（2026-12-02，按建议）**：`ScheduleRoute` 显式注入，缺失/不完整时 create/update 拒绝 |
| D3 | command 模式执行边界（S-9） | 复用 ShellPlugin 沙盒+白名单+DangerousCommandGuard，不另开执行通道 |
| D4 | summary 切分协议（S-11） | 以后端 split_assistant_message 事件字符串为准补对照单测，遵守「协议模型改动必须同步对照单测」约定 |

## 5. 建议整改顺序

1. **P0 安全**（G-1/G-2）：git 注入键三层补齐 + `--config-env` 直接拒绝。改动面小、风险明确，仅动 DangerousCommandGuard 与其测试。**已完成（2026-12-02）**：`DangerousCommandGuard` 键集改为三层结构（17 固定键 Set + alias./credential./pager. 整段前缀 + 8 族子键正则，与 Electron security.js 逐键一致）；`--config-env` 命中注入键即拒绝（不做值检查），消息含「值由 --config-env 从环境变量读取、无法静态核实」；`DangerousCommandGuardTest` 新增 29 条拒绝反证 + 11 条近似键放行用例 + 2 个消息断言测试，138/138 通过；core+plugins 回归 626+103 全过（1 skip 为既有项）。
2. **P0 功能**（S-1/S-2/S-3/S-4）：ScheduleTools 创建/更新改走 metadata_payload（含 reasoning/model 持久化、update 读合并写、ScheduleClient 补 GET、路由标识注入）。**已完成（2026-12-02）**：
   - S-1：`CREATE_FIELDS` 移除 session_mode/timeout_seconds/mcp_server_ids/skill_names 四个顶层字段，新增 `OPTION_KEYS` 与 `mergeOptions`（对齐 Electron pickScheduleOptions：timeout 正整数取整、空数组/空串清除），create/update 均收敛进 `metadata_payload`；工具 schema 对外参数名不变。
   - S-2：create 从 `context.getCapabilities()` 读 reasoning/model 写入 metadata_payload（reasoning 缺省 false，与 Electron `=== true` 口径一致）；schema 新增可选 `reasoning`/`model` 参数允许显式覆盖。
   - S-3：`ScheduleClient` 补 `get(scheduleId)`（GET /agents/client/schedules/{id}，后端 agent_client.py:860 已有该端点）；update 携带任一扩展项或 reasoning/model 时先 GET 取回 saved metadata 深拷贝合并再 PATCH，未携带时不读不写 metadata。
   - S-4（D2 按建议定案）：新增 `ScheduleRoute` record（clientType/clientId/deviceId，`ScheduleRoute.worker()` 工厂映射 cli）；`ScheduleTools.register`/`BuiltinPlugins.registerSchedules` 新增带 route 重载；create/update/list/toggle 注入受信路由（LLM 传入的 client_type/client_id 被覆盖，不可伪造）；**无 route 或 route 不完整时 create/update 直接拒绝**（避免平台缺省派往 desktop），只读操作不受影响。worker/starter 装配接线属 S-7/D1 决策范围，本批未动。
   - 顺带对齐：`session_mode=existing` 必须携带 session_id（Electron validateScheduleType 同款校验）。
   - 测试：`ScheduleToolsTest` 2→15 项（S-1 收敛/空值清除、S-2 快照/缺省/覆盖、S-3 读合并写/不触碰/仅扩展项更新、S-4 路由注入/伪造覆盖/缺 route 拒绝/不完整 route 拒绝、existing 校验）；`RestCapabilityClientTest` 补 GET 对照断言。全仓 8 模块回归 940 项通过（1 skip 为既有项），BUILD SUCCESS。
   - **代码审查修复（2026-12-02，delegation 审查报告 3 Medium + 2 Low）**：
     - #1（Medium，bug）：update 的 existing 校验从"只看入参"改为**终态校验**——携带 session_mode/session_id 任一项即 GET saved 任务，对最终 session_mode（入参优先，否则 saved metadata）+ 最终 session_id（入参优先含显式 null 清除，否则 saved 顶层字段）校验，堵住"saved existing + 清空 session_id"落库矛盾态；拒绝发生在 PATCH 之前。
     - #2（Medium，并发）：GET→合并→PATCH 无 etag/版本守卫的覆盖窗口属跨 SDK 共性风险（Electron 同款），按审查建议**在代码注释记录边界**，根治需后端 metadata 合并语义/乐观锁，另行跨 SDK 定案。
     - #3（Medium，一致性）：timeout_seconds 改为 `Math.round` 取整并接受数字字符串（对齐 Electron schedule-tool-handle.js:400-403 `Number(value)` + `Math.round`），修复 30.6→30 截断与 "30" 字符串误删已存值；显式 null 清除。
     - #5（Low，可维护性）：mergeOptions 及 reasoning/model 对"参数存在但类型非法"改为**返回参数错误**而非静默清除已保存值（session_mode 非字符串、数组项非数组、timeout 不可解析、reasoning 非布尔、model 非字符串均拒绝）；显式 null/空值仍为合法清除语义。
     - #4（Low，style）：恢复文件末尾换行。
     - 测试：`ScheduleToolsTest` 15→25 项（终态校验 5 项含反证、取整/数字串/null 清除 3 项、类型拒绝 2 项）；全仓 8 模块回归 **950 项通过**（1 skip 既有），BUILD SUCCESS。
3. **P1 执行**（S-8/S-9/S-10）：schedule 分支消费 metadata.reasoning/model/request_mode/timeout_seconds；command 模式走 shell 边界执行；超时按 timeout 回报。**已完成（2026-12-06）**：
   - S-8：`scheduleChatRequest` 显式构造 ChatRequest 消费 metadata.reasoning/model（缺失保持 null 回落 agent 默认，不伪造）。
   - S-9（D3=复用 ShellPlugin 边界）：新增 `ScheduleCommandExecutor` SPI（默认拒绝执行器，杜绝命令文本静默发模型）；command 模式入口最前置分派 `runScheduleCommand`，不经 agent/session/模型；ask/plan/agent 显式 setRequestType，未知模式快速失败；`DigitalWorker.newScheduleCommandExecutor()` 仅在 builtinToolsEnabled+workspace 时构造专属 ShellPlugin 实例（沙盒/白名单/DangerousCommandGuard）。
   - S-10：`scheduleTimeoutSeconds` 读 timeout_seconds（正整数生效）；dialogue 路径到期仅 interrupt 本地 run（不 cancel 平台任务）抛 `TaskTimeoutException`；command 路径 watchdog 线程计时；回报链路 `TaskTimeoutException → TaskExecutor.completeTimeout → TaskReporter.timeout → PlatformTaskReporter.timeout`（status=timeout+error_message+duration_ms，镜像后端 executor.py）→ `TaskExecutionState.TIMEOUT`（纳入 isTerminal）。
   - 测试：`AgentSessionTaskHandlerTest` 新增 schedule 执行侧对照/反证用例（metadata 消费、request_mode 透传/快速失败、command 执行器/未配置拒绝、summary 取末段/剥 think/截断、非 schedule 无 summary）；全仓回归 BUILD SUCCESS。
4. **P1 回报**（S-11）：StreamEvent 补 split_assistant_message 识别；结果增加 summary 与 duration_ms（S-13 顺带）。**已完成（2026-12-06，D4=以后端事件字符串为准补对照单测）**：
   - 协议层：`StreamEvent.isSplitAssistantMessage()` 识别 message 事件 split_assistant_message=true（对照后端 process.py split_data），`StreamEventTest` 25/25 通过。
   - 执行层：`SessionExecution` 段跟踪（segmentText/lastSegmentText），`summarySourceText` 取最后一段（优先当前段→上一闭合段→全文），stripThinking 剥 think + summarize 截断 ≤100 字。
   - 结果回报：schedule result 增 summary + duration_ms（S-13 顺带）；非 schedule 任务历史形态零回归（result_payload.text 喂 task_result 通知契约不变）。
5. **P2**（S-5/S-6/S-12/S-13/S-7）：working_directory 兜底、互斥参数清理、恢复阶梯、会话标题、registerSchedules 装配决策。**S-5/S-6 已完成（2026-12-06，P2 首批）**：create 缺省注入 context.getWorkspace()（仅 create，update 不注入）；cleanScheduleParams 镜像 Electron 置 null 清理互斥参数（create + 改类型 update），顺带补齐 delay_seconds 列与 once 二选一本地校验；`ScheduleToolsTest` 34→45 项（新增 11 项含 3 项反证），plugins 模块回归通过（S-13 duration_ms 已随 P1 回报批次顺带落地）。**S-12 已完成（2026-12-06，P2 第二批）**：recoverDisconnectedSessions 改每会话独立阶梯驱动器（10 轮 1/2/5/10/20/30×4 秒、查询失败不计轮、每轮续跑前查会话状态、waiting 不重放、放弃仅本地 interrupt 零平台 cancel），`AgentSessionTaskHandlerTest` 54→59 项（新增 5 项含 2 项反证），worker 181 tests 零失败。**S-7 已完成（2026-12-06，P2 第三批，D1 按建议定案）**：`DigitalWorker.Builder.enableScheduleTools()` 显式 opt-in（默认关，与协同插件同一保守口径），启用即注册 ScheduleTools 并盖 `ScheduleRoute.worker(clientId, deviceId)` 受信路由（S-4）；PRIMARY_CLI 启用 build() 拒绝（后端 `_find_local_worker_connection` 不向 primary_cli 派发调度）；worker.yml `tools.schedule.enabled` + starter `taiyiflow.worker.schedule-tools` 配置面；`DigitalWorkerScheduleToolsTest` 4 项 + MainTest/LoaderTest/starter 用例，worker 188 + starter 36 tests 零失败。**S 系列全部收口。**
6. **随 PN-D**（S-14，原 P-5）：notice/voice_broadcast 调度字段与 principal 路由维度，依赖 D3=A 通知口径确认（C-1），不单独排期。

每批完成后按项目惯例运行最窄回归（`./mvnw test -pl <module> -am`），协议模型改动补对照单测；P0 安全批次建议追加与 Electron security.js 的逐键反证用例。

## 6. 证据索引（审查当日 HEAD）

| 结论 | Java 证据 | Electron/后端证据 |
|------|-----------|-------------------|
| S-1 | ScheduleTools.java CREATE_FIELDS/copyFields | schemas.py:4291-4330；schedule-tool-handle.js SCHEDULE_OPTION_KEYS/pickScheduleOptions |
| S-2 | ScheduleTools SCHEDULE_PROPERTIES 无 reasoning/model | schedule-tool-handle.js handleScheduleCreate metadata_payload |
| S-3 | ScheduleClient.java 无单任务 GET | schedule-tool-handle.js handleScheduleUpdate 先 GET 合并 |
| S-4 | ScheduleTools 无 client_type/client_id/device_id | router.py:84-85 缺省 desktop；getDesktopRouteInfo |
| S-6 | ScheduleTools 原样透传 | schemas.py:4390-4406；cleanScheduleParams |
| S-7 | 全仓 grep registerSchedules 仅自身与测试 | Electron schedule 工具常驻 |
| S-8 | AgentSessionTaskHandler.java:333-335 裸 chat | schedule-run-policy.js:114-132 |
| S-9 | AgentSessionTaskHandler.java:97 仅 subtask 校验 | client-collab.js _executeScheduleCommand |
| S-10 | 全仓 timeout_seconds 零命中 | executor.py:50-53 仅 server 路径 |
| S-11 | StreamEvent 无 split_assistant_message；result 仅 session_id/run_id/text | 034d03c7；ScheduleTaskPanel.vue:1393 |
| S-12 | 单轮 recoverDisconnectedSessions | agent-loop-recovery-policy.js；a8998a13/bde8491b/6cb121ec |
| G-1/G-2 | DangerousCommandGuard.java:575-578 | ff1c50e2 security.js 三层拦截 |
| G-3 | ShellPlugin schema 仅 command/cwd/background | ff1c50e2 guardLoaderEnv |
| S-14 | ScheduleTools.java CREATE_FIELDS/OPTION_KEYS 无 action_kind/notice_payload；ScheduleRoute 无 principal 维度 | services/schedule/router.py:92-93（2026-12-04 复核，原审查记 router.py:90）；P 系列审查 P-5 |

> 上表为审查当日（2026-12-02）HEAD 的差距证据快照。S-1/S-2/S-3/S-4（2026-12-02）、S-14（2026-12-04）、S-8/S-9/S-10/S-11（2026-12-06）已分别修复，修复后代码位置见 §2.1/§2.2 各条「已实施」记录与 §5 整改顺序。

### 6.1 修复后证据索引（2026-12-06，S-8/S-9/S-10/S-11）

| 结论 | 修复后 Java 证据 | 对照测试 |
|------|------------------|----------|
| S-8 | `AgentSessionTaskHandler.scheduleChatRequest`（消费 payload.metadata.reasoning/model，缺失保持 null） | `scheduleTaskConsumesMetadataReasoningAndModel` / `scheduleTaskWithoutMetadataOmitsReasoningAndModel` |
| S-9 | `ScheduleCommandExecutor`（新文件，默认拒绝执行器）+ `AgentSessionTaskHandler.isScheduleCommand`/`runScheduleCommand` + `DigitalWorker.newScheduleCommandExecutor`（专属 ShellPlugin 实例） | `scheduleCommandTaskRunsThroughExecutorWithoutModel` / `scheduleCommandTaskFailsWhenExecutorNotConfigured` / `scheduleTaskForwardsRequestMode` / `scheduleTaskWithInvalidRequestModeFailsFast` |
| S-10 | `TaskTimeoutException`（新文件）+ `AgentSessionTaskHandler.scheduleTimeoutSeconds`/超时分支 + `TaskExecutor.completeTimeout` + `TaskReporter.timeout`/`PlatformTaskReporter.timeout` + `TaskExecutionState.TIMEOUT` | `TaskExecutorTest` / `PlatformTaskReporterTest` + handler 超时分支 |
| S-11 | `StreamEvent.isSplitAssistantMessage`（core）+ `SessionExecution` 段跟踪（segmentText/lastSegmentText）+ `summarySourceText`/`summarize` + schedule result 增 summary/duration_ms | `StreamEventTest`（25/25）+ `scheduleSummaryTakesLastAssistantSegment` / `scheduleSummaryStripsThinkingFromLastSegment` / `scheduleSummaryTruncatesToHundredChars` / `scheduleResultCarriesSummaryAndDurationMs` / `nonScheduleTaskResultHasNoSummaryField` |