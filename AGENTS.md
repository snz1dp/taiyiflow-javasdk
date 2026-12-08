# AGENTS.md — TaiyiFlow Java Agent SDK

## 项目定位

面向 Java 后台的**数字人（Digital Worker）运行时 SDK**：以 Java 进程实现的智能体作为"数字员工"长期在线——有身份（workerId/角色/能力清单）、可被平台调度接活（协同 WS）、可持续工作（暂停/恢复/重试/重复）、可请示汇报（审批/状态回报）、可自愈（断线恢复/任务补偿）。

同时保留 `TaiyiAgent` 主动调用形态：多会话并行执行、流式消息输出、可观察/可接管的插件化工具执行。TaiyiAgent 业务扩展使用 **Hook 机制**；DigitalWorker 的 workerId 注册/校验与任务接入使用 **Worker SPI**，由 SDK 使用方实现。

与 JSSDK 的区别：JSSDK 解决"浏览器嵌入聊天窗口"；本 SDK 解决"Java 后台数字人本体"及其主动驱动平台智能体的能力。

## 技术栈

- Java 17+ 源码基线；虚拟线程运行需要 Java 21+（开发环境实际为 JDK 25）
- Maven 多模块，使用 Maven Wrapper（**无需本机安装 Maven**）
- JSON：Jackson；WebSocket：JDK `java.net.http.WebSocket`；并行：虚拟线程
- 浏览器：Playwright 1.49.0（仅 browser 模块，optional 依赖，隔离 Chromium/CDP 运行时）
- 测试：JUnit 5 + Mockito（Java 25 下 Mockito 无法 mock 部分类时改用手写 stub，参考 `SchedulePluginTest`）

## 常用命令

```bash
./mvnw clean compile        # 编译全部模块
./mvnw test                 # 运行全部单元测试
./mvnw package              # 打包
./mvnw test -pl taiyiflow-sdk-plugins -am   # 单模块测试（-am 连带依赖模块）
```

## 模块结构

```
taiyiflow-javasdk/
├── taiyiflow-sdk-core/            # 核心：门面、Hook SPI、会话管理、工具分发、传输层
│   └── src/main/java/io/taiyiflow/sdk/
│       ├── TaiyiAgent.java        # 门面（Builder 模式），绑定 baseUrl/apiKey/flowId
│       ├── AgentSession.java      # 会话接口：chat()/interrupt()/await()/onXxx()
│       ├── hooks/                 # 4 个 Hook SPI（TaiyiAgent 业务扩展面）
│       │   ├── StreamHook.java            # onChunk/onEvent/onError/onClose
│       │   ├── ToolExecutionHook.java     # before/after/takeover（takeover 非空即接管）
│       │   ├── PermissionHook.java        # ALLOW/DENY/ASK
│       │   └── SessionHook.java           # onStart/onFinish/onInterrupt
│       ├── core/
│       │   ├── session/           # SessionManager（虚拟线程+注册表）、AgentSessionImpl
│       │   ├── dispatch/          # ToolDispatcher：Permission → before → takeover|插件 → after
│       │   ├── plugin/            # PluginManager：ToolHandler 注册与执行
│       │   └── state/             # SessionState 状态机
│       └── transport/
│           ├── envelope/          # 协议模型与事件常量（与后端字符串一一对照）
│           ├── stream/            # StreamClient（WS）、SseStreamClient（SSE）
│           └── rest/              # RestClient（裸 HTTP 封装）
├── taiyiflow-sdk-plugins/         # 内置插件：Shell（白名单+沙盒）、File（沙盒）、Search、BuiltinPlugins
├── taiyiflow-sdk-browser/         # 可选 Chromium/CDP 运行时：BrowserRuntime、网络策略、工具供应与 Playwright 依赖隔离
├── taiyiflow-sdk-collaboration/   # 可选协同插件（默认不启用）：CollaborationPlugin、SchedulePlugin
├── taiyiflow-sdk-worker/          # 数字人运行时：DigitalWorker/Main、任务执行、认证、WorkerHook、worker.yml
├── taiyiflow-spring-boot-starter/ # TaiyiAgent 与 DigitalWorker 自动装配及生命周期
└── taiyiflow-sdk-examples/        # Minimal / ToolTakeover / MultiSession / Collaboration / ToolSuspendApproval 等 13 个示例
```

## 核心设计约束

1. **扩展面分层**：TaiyiAgent 新增业务定制优先挂 Hook，不在门面堆参数；DigitalWorker 的身份注册/校验和任务接入走 Worker SPI，不硬编码第三方系统。
2. **零 Hook 开箱即用**：默认配置 + 内置插件即可跑通"发消息→收流式回复"。
3. **多会话并行**：一个 `TaiyiAgent` 绑定一个 flow，多会话各一条独立连接，会话间隔离、可各自中断。
4. **协同 WS 是可选插件**：默认不建立被动长连接；仅 `enableCollaboration()` 时启动。
5. **安全默认**：Shell/File 插件沙盒目录 + 命令白名单；PermissionHook 缺省放行只读、拦截写操作。
6. **数字人身份由第三方实现登记与校验**：workerId 与认证主体、角色、能力由 SDK 使用方的第三方身份实现绑定和治理，智能体 Agent 后台不承担 workerId 登记；SDK 规划新增 `WorkerRegistrar` 注册 SPI，并保留必填 `WorkerIdentityValidator`，不内置第三方注册逻辑。认证支持后台 API Key/JWT 与用户 persistentToken + deviceId，后者只用于换发 accessToken。
7. **任务扩展由使用方实现**：`WorkerTaskHandler`、`TaskProgress`、`TaskReporter`、`WorkerHook` 等 Worker SPI 用于任务执行、进度、结果回报和观察扩展；不得绕过 taskId 幂等、并发、取消和平台对账。
8. **仅单实例容器运行**：同一 workerId 只运行一个容器副本，由容器平台心跳检测并快速拉起；SDK 不实现多实例协调或选举代次，重启后以平台任务、检查点和结果对账，状态未知时不得重放副作用操作。
9. **审批默认走平台**：平台事件上报与人工回执为默认通道，本地异步 Hook 为可选通道；本地决策也须回报平台形成审计记录。
10. **记忆与结果均在服务端**：全部记忆走 MemoryClient，任务进度、工具结果、产物、运行检查点和审批回执以平台为权威；本地 workspace 只保存最小执行状态和临时工作文件，不保存权威结果或长期任务历史。
11. **凭证与执行状态隔离**：API Key/JWT/accessToken/persistentToken 不写入普通 workspace；持久令牌仅可放独立加密凭证存储，日志与异常默认脱敏。

## 协议对接（重要：以 taiyiflow-dev 后端代码为准，文档可能过时）

- 对话通道：**SSE `POST /run/{flow}/stream` 或 WS `/run/{flow}/websocket`**，默认由服务端 `/config` 的 `stream_protocol` 决定，调用者可覆盖。
- WS 首帧：`SimplifiedAPIRequest`（input_value/session_id/run_id/message_id/tweaks/files/request_type/...），10s 内发送。
- 消息正文在 **`data.chunk`**；事件类型共 11 种（message/heartbeat/error/close/custom/bytes/tool_call/file_written/client_tool/mcp_tool/built_in）。
- 工具调用走 **`client_tool`/`mcp_tool`/`built_in`** 流内事件；结果回传走 **REST `POST /agents/client/call/result`**（首帧后服务端不再读 WS，禁止 WS 回传）。
- 鉴权：REST 与 WS 握手均用 `Authorization: Bearer` 头（WS 不再携带 `__TOKEN__` query，网关 ssoauth 只认 Bearer 头）；后端身份实际取自 `X-Credential-*`（网关注入）。
- 协同 WS：`{type,event,payload}` 封套；握手传 client-id/device-id（primary_cli 必须 instance_id），收 `connection.ready`；无 register 首帧。
- 服务端实例断连恢复：AUTO 按 attach → resume → 确认原执行不可恢复后自动 start；优先复用 session_id 并换新 run_id，原会话失效才新建会话。状态未知或有不确定副作用时禁止重发；跨实例恢复依赖平台共享状态/故障接管与幂等。
- 浏览器能力对齐 Electron 的 Chromium-only 边界：支持 HEADLESS Chromium 与 REMOTE_CDP，`set_browser_type` 对其他浏览器类型显式返回不支持。

## 开发约定

- 修改协议模型（envelope/EventConstants/CloseCodes）必须同步更新对照单测，与后端字符串逐一比对。
- 新增工具插件：实现 `PluginManager.ToolHandler`，在 `BuiltinPlugins` 提供注册入口，并补沙盒/白名单测试。
- 测试文件放各模块 `src/test/java` 同包路径下；涉及文件系统用 `@TempDir`；涉及进程超时注意先 `waitFor` 再读输出（参考 ShellPlugin 修复）。
- 示例通过环境变量配置：`TAIYIFLOW_BASE_URL` / `TAIYIFLOW_API_KEY` 必填，`TAIYIFLOW_FLOW_ID` 可选（缺省使用服务端默认 Flow）；`ToolSuspendApproval` 网关部署另需 `TAIYIFLOW_EXTERNAL_JWT`（外部回填网关 JWT，经 `Builder.externalCredential`），可选 `TAIYIFLOW_SERVICE_BASE_URL` 覆盖服务通道地址。

## 计划文档

- `.github/prompts/plan-taiyiflowJavaSdk.prompt.md` — 初始规划（Phase A–F 已完成）
- `.github/prompts/plan-taiyiflowJavaSdk-roadmap.prompt.md` — 后续运行时实施唯一权威总计划：协议纠偏、执行控制、数字人形态与运行时增强（Phase G–Z 已完成）
- `.github/prompts/plan-taiyiflowJavaSdk-capability-alignment.prompt.md` — Electron 后台能力对齐独立计划：默认 Flow、Flow Metadata、媒体理解、浏览器与 SKILL 供应（Phase AA–AG SDK 侧完成；差距闭环 Phase AH–AL SDK 侧完成，决策点 10–16 已定案；**AA–AL 真实验收已于 2026-12-01 全部收口**，遗留待环境项 ~~AL-4 真实网关 401 矩阵~~ **已于 2026-12-02 真实验收收口（15/15，本机融合网关）**）
- `.github/prompts/acceptance-taiyiflowJavaSdk-r4-real-platform.prompt.md` — R4 真实平台验收报告（2026-11-29）：41 项通过；修复 h2c 升级、上传契约、新工作区首写、message_id 伪造 4 个缺陷
- `.github/prompts/acceptance-taiyiflowJavaSdk-r4-residual.prompt.md` — R4 残留验收报告（2026-12-02）：V2/V4/V8 三组 25/25 通过，**R4 V1–V9 全部收口**；修复 D-MEDIA-VALIDATION（媒体预检/config 裸异常逃逸工具边界）、D-SKILL-UPLOAD（uploadArchive 字段名 file→package_file）2 个缺陷，全仓 881 项回归通过
- `.github/prompts/plan-taiyiflowJavaSdk-r5-boundary-acceptance.prompt.md` — R5 遗留边界验收计划（AD 远程 CDP / AG 容器形态 / AH–AL）：**批次 1–5 全部完成**（批次 3 AH/AI、批次 4 AJ/AK 于 2026-12-01 全过，批次 5 AL SDK 侧完成、AL-4 真实网关 401 矩阵待用户环境）；决策 D1–D4 已定案
- `.github/prompts/acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md` — R5 批次 3–5 验收报告（**已完成**，2026-12-01）：批次 3 全过（AH 32 + AI-1 5 + AI-2 13×2 + AI-3 16 + AI-4 7）；批次 4 全过（AJ-1/2/3 47 + AJ-4 10 + AK-1 16 + AK-2 7 + AK-3 12）；批次 5 AL-1/2/3/5 20 项 + AL-4 文档审查；累计修复 D-CAP、D-AI2-SNAPSHOT、D-AI4-CANCEL、D-AK3-RECONCILE（findCreated 对账只读 items，后端分页字段是 data）4 个 SDK 缺陷；原 D-AI2-ATTACH 后端缺陷定性撤销；OBS-1/OBS-2 观察项未阻塞
- `.github/prompts/acceptance-taiyiflowJavaSdk-r5-container-real-platform.prompt.md` — R5 批次 2 容器化验收报告（2026-11-29，Podman）：CT-1~8 + D2 Chromium 变体通过；修复 D-WS/D-URL/D-STATE/D2-lib/D2-gson 5 个缺陷
- `.github/prompts/acceptance-taiyiflowJavaSdk-r5-remote-cdp.prompt.md` — R5 批次 1 远程 CDP 验收报告（2026-11-29）：CDP-1~9 全过；safeError origin/cause 链脱敏加固；全仓 286 项 + 真实 IT 3 项全过
- `.github/prompts/acceptance-taiyiflowJavaSdk-default-flow-smoke.prompt.md` — 默认 flow 兜底真实平台冒烟报告（2026-12-03，被验对象 cc68d7e）：DF-0~DF-4 共 12/12 PASS × 2 轮（SERVER_DEFAULT 解析 / 显式兜底 / payload 优先含 bogus 兜底反证 / 无兜底 fail-fast 含平台 failed 终态与零会话副作用），经本机融合网关 + PN-B tyac- 叠加建连，SDK 零改动零缺陷；OBS-DF-1 裸 SSO Bearer 建协同 WS 必败为既定语义非缺陷
- `.github/prompts/review-taiyiflowJavaSdk-capability-gap.prompt.md` — 能力差距审查报告（2026-11-19 审查 + 11-21 复核）：差异清单行动 #1–#21 已落入对齐计划 Phase AH–AL，非实施计划
- `.github/prompts/proposal-taiyiflowJavaSdk-cross-sdk-security-alignment.prompt.md` — 跨 SDK 安全对齐提案（H1 READONLY 白名单化 / M2 高危守卫补 find/git alias 盲区）：源自 Python SDK 14.3 审计决策 Q13；D1/D2/D3 已于 2026-11-29 按推荐 A/A/A 定案；**Java/Python 双侧实施完成**（Java 2026-12-01 落地，AJ-1/2/3 真实验收 47/47），Electron M2 同步待桌面团队排期
- `.github/prompts/proposal-taiyiflowJavaSdk-ai2-snapshot-consumed-reset.prompt.md` — D-AI2-CONSUMED 跨 SDK 对齐提案（2026-12-01 提交，**双侧实施完成**，Java 2026-12-02 定案 D1=A 并落地）：`RunContext.update(StreamEvent)` 快照分支入口重置 snapshotConsumed（新观察取代旧观察），修复 resume 消费后断连再 attach 冻结 ready 快照误判 DONE；源自 Python 17.8 补丁同源核对（缺陷①resume close 死循环 Java 不存在）；对照测试含反证验证，全仓 864 项回归通过
- `.github/prompts/proposal-taiyiflowJavaSdk-worker-pause-and-suspend-fields.prompt.md` — D-WORKER-PAUSE / D-SUSPEND-FIELDS 跨 SDK 对齐提案（2026-12-02 提交，**双侧实施完成**，Java 2026-12-03 定案 D1/D2/D3=A/A/A 并落地）：①`WorkerRuntime` 显式 paused 意图标志 + online() 守卫 + resume() 清位 + 包内 paused() 观察，显式暂停跨重连保持仅 resume 解除（源自 Python 14.1 遗留缺陷 Phase 22 收口，Q24=A/Q25=A）；②`SuspendedToolCall` record 追加 sessionTitle/requesterUserId/requesterName/requesterKind 四个可空组件 + from() 解析，requesterKind 保持 String 前向兼容（源自 Python Phase 21.1，后端 `839f34b7ed`）；WorkerRuntimeTest +3、SuspendedToolCallClientTest +1 及字段断言，全仓 954 tests BUILD SUCCESS；Python 两项已先行实施（1165 passed），Electron 均无需跟随
- `.github/prompts/review-taiyiflowJavaSdk-worker-disconnect-false-failure.prompt.md` — execute() 驱动任务断连假失败审查报告（2026-12-03，**整改已实施**）：MANUAL 策略下流 EOF 断连时 run() 循环把 DISCONNECTED 误判为任务失败并回报平台 failed 终态（取证测试已复现），与 watchAdoptedOutcome 的正确等待语义不一致；AUTO 策略存在恢复窗口竞态；已按 §5 方向修复——run() 循环 DISCONNECTED 走 awaitRecovery 等待（cancel/detach/invalidate 出口保留）、isExecuting 纳入 DISCONNECTED 防 resume 通知孤儿执行、ERROR 确定性失败语义保留；AgentSessionTaskHandlerTest +5（含反证验证），全仓 959 tests BUILD SUCCESS，core 零改动
- `.github/prompts/review-taiyiflowJavaSdk-principal-notification-gap.prompt.md` — 协同主体身份与通知/待办链路差距审查报告（2026-12-03）：P-1 数字人无 tyac- 接入凭证形态、WS 硬编码 text 落人类默认主体（高）/ P-2 DigitalWorker 通知自动 ack 即丢弃（高）/ P-3 能力缺 task.todo.v1 与 todo 执行分支（中）/ P-4 无主动通知与待办派发面（中）/ P-5 并入 S 系列、P-6 技能缓存键文档修正（低）；原 G-C taskFromPayload 字段丢弃经取证撤销；决策点 D1–D3 已于 2026-12-03 定案（D1=A 凭证仅环境变量/加密存储注入、D2=B task_result 通知自动对账、D3=A 通知发送口径先与后端确认），非实施计划
- `.github/prompts/plan-taiyiflowJavaSdk-principal-notification-alignment.prompt.md` — 协同主体身份与通知/待办链路对齐实施计划（2026-12-03 立项，P 系列唯一权威实施计划）：Phase PN-A 通知接收与 task_result 只读对账（D2=B）→ PN-B tyac- 接入凭证与主体身份（D1=A 仅环境变量/加密存储注入）→ PN-C task.todo.v1 能力与执行分支 → PN-D todos 派发与通知策略（D3=A 通知发送待后端确认，tyac- 白名单限制显式管理）→ PN-E 文档修正与 P-5 并入 S 系列；外部确认项 C-1~C-3/C-5、真实验收矩阵 R-1~R-7；**PN-B SDK 侧已实施（2026-12-03，双凭证叠加层：tyac- 走 X-Taiyi-Principal-Credential 独立头 + 网关 Bearer，client-type 按认证形态默认、principalId 惰性归属、凭证踢线 onError("credential")，收口前全仓回归 990 tests 通过；真实冒烟 R-1/R-1b/R-2 已于 2026-12-03 收口 10/10 PASS，R-1b 口径修订为网关 JWT + agentbot tyac- 叠加——本机网关无身份头注入且后端 WS 拒绝非 tyac- Bearer；**R-6 凭证重置踢线已于 2026-12-05 收口 24/24 PASS × 2 轮**，报告 acceptance-taiyiflowJavaSdk-pnb-r6-real-platform.prompt.md，P 系列真实验收全部收口）；PN-A SDK 侧已实施（2026-12-03，WorkerHook.onNotification 投递原文观察 + TaskResultReconciler 只读终态对账（三档/task_id+status 幂等/60s 失败冷却/零写反证）+ ready 后 fetchRecentNotifications 补投装配，DigitalWorkerNotificationTest 9 项，全仓 999 tests 通过；**真实验收 R-5 已于 2026-12-05 收口 19/19 PASS × 2 轮**，报告 acceptance-taiyiflowJavaSdk-pna-r5-real-platform.prompt.md，SDK 零改动零缺陷；关键口径：协同任务终态通知方向恒为执行→人类来源主体，智能体 worker 收 task_result 的真实可达通道是 S-14 调度 notice，档 b 权威输入由单测覆盖、真实可达性待 PN-D2/C-1）**，后端主体类型升级已入库（taiyiflow-dev `22218529eb` 独立头通道 + `b6fcfb2ef4` /config 白名单放行，C-4 待办闭环），PN-C SDK 侧已实施（2026-12-04：能力串追加 task.todo.v1/coordination.v1、isAgentSessionTask+todo 走 AgentSessionTaskHandler、todoChatRequest 显式透传 request_mode、boundFlowId 跨 flow 守卫（不一致拒绝回报 failed 不静默换 flow，未绑定保持 payload 权威）、TaskDispatch 补 targetPrincipalId/notifyOnTerminal 观察字段；新增单测 10 项，全仓 1053 tests 通过；**真实验收 R-3 已于 2026-12-05 收口 22/22 PASS**（人类桌面 send_todo→assistant/agentbot 各一轮，报告 acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md；SDK 零改动零缺陷；登记后端缺陷 D-TOOLREC-DICT：save_tool_call_record 的 model_copy 共享 _sa_instance_state 致内置工具记录 INSERT 失败、tool_call_status 不发布，不影响 todo 任务本体，harness 改以协同任务列表 REST 权威提取 taskId；**该缺陷已于 2026-12-05 修复闭环（后端 `d03ccdaa98` + SDK 复验 10/10 PASS，见 acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md））；**PN-C 增补「todo 调用者身份转发」已于 2026-12-08 落地**——taskFromPayload 补顶层 source_principal_type/source_principal_id 解析（仅 agent 形态是真实主体 ID，user 形态裸 userid 绝不转发）、todoChatRequest 条件转发 actor_principal_id（sessionPrincipalIdSupplier + sameOwnerProbe 双接线点默认不注入，探针失败/未知不注入不阻塞执行）、DigitalWorker 两步只读同账号探针（GET 本任务记录一致性核对 → GET 任务列表执行方归属证明，零写调用，SDK 不猜测归属）；新增单测 8 项（worker 6 含 3 反证 + 协议对照 2），全仓 1133 tests BUILD SUCCESS；跨账号 agentbot 形态恒不转发（归属证明口径待后端确认，登记 C-5），真实验收待执行），**PN-D SDK 侧已实施（2026-12-04，P-4 首期 D3=A：PrincipalClient todos 派发 + notification-policy 读写（字段/校验镜像后端）、DigitalWorker.dispatchTodo/dispatchedTodoStatus + TodoDispatchRegistry 内存登记、PN-A 对账 b 档激活（通知 payload 即终态权威零平台调用）、tyac- 形态本地拒绝零请求（C-2 白名单边界不绕过）；S-14 随批落地（ScheduleTools action_kind/notice_payload + ScheduleRoute principalId 维度）；新增单测 19 项，全仓 1071 tests 通过；**真实验收 R-4 已于 2026-12-04 收口 12/12 PASS**（账号凭证 REST-only 派发→本账号 agentbot 真实执行，报告 acceptance-taiyiflowJavaSdk-pnd-r4-real-platform.prompt.md；b 档缓存由单测覆盖、真实环境验证通知权威输入；R-4 后续发现并修复 D-RESULT-THINK：终态 result_payload.text 剥离流内 think 推理块（镜像 CLI splitThinkingContent），run()/收养终态两处统一，防 task_result 通知外泄推理，新增单测 3 项全仓回归通过），PN-D2 通知发送仍待 C-1）**；PN-E 已完成（2026-12-04：digital-worker.md「协同主体身份」章节 + deployment.md 键树；P-6 skills.md 缓存键修正、S-14 补登记均闭环；todo 支持说明已随 PN-C 补齐）
- `.github/prompts/plan-taiyiflowJavaSdk-graceful-shutdown-recovery.prompt.md` — Java SDK 服务端优雅停机主动冻结恢复对齐实施计划（GS 系列，2026-12-03 立项，**GS-A–GS-D SDK 侧已实施收口；GS-E R2 worker MANUAL 恢复轮已于 2026-12-04 真实平台收口（r2t 轮 10/10 PASS，报告 acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md），修复 D-GS-RESUME-REG（resumeAgentLoop 重投撞 core 注册表→复用/驱逐）+ resume 通知 ack 终态去重 + 恢复帧补 request_type，全仓 1047 tests 通过**）：对齐后端 `feature/agent-loop-graceful-shutdown`（261a3ae770）与 Electron cca2f0d4/CLI d172439；修复 G-1 主动 freeze 不识别 / G-2+G-3 冻结 close（含 run_finished:true）误判 DONE（T-B2/B3 反证留存）/ G-4 retry_after 退避下限 / G-5 CloseCodes.SERVICE_RESTART=1012；改动面仅 core 4 文件（StreamEvent 谓词/CloseCodes/RunContext.networkFreezeSeen/AgentSessionImpl 冻结分支+license 例外），worker/collaboration 零主代码改动；新增 AgentSessionNetworkFreezeTest 14 项 + worker 4 项 + 协同 1 项 + 协议/RunContext 对照 13 项
- `.github/prompts/acceptance-taiyiflowJavaSdk-pnd-r4-real-platform.prompt.md` — PN-D R-4 真实验收报告（2026-12-04，本机融合网关）：账号凭证 REST-only 派发 todos → 本账号 agentbot 真实执行，12/12 PASS，SDK 零改动零缺陷；run1 harness 凭证形态错误（裸账号凭证建 WS 必败为 R-1b 既定语义）、run2 发起主体禁用 403 均为环境定性非缺陷；b 档缓存由单测覆盖、真实环境验证通知权威输入；临时主体已清理、桌面默认主体状态已还原
- `.github/prompts/acceptance-taiyiflowJavaSdk-r7-persistent-token.prompt.md` — R-7/R-7b 真实验收报告（2026-12-05，本机融合网关）：persistentToken 零配置回归 7/7 PASS × 2 轮；前置发现并修复 **D-AUTH-BASE**（换牌基址缺陷：网关 /xeai 路由挂根路径而 SDK 拼业务通道，双探针复现；决策 A 新增可选 `auth-base-url`，Builder/worker.yml/starter 三处，缺省零行为变化，提交 b747ee3，单测 +6 全仓 1080 tests 通过）；口径修正：零配置 WS 主体落账号级 default（terminal_client_type_for 查表），会话归属按首帧 client_type=desktop 平台解析——均平台权威、SDK 零注入；R-3 已于 2026-12-05 收口（22/22），R-5 已于 2026-12-05 收口（19/19 × 2 轮）
- `.github/prompts/acceptance-taiyiflowJavaSdk-pna-r5-real-platform.prompt.md` — PN-A R-5 真实验收报告（2026-12-05，本机融合网关）：worker 收 task_result 通知 → Hook 观察 + 只读对账，19/19 PASS × 2 轮，SDK 零改动零缺陷；**关键口径**：后端 task_result 方向恒为执行→来源（人类桌面默认主体），智能体收件箱只含投给自己的通知（connection_inbox_scope）→ 协同任务终态通知真实环境不投给智能体 worker，worker 收 task_result 的真实可达通道是 S-14 调度 notice（intent=task_result + target_principal_id），harness 以此驱动全链路（档 a 执行注册表命中只读对账 / 档 c 未知 taskId 零调用 / 重启补投 + delivery_id 去重 / 坏 Hook 隔离 / 自动 ack / 方向反证）；档 b 权威输入由单测覆盖（DigitalWorkerNotificationTest 9/9 复核），真实可达性待 PN-D2/C-1；~~P 系列真实验收仅剩 R-6~~ **R-6 已于 2026-12-05 收口，P 系列 R-1~R-7 全部收口**
- `.github/prompts/acceptance-taiyiflowJavaSdk-pnb-r6-real-platform.prompt.md` — PN-B R-6 真实验收报告（2026-12-05，本机融合网关）：凭证重置踢线全链路，24/24 PASS × 2 轮（A=assistant 自助重置 / B=agentbot 管理面重置各 12 项），SDK 零改动零缺陷；后端权威语义：_reset_credential 先踢线（reason=接入凭证已重置）再覆盖哈希，旧凭证重连必被 connection.error 拒绝；SDK 断言面：kicked → 插件 stop 不重连 → onError("credential") + OFFLINE + offline latch 释放 → 20s 零重连三重证据 → 旧凭证重启 start fail-fast（readyLatch 超时兜底）→ 新凭证重启恢复；**P 系列真实验收 R-1~R-7（含 R-1b/R-7b）全部收口**；环境注意：验收重置使 R-3/R-5 留存 tyac 文件全部失效，后续 harness 须重新签发
- `.github/prompts/acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md` — PN-C R-3 真实验收报告（2026-12-05，本机融合网关）：人类桌面 web chat 驱动服务端内置 send_todo → assistant/agentbot worker 各一轮，22/22 PASS（A/B × 11 项），SDK 零改动零缺陷；request_mode=ask 显式透传与主体归属闭环验证；发现并登记后端缺陷 **D-TOOLREC-DICT**（save_tool_call_record 的 model_copy 共享 _sa_instance_state，dict→str 序列化后 flush 仍取 dict → 内置工具记录 INSERT 失败、tool_call_status 不发布；派发先于保存故 todo 任务本体不受影响；修复方向已登记待后端团队，不擅自修改活跃分支；**该缺陷已于 2026-12-05 修复闭环（后端 `d03ccdaa98` + SDK 复验 10/10 PASS，见 acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md）**）
- `.github/prompts/proposal-taiyiflowDev-toolcallrecord-dict-insert-fix.prompt.md` — D-TOOLREC-DICT 后端修复提案（2026-12-05 提交后端团队，**已闭环**：后端修复 `d03ccdaa98` + SDK 复验 10/10 PASS，见 acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md）：根因/触发条件/影响面 + 三方案（A 重建实例热修【推荐】/ B 剥离 SA state / C TypeDecorator 根治立项）+ 6 项回归测试（含反证与 UPDATE 分支不回归）+ 决策点 D1–D3；取证基线 taiyiflow-dev feature/agent-loop-graceful-shutdown ae599e0ac4，sqlmodel==0.0.18；UPDATE 分支走 Core update 显式传值不受影响，仅首次 INSERT 命中
- `.github/prompts/acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md` — D-TOOLREC-DICT 修复 SDK 侧真实复验报告（2026-12-05，本机融合网关，被验对象 taiyiflow-dev `d03ccdaa98`）：提案 §8.5 清单 5 项恢复正式断言，10/10 PASS，SDK 零改动零缺陷，**缺陷闭环**；**关键口径定案**：①`tool_call_status` 只进内存通道与 attach 订阅者、不进发起端 SSE（process.py:1384 设计语义），R-3 OBS 项不可达归因更正为通道语义而非缺陷，消费方需另开 attach 观察端【**2026-12-06 已失效**：后端在 taiyiflow-dev 分支 feature/agent-loop-graceful-shutdown 把通道内的 tool_call_status 全量回投发起端队列（events.py `_bridge_to_origin`，后端提交 592f5db65e），发起端（start/resume）流上可直接观察到该事件、不必另开 attach 观察端；SDK 零改动即正确消费（handleStreamEvent 通知 onToolCallStatus、不当作正文），回归用例 AgentSessionToolSuspendTest.bridgedInFlightStatusesDoNotDisturbOriginRun；详见复验报告 §3-1 末更正】；②事件 `result` 为 JSON 字符串（与 REST 记录同口径）；③messageId/taskId 以 messages 列表 + message 级 tool-calls REST 权威提取（200 非 404 即清单 #3 通过）。**OBS -1b 真实环境复验已于 2026-12-06 收口（后端桥接 592f5db65e 部署后）：harness ToolrecVerifyOrigin 新增发起端流直接观察断言 A-1b/B-1b + attach 对照 A-1/B-1，12/12 PASS，发起端流与 attach 双通道一致收到 tool_call_status success，原 10 项断言无回归，R-3 的 OBS -1b 正式恢复为断言并通过，见复验报告 §6**
- `.github/prompts/review-taiyiflowJavaSdk-schedule-security-gap.prompt.md` — 定时任务链路与安全守卫对齐差距审查报告（2026-12-02）：Schedule 创建/执行侧 14 项差距（S-1~S-14，含 metadata_payload 收敛、reasoning/model 持久化与消费、路由标识、command 模式、timeout 预算、summary 回报；S-14 notice/voice_broadcast 调度源自 P 系列 P-5 并入，随 PN-D 实施）+ Electron ff1c50e2 安全增量差距（G-1 git 注入键三层补齐 / G-2 --config-env 拒绝 / G-3 guardLoaderEnv 边界记录）；决策点 D1–D4 已定案（D2/D3/D4 按建议，D1 保守口径）；**P0 安全（G-1/G-2）+ P0 功能（S-1~S-4）已于 2026-12-02 落地，S-14 随 PN-D 于 2026-12-04 落地，P1 执行（S-8/S-9/S-10）+ P1 回报（S-11，含 S-13 duration_ms）已于 2026-12-06 落地**——schedule 执行侧消费 metadata.reasoning/model/request_mode/timeout_seconds、command 模式走 ShellPlugin 沙盒边界（新增 ScheduleCommandExecutor SPI 默认拒绝执行器）、超时按 timeout 回报（新增 TaskTimeoutException + TaskExecutionState.TIMEOUT）、结果增 summary（末段/剥 think/≤100 字）与 duration_ms（StreamEvent.isSplitAssistantMessage 协议层 + 对照单测）；AgentSessionTaskHandlerTest 新增 12 项 schedule 用例、core StreamEventTest 25/25、worker 全量回归 BUILD SUCCESS 零回归；**P2 首批 S-5/S-6 已于 2026-12-06 落地**——ScheduleTools.create 缺省注入 context.getWorkspace()（仅 create，update 不注入）、cleanScheduleParams 镜像 Electron 置 null 清理互斥调度参数（create + 改类型 update）、顺带补齐 delay_seconds 列与 once 二选一本地校验，ScheduleToolsTest 34→45 项（含 3 项反证），core/plugins/collaboration 872 tests 零失败；**P2 第二批 S-12 已于 2026-12-06 落地**——recoverDisconnectedSessions 改每会话独立阶梯驱动器（10 轮 1/2/5/10/20/30×4 秒镜像 Electron agent-loop-recovery-policy、查询失败不计轮、每轮续跑前只读探测检查点与会话状态、waiting 不重放、放弃仅本地 interrupt 零平台 cancel），AgentSessionTaskHandlerTest 54→59 项（含 2 项反证），全仓 1114 tests BUILD SUCCESS 零回归；**P2 第三批 S-7 已于 2026-12-06 落地（D1 按建议定案），S 系列全部收口**——`DigitalWorker.Builder.enableScheduleTools()` 显式 opt-in（默认关，与协同插件同一保守口径），启用即为每个 flow agent 注册 ScheduleTools 并盖 `ScheduleRoute.worker(clientId, deviceId)` 受信路由（S-4，伪造参数被覆盖）；PRIMARY_CLI 启用 build() 拒绝（后端 `_find_local_worker_connection` 不向 primary_cli 派发调度）；开关独立于 enableBuiltinTools；配置面 worker.yml `tools.schedule.enabled` + starter `taiyiflow.worker.schedule-tools`；新增 DigitalWorkerScheduleToolsTest 4 项 + MainTest 2 项 + LoaderTest 1 项 + starter 2 项（含反证），worker 188 + starter 36 tests 零失败，全仓 1123 tests BUILD SUCCESS 零回归；**S-7 双凭证真实验收已于 2026-12-08 收口（D-1 PASS × 2 轮），报告 acceptance-taiyiflowJavaSdk-s7-dualcred-schedule-report.prompt.md**——账号凭证创建 schedule → S-4 受信路由盖章 → 平台按 owner+client_id 派发回本 worker → ShellPlugin 沙盒执行 → 终态回报全链路打通；根因①派发 owner 不匹配（worker 连接 owner 须与 schedule 创建者一致，「调用者身份」语义）+ 根因②tyac- 调 schedule REST 回报被白名单 403（`PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 不含 `/agents/client/schedules`，后端账号凭证 REST-only 既定边界）均经真实平台取证闭环；**修复 schedule 终态回报由 REST 改走协同 WS `task.*` 事件**（`PlatformTaskReporter` 新增 `ScheduleStatusSender` WS 优先 + 未接线回退 REST 向后兼容、`DigitalWorker` 接线 collaboration 发送器按 status 映射 sendScheduleStatus/Result/Error，后端 `_record_schedule_task_feedback` 用 WS 连接 owner 校验归属 + 终态幂等丢弃），新增 PlatformTaskReporterTest 2 项（WS 优先零 REST 反证 + 发送器失败 REPORT_UNKNOWN 补偿），worker 188→190、全仓回归 BUILD SUCCESS 零失败；**WS schedule 回报补 duration_ms 已于 2026-12-08 落地（方案 A）**——后端 `_record_schedule_task_feedback` 消费 `duration_ms`（与 REST report 同口径，非法值静默忽略）、SDK `CollaborationPlugin.sendScheduleEnvelope` 补 `durationMs` 字段、`PlatformTaskReporter.ScheduleStatusSender` 签名扩展 + `reportSchedule` 提取 duration_ms、`DigitalWorker` 接线 timeout 分支透传，后端单测 4→6 项、SDK PlatformTaskReporterTest 适配新签名 + timeout durationMs 透传断言，全仓回归 BUILD SUCCESS 零失败；cancel_request_id 随「schedule 取消能力」整体立项，本次不做
- `.github/prompts/plan-taiyiflowJavaSdk-tool-suspend-approval.prompt.md` — 工具挂起与外部审批对接计划（2026-11-30）：后端 SUSPEND→冻结→回填→恢复机制已逐行核实；差距 G1–G7（含 tool_suspend 冻结误判 DONE 的高危缺陷）；**Phase TS-A–TS-D 已完成、TS-E 示例已交付**（协议模型/挂起声明/补偿防重放 + 挂起管理与外部回填客户端 + WAITING 状态机/冻结识别 + Worker onTaskWaiting/重启对账 attachWaiting，811 项回归通过；G1/G2/G3/G5/G6 闭环）；TS-E 真实验收 7 组 9 项 PASS；TS-3/TS-7 已于 2026-12-01 经网关 JWT 路由方案真实验收通过（修复 stop() 误取消平台任务、收养任务终态回报 2 个缺陷，813 项回归通过）；**TS-9 已于 2026-12-02 经本机融合网关 consumer 夹具真实验收通过（8/8 PASS×2 轮，SDK 零改动），TS-1~9 全部收口**；决策点 D1–D4 已定案
- `.github/prompts/plan-taiyiflowJavaSdk-schedule-cancel.prompt.md` — 定时任务取消能力实施计划（SC 系列，2026-12-08 立项）：为 `ClientScheduleRunRecord` 补齐与协同任务对齐的取消能力（`cancel_request_id`/`cancel_requested_at` 持久化、`schedule_task.cancel` WS 事件下发、`cancelled` 终态回报、离线补投消费）；决策点 D1–D6 已定案（A 锚点 run_record_id / A 独立事件 / A 不做超时强制终态 / A pending 直接终态 / A scheduleCancel 注册表适配 / A WS 封套增 cancel_request_id）；**SC-C + SC-D SDK 侧已实施（2026-12-08）**——`CollaborationPlugin` 新增 `ScheduleCancel` 载荷类 + `onScheduleCancel` 注册入口 + `schedule_task.cancel` 事件分发 + `sendScheduleEnvelope` 增 `cancelRequestId` 可选字段 + `sendScheduleStatus` 重载；`TaskExecutor` 新增 `scheduleCancel`（`schedule:` + `run_record_id` 为 key，命中运行中执行 → 中断 + `completeCancellation`，未命中 → `pendingCancels` 待派发回放）；`DigitalWorker` 接线 `onScheduleCancel` → `taskExecutor.scheduleCancel`；`PlatformTaskReporter` 签名扩展 `cancelRequestId` 透传 WS 封套 + REST 回退带 `status_payload.cancel_request_id`；附带变更：`fetchRecentTasks` 从游标分页改偏移量分页（offset/limit/total，镜像后端 C-1 答复附带定案）；新增单测约 10 项（schedule 取消幂等/运行中中断/先于派发/旧封套反证/偏移量续拉），全仓 `./mvnw test` BUILD SUCCESS；**SC-B2-SDK（离线补投消费）已实施（2026-12-08）**——`CollaborationPlugin` 新增 `schedule_runs.fetch_recent` 发送 + `schedule_runs.recent` 事件分发 + `handleRecentScheduleRuns` 偏移量翻页消费（镜像 `fetchRecentTasks` 链路，按 `cancel_request_id` 幂等去重、跳过无 cancel 字段记录、无 total 启发式续拉、无 run_record_id 跳过）；`connection.ready` 后 worker 角色并列拉取 `schedule_runs.fetch_recent`；新增 `CollaborationProtocolTest` 7 项用例（分页续拉/空页停止/跳过无 cancel_request_id/cancel_request_id 幂等去重/无 handler 告警不抛异常/无 total 启发式续拉/跳过无 run_record_id），collaboration 模块 64 tests 全绿，全仓 `./mvnw test` BUILD SUCCESS；**后端交付核对完成（2026-12-08，taiyiflow-dev `feature/schedule-cancel` 阶段 1–3 四提交 `9afa4a76fa`/`913f4d615e`/`4dd19feebd`/`d9a1ed7cff`）**——`tasks.recent` 偏移量分页与 `schedule_runs.fetch_recent/recent` 事件对均已实施，SDK 协议逐项吻合零改动；后端 G1–G3 缺口（cancelled 状态映射/写入方/事件登记）已随阶段 2/3 修复闭环；SDK 补强 `schedule_task.cancel` 协议级用例 2 项（payload 转发 + 无 run_record_id 丢弃反证），collaboration 模块 66 tests 全绿；**SC-E 真实验收待后端分支部署**（后端计划阶段 4「与 SDK 联调」即对应本项）

## 参考工程

- 后端：`../taiyiflow-dev`（Python，协议权威来源）
- 前端：`../taiyiflow-electron`（Electron 桌面智能体，执行控制与工具运行时参照）
