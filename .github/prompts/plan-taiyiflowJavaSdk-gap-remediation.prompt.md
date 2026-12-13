# TaiyiFlow Java SDK — 缺口整改实施方案（Gap Remediation Plan）

> **文档定位**：本文档是 2026-11-23 对项目完整性调研后，针对"尚未考虑到位"的缺口整理的**可执行整改实施方案**。它不是新的能力规划，而是对既有 Phase AA–AL 遗留项与本次新查实缺口的**收口与补强**。
>
> **与既有计划的关系**：
> - `plan-taiyiflowJavaSdk-roadmap.prompt.md`（Phase G–Z）——运行时实施总计划，已完成。
> - `plan-taiyiflowJavaSdk-capability-alignment.prompt.md`（Phase AA–AL）——Electron 能力对齐，SDK 侧完成、**真实验收已收口（2026-12-01/02，R4+R5）**。
> - `review-taiyiflowJavaSdk-capability-gap.prompt.md`——能力差距审查报告（行动 #1–#21 已落入 AA–AL）。
> - **本文档（R1–R4）**——在上述全部"SDK 侧完成"的前提下，补齐**文档一致性、测试覆盖、健壮性、能力边界**四类仍存在的缺口，并把"真实验收"从待办变成可跟踪的发布门槛。
>
> **优先级总览**：R4（真实验收）为发布硬门槛 ＞ R3（能力边界诚信）＞ R1（文档/覆盖）＞ R2（健壮性，视压测结果）。

---

## 〇、调研结论摘要（缺口全景）

| 层级 | 缺口 | 严重度 | 责任方 |
|------|------|--------|--------|
| 一 | 真实环境验收 9 项全部待执行，无任何一项在真实平台跑通 | **阻塞发布** | 用户 + SDK |
| 二 | `ask_user` 为 SPI 占位、CLI-tunnel 事件族未实现、`TaskReporter.cancelled` 抛异常 | 能力边界 | SDK 使用方 |
| 三 | `FlowMetadataClient` 无测试、worker 核心 SPI 无测试、starter 4 类无测试、examples 0 测试 | 质量 | SDK |
| 四 | AGENTS.md 模块树缺 browser 模块、技术栈缺 Playwright | 文档 | SDK |
| 五 | 虚拟线程 + `synchronized` pinning 风险、Playwright 非 optional、`/config` 失败回落 -1 不限并发 | 健壮性 | SDK |

---

## R1 — 文档一致性与测试覆盖补齐

### R1.1 AGENTS.md 模块结构与技术栈同步

**问题**：AGENTS.md 模块树仅列 6 个模块，缺 `taiyiflow-sdk-browser`；技术栈段未提 Playwright。代码实际为 7 模块（pom.xml `<modules>` 含 browser）。

**动作**：
1. 在 AGENTS.md「模块结构」树中补入 `taiyiflow-sdk-browser/` 节点，说明其职责（Chromium/CDP 浏览器运行时、`BrowserRuntime`、`BrowserNetworkPolicy`、`BrowserToolProvider`、可选依赖隔离）。
2. 在「技术栈」段补入 Playwright 1.49.0（browser 模块，compile 依赖，见 R2.2 讨论是否改 optional）。
3. 在「参考工程」或「协议对接」段补一句：浏览器能力对齐 Electron 的 Chromium-only 边界（`set_browser_type` 显式返回不支持）。

**验收**：AGENTS.md 模块树与 `pom.xml` 的 7 个 `<module>` 一一对应；技术栈与 browser 模块 pom 依赖一致。

### R1.2 补 `FlowMetadataClient` 测试（唯一无覆盖的 rest client）

**问题**：core `transport/rest` 下 24 个 client 中，仅 `FlowMetadataClient` 无任何测试引用（其余经 `EcosystemClientsTest`/`CapabilityClientsTest`/`AhRestClientsTest`/`RestCapabilityClientTest`/`ServiceConfigLicenseTest` 聚合覆盖）。而 metadata 是**首帧工具过滤的安全关键路径**——计划文档第五节第 2 项明确要求"metadata 故障时不得全量开放工具"。

**动作**：
1. 新增 `taiyiflow-sdk-core/src/test/java/io/taiyiflow/sdk/transport/rest/FlowMetadataClientTest.java`。
2. 覆盖：正常返回解析（id/owner_appid/features/knowledges）、缓存键按 flow 隔离、**metadata 请求失败/超时时不得回退为全量开放工具**（断言返回空/受限而非全量）、未知 features 键容忍不报错。
3. 与 `AgentSessionStreamProtocolTest`/`AgentSessionSkillSupplyTest` 的工具过滤断言交叉核对，确保"故障不开放"在 client 层与 session 层一致。

**验收**：`./mvnw test -pl taiyiflow-sdk-core -am` 通过；新增测试含"metadata 故障 → 工具受限"负向断言。

### R1.3 worker 核心逻辑类补测试

**问题**：worker 模块 35 个 main 类仅 13 个有直接测试。其中 `WorkerRestClient`（worker 与平台通信）、`SubtaskMcpResolver`（子任务 MCP 解析）为逻辑类，缺测试风险较高；其余多为 record/接口/值对象（`Ability`/`WorkerRole`/`TaskProgress` 等）风险低。

**动作**（按风险排序，仅补逻辑类，不为值对象补测试）：
1. `WorkerRestClient`：补任务派发/进度回报/结果回报/取消的 REST 契约测试（含 404/403/超时分支）。
2. `SubtaskMcpResolver`：补 MCP 服务器名解析、能力快照继承、detached 场景的解析测试。
3. `WorkerRegistrar`/`WorkerIdentityValidator`：补注册请求构造、身份校验失败分支测试（对照 AGENTS.md 约束 6：workerId 由第三方登记与校验）。

**验收**：worker 模块逻辑类（非值对象）测试覆盖补齐；`./mvnw test -pl taiyiflow-sdk-worker -am` 通过。

### R1.4 spring-boot-starter 补测试

**问题**：6 个 main 类仅 2 个有测试，缺 `TaiyiFlowBrowserAutoConfiguration`、`DigitalWorkerLifecycle`、`TaiyiFlowProperties`、`DigitalWorkerProperties`。

**动作**：
1. `TaiyiFlowBrowserAutoConfiguration`：补条件装配测试——browser 依赖存在/缺失两种情况下 core/worker 仍可装配（呼应计划文档第六节第 7 条"可选依赖缺失时基础功能仍可构建"）。
2. `DigitalWorkerLifecycle`：补启动/停止/优雅关闭钩子测试（含 worker 停止后无进程残留的断言桩）。
3. 两个 Properties：补默认值与 `taiyiflow.*` 绑定测试（与 worker.yml / Builder 三层一致性，呼应 AL 三层配置矩阵）。

**验收**：starter 模块 6 类全有测试；`./mvnw test -pl taiyiflow-spring-boot-starter -am` 通过。

### R1.5 examples 模块加冒烟测试（防 API 漂移腐烂）

**问题**：12 个示例 0 测试，随 API 演进可能静默腐烂。

**动作**：
1. 不要求示例跑真实平台；为每个示例补**编译期 + 构造期冒烟**：验证示例的 Builder 链、必填参数、插件注册在 mock 环境下可构造出可运行对象（不真正发起网络）。
2. 优先覆盖高风险示例：`HeadlessBrowserExample`、`RemoteCdpBrowserExample`、`SkillSupplyExample`、`MediaUnderstandingExample`（依赖可选依赖或新能力）。

**验收**：examples 模块新增 `*ExampleSmokeTest`，`./mvnw test -pl taiyiflow-sdk-examples -am` 通过；示例与当前 API 不漂移。

---

## R2 — 健壮性与生产就绪加固

### R2.1 虚拟线程 + `synchronized` 的 pinning 风险评估与治理

**问题**：全仓在虚拟线程路径上存在 20+ 处 `synchronized`，集中在热点路径：
- `ToolExecutionScheduler`（8 处：行 105/243/266/291/333/339/345/358）
- `StdioMcpClient`（3 处：行 112/197/215）
- `McpToolClient`（行 43/54）、`PlatformSkillProvider`（行 63/84）、`StreamProtocolResolver`（行 31/40）、`ToolExecutionContext`（行 225/242）

原风险假设为虚拟线程路径上的 `synchronized` 可能 pin 载体线程，高并发工具调度/批量子任务时退化为平台线程数限制。该假设必须通过实际 JDK 版本下的基准验证；2026-11-23 在 Temurin JDK 25.0.3 的实测已否定“JDK 25 下 `synchronized` 仍会 pin”的预设（JEP 491），结论不外推到 JDK 21–23。

**动作**：
1. **先压测后改**：对 `ToolExecutionScheduler` 写并发基准（如 512 并发工具调用），用 `jcmd <pid> Thread.dump_to_file` 或 `-Djdk.tracePinnedThreads=full` 观测 pinning 计数。
2. 若 pinning 显著：将热点 `synchronized` 块改为 `ReentrantLock`（JDK 21+ 下 `ReentrantLock` 不 pin 载体线程）。优先改 `ToolExecutionScheduler` 与 `StdioMcpClient`。
3. 若压测显示 pinning 可忽略（临界区极短、无阻塞 I/O）：保留 `synchronized`，在文档记录"临界区无阻塞调用，pinning 风险可接受"的结论。

**验收**：有压测数据支撑的结论（改或留）；若改，回归 `ToolExecutionSchedulerTest`/`StdioMcpTest` 全绿，且并发基准下 pinning 计数下降。

### R2.2 Playwright 依赖可选化（browser 模块）

**问题**：`taiyiflow-sdk-browser/pom.xml` 中 Playwright 为 compile 依赖（未标 `<optional>`），引入 browser 模块会强制把 Playwright 重依赖带入消费者 classpath。计划文档第六节第 7 条要求"浏览器可选依赖缺失时 core/worker 仍可构建运行"。

**动作**：
1. 确认 starter 侧 `TaiyiFlowBrowserAutoConfiguration` 是否用 `@ConditionalOnClass(Playwright 类)` 做条件装配——若是，则 browser 模块的 Playwright 依赖应标 `<optional>true</optional>`，避免传递。
2. 若 starter 未做条件装配，补 `@ConditionalOnClass` + `@ConditionalOnProperty`，并将 Playwright 标 optional。
3. 补一个"无 Playwright 环境"的集成验证：在剥离 Playwright 的 classpath 下，core/worker 仍可启动（呼应 R1.4 的 starter 测试）。

**验收**：browser 模块 Playwright 为 optional；starter 条件装配生效；剥离 Playwright 后 core/worker 构建与启动不受影响。

### R2.3 `/config` 拉取失败回落策略文档化与可配化

**问题**：AL 记录 Java 选择"config 缺失回落 -1 不限并发"，与 Electron"回落默认 3 收紧"相反。平台 `/config` 不可达时会话并发**完全无上限**，生产环境需警惕。

**动作**：
1. 把"config 失败回落值"从硬编码 -1 改为可配（`taiyiflow.request.fallback-session-concurrency` / worker.yml `request.fallback-session-concurrency`），默认仍 -1 保持既有行为，但允许生产收紧为 3。
2. 在 deployment.md / spring-boot.md 显式标注该偏差与生产建议值。
3. 补单测：config 失败 + 显式配置回落值时，会话并发守卫按配置值生效。

**验收**：回落值可配；文档标注偏差；单测覆盖"失败 + 显式配置"分支。

---

## R3 — 能力边界诚信（避免"假装已交付"）

### R3.1 `ask_user` 交付边界显式化

**问题**：`AskUserPlugin.java:33` — `if (handler == null) return;`，未注入 `UserInteractionHandler` 时工具不注册。计划文档第五节明确"没有真实交互通道时不作为已交付能力"。当前 Java 数字人**无法主动请示用户**，只能走平台审批通道。

**动作**：
1. 在 README / getting-started.md / hooks.md 显式标注：`ask_user` 需使用方注入 `UserInteractionHandler` 实现才可用，缺省不注册、不作为开箱能力。
2. 在 `AskUserPlugin` 未注入时的日志中输出一条 WARN（说明 ask_user 不可用及原因），便于使用方定位。
3. 提供一个最小 `UserInteractionHandler` 参考实现（控制台/回调式），放入 examples，降低使用方接入门槛。

**验收**：文档明确 ask_user 的"需注入才可用"边界；未注入时有 WARN 日志；examples 含参考实现。

### R3.2 CLI-tunnel 事件族未实现的边界声明

**问题**：`CollaborationPlugin.java:640` — `agent_loop.persistence_activate / persistence_active / agent_loop.event` 被 `log.debug("Ignoring...")` 丢弃。primary_cli 的 agent loop 持久化/广播能力 Java worker 不支持。

**动作**：
1. 确认 docs/collaboration.md 已记录该边界（调研显示已有注释指向该文档）；若无，补一段"Java worker 不支持 CLI-tunnel 事件族"的显式说明。
2. 将 `log.debug` 提升为带上下文的 `log.info`（仅首次或采样），避免生产环境静默丢弃难以排查。

**验收**：collaboration.md 含 CLI-tunnel 边界声明；丢弃事件有可观测日志。

### R3.3 `TaskReporter.cancelled` 默认行为

**问题**：`TaskReporter.java:14` — 任务取消回报默认实现抛 `UnsupportedOperationException`，依赖使用方覆盖。

**动作**：
1. 确认 `PlatformTaskReporter`（已有测试）提供了可用的取消回报实现，作为默认装配。
2. 在 `TaskReporter` 接口 Javadoc 标注"默认抛异常，生产装配应注入 `PlatformTaskReporter`"。
3. 在 starter 的 `DigitalWorkerAutoConfiguration` 确认默认注入的是 `PlatformTaskReporter` 而非空实现。

**验收**：默认装配下取消回报可用；接口文档标注默认行为。

### 2026-11-23 实施回填（R1–R3）

- **R1：已完成（M1）**。AGENTS 已同步 browser/Playwright/Chromium-only；新增 Flow Metadata client 与 session 双层故障受限测试；补齐 worker REST/MCP/注册、starter 条件装配/生命周期/配置绑定及 examples 构造期冒烟。12 个既有示例与控制台交互参考实现共 13 项 examples 测试通过。`DigitalWorkerLifecycleTest` 的“无残留进程”仅为桩断言，不替代 V5。
- **R2：已完成（M2）**。Temurin JDK 25.0.3、`-Djdk.tracePinnedThreads=full` 下，调度器 512 路并发、20 轮共 10,240 次调用，`maxActive=512`，耗时 117.979ms，吞吐约 86,795 calls/s，无 pinned-thread 警告；`StdioMcpTest` 同轮 512 路响应关联通过。生产锁实现保留 `synchronized`，未保留无实证收益的 `ReentrantLock` 重写。Playwright 已 optional，starter 在 browser 或 Playwright 缺失时仍装配 core/worker；examples 与 starter 测试按需显式引入 Playwright。`/config` 失败并发回落已贯通 core/worker/starter/yaml，默认 -1，生产模板建议 3，并有失败回落守卫测试。
- **R3：已完成（M3）**。`ask_user` 未注入 handler 时 WARN 且不注册，文档明确非开箱能力，examples 提供控制台参考实现；CLI-tunnel 不支持事件按类型首次 INFO、后续 DEBUG 且不记录载荷；`TaskReporter.cancelled` 默认不支持已写入接口文档，DigitalWorker/starter 默认 `PlatformTaskReporter` 装配已有断言。
- **本地验证**：`./mvnw test` 与 `./mvnw package` 均 `BUILD SUCCESS`。测试合计 708 项、0 failure、0 error、1 skipped（默认未启用的 opt-in 调度器基准）；分模块为 collaboration 42、core 424、plugins 101、browser 11、worker 87、starter 30、examples 13。
- **边界**：以上均为 SDK 本地完成证据，不改变 R4 的发布硬门槛，不宣称 V1–V9 真实验收通过。

---

## R4 — 真实环境验收（发布硬门槛）

> 本节把计划文档第五节的 9 项"真实验收"从"待执行"转为**可跟踪的发布门槛清单**。每项标注责任方、前置条件、通过判据。**本地 mock/单测/打包成功不能替代本节任何一项。**

| 编号 | 验收项 | 前置条件 | 通过判据 | 责任方 | 状态（2026-11-23） |
|------|--------|----------|----------|--------|--------------------|
| V1 | 默认 Flow 自动进入 `/config.default_flow_id`，显式 flowId 覆盖；缺失/失败明确报错，worker 派单缺 flowId 明确失败 | 真实 taiyiflow-dev + 已配置 default_flow | 不填 flowId 自动用默认；填了用显式；缺省时报错信息含明确指引 | 用户 | 待执行：无平台地址与凭证 |
| V2 | 两个能力配置不同的 Flow 核对 metadata 与首帧 `available_tools`；attach/resume 不漂移；跨 Flow 缓存不串用；**metadata 故障不得全量开放工具** | 两个 features 不同的 Flow | metadata 字段与首帧工具一致；故障时工具受限（呼应 R1.2） | 用户 | 待执行：无真实双 Flow 环境 |
| V3 | 文档/图片/音频/视频各跑通上传 + 理解，核对实际调用的业务/理解 Flow | 真实理解 Flow + 受支持样本 | 四类各成功一次，输出与平台工具结果一致 | 用户 | 待执行：无真实理解 Flow 及确认样本集 |
| V4 | 大文件边界、不支持扩展名、理解 Flow 失败、异步取消、平台不可达 | 边界样本 + 可断网环境 | 无自动重交、无本地伪造结果；失败提示明确 | 用户 | 待执行：无真实边界/故障环境 |
| V5 | HEADLESS 新建/导航/读取/点击/输入/截图/截图理解；两会话隔离；worker 停止无进程残留 | 固定 Chromium 镜像 | 全流程成功；停止后 `ps` 无残留浏览器进程 | 用户 | 待执行：未发现可用 Chromium |
| V6 | REMOTE_CDP 外部标签不可见/不可操作；SDK 停止后外部 Browser 与他标签存活；断网恢复不重复动作 | 预置外部标签的 Chromium | 外部资源不受影响；恢复不重放副作用 | 用户 | 待执行：无受控外部 CDP 环境 |
| V7 | 内网 allowlist、元数据地址阻断、execute_js 默认关闭、路径逃逸、日志脱敏、READONLY/CONFIRM 权限、会话清理 | 安全负向样本集 | 全部负向用例被拦截；日志无凭证泄露 | 用户 | 待执行：真实平台与负向环境未就绪 |
| V8 | SKILL 来源优先级、@选择全文/其余摘要、跨用户不共享、子任务不能增技能、上传/安装/更新/卸载经审批 + ZIP/敏感文件检查 | bundled/本地/平台技能各一 | 优先级与共享边界正确；恶意 ZIP 被拒 | 用户 | 待执行：真实平台技能与审批环境未就绪 |
| V9 | Docker 非 root、固定浏览器版本、技能卷只读/最小权限、资源上限、关闭回滚 | Docker 镜像 | 非 root 启动成功；卷权限最小；资源限额生效 | 用户 | 待执行：Docker daemon 不可用 |

**前置条件核查记录（2026-11-23）**：`TAIYIFLOW_BASE_URL`、`TAIYIFLOW_API_KEY`、`TAIYIFLOW_FLOW_ID` 均未设置；本机 Playwright 缓存未发现 Chromium 可执行文件；Docker CLI 存在但 daemon 不可用；后端仓库虽存在若干媒体文件，但未形成经确认的 V3/V4 受支持样本集及真实理解 Flow 环境。因此本次仅完成可执行性核查，未发起任何真实平台任务、上传或浏览器副作用操作，V1–V9 全部保持待执行。

**发布门槛**：V1–V9 全部通过（或由使用方书面确认接受残留风险）后方可将 SDK 标记为"可发布"。~~在此之前，所有 Phase 状态维持"SDK 侧完成，真实验收待执行"。~~ **状态更新（2026-12-02）：R4 V1–V9 已于 2026-11-29/12-02 全部收口（41 项 + 25 项残留），发布门槛已满足；AA–AL 全部 Phase 真实验收已收口。**

**跟踪方式**：建议在本节每项后追加 `状态：待执行 / 已通过(日期) / 接受残留风险(日期+理由)`，由执行验收的用户回填。

### R4 状态回填（2026-12-01，按 R4/R5 真实验收报告核对）

上表"状态（2026-11-23）"列为立项时快照，此后真实验收已大幅推进，实际状态以下列为准：

| 编号 | 实际状态 | 证据 |
|------|----------|------|
| V1 | ✅ 已通过（2026-11-29） | R4 报告 CFG-1~3（默认 Flow 回退/媒体 Flow/上传限额） |
| V2 | ✅ 已通过（2026-12-02） | R4 META-1~3 + 残留验收 V2-1~6/4b（双 Flow=默认太乙智启 vs 857f0676 无特性；metadata/目录/首帧三层隔离；缓存稳定与 refresh；坏 flowId 404 显式报错且首帧准备 fail-closed 不全量开放）。注：无特性 Flow 为工具型 Flow，不能承载 agent run（后端 500 已用裸 REST 复现，非 SDK 缺陷），首帧断言以门控本身+默认 Flow 正对照为准。attach/resume 不漂移由 AI-2 13×2 覆盖 |
| V3 | ✅ 已通过（2026-11-29） | R4 MEDIA-1~6（PNG/MP3/MP4/PDF 真实上传+真实理解 Flow） |
| V4 | ✅ 已通过（2026-12-02） | R4 越界/图片走 document 负例 + 残留验收 V4-1~6（101MB 超限/空文件/坏扩展名本地拒绝；损坏 PNG 真实上传后理解 Flow 真实失败显式报错 failed_stage=understanding；异步任务 300ms 取消 4.3s 内返回 task_cancelled；不可达端点 16ms 显式失败无重交）。修复 D-MEDIA-VALIDATION：本地预检与 /config 拉取裸异常逃逸工具边界，改为结构化 failed ToolResult（failed_stage=validation），补 2 项单测 |
| V5 | ✅ 已通过（2026-11-29） | R4 BR-1~9（本地 Chromium 全流程+截图理解+安全负例）；worker 停止无残留由 R5 CT-7 覆盖 |
| V6 | ✅ 已通过（2026-11-29） | R5 批次 1 CDP-1~9（外部标签隔离/存活/断连不重放/凭证脱敏） |
| V7 | ✅ 已通过（2026-12-01） | R4 SEC-1~10 + BR-7/9 + R5 批次 4 AJ-1/2/3 真实高危命令矩阵 47/47（READONLY 白名单化/CONFIRM 审批/高危守卫 find/git alias 盲区/元数据地址阻断/日志脱敏），见 r5-boundary 报告批次 4 |
| V8 | ✅ 已通过（2026-12-02） | R4 SK-1~6 + 残留验收 V8-1~12（CONFIRM 下 create/upload/delete 拒绝零副作用、批准生效；真实上传 user 作用域后 root 可见/test(100001) 不可见；跨用户删除 403；同名重传 id 稳定+新内容可见；安装/卸载/重装 upsert 记录闭环；平台包删除拒绝保留/批准移除）。修复 D-SKILL-UPLOAD：uploadArchive multipart 字段名 file→package_file（后端 422），补 SkillClientTest 契约单测。来源优先级/@全文/子任务限制由 SK-1~6 与 AI-4 覆盖 |
| V9 | ✅ 已通过（2026-11-29，Podman 替代口径 D1） | R5 批次 2 CT-1~10 + D2 Chromium 变体；Docker 专有编排（Recreate 等）不在本机验收范围 |

另：AH–AL 差距闭环真实验收（R5 批次 3–5）已于 2026-12-01 全部收口（`acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md`）；TS 工具挂起链路 TS-1~9 全部通过（TS-9 服务账号真实通道于 2026-12-02 经本机融合网关 consumer 夹具闭环，8/8 PASS×2 轮）。

### R4 残留验收收口（2026-12-02）

V2/V4/V8 残留项以 `R4ResidualVerify.java`（临时验收驱动，公共 SDK API 直连真实平台 7860）执行，三组 25/25 PASS（V2 7 项、V4 6 项、V8 12 项），日志与 summary 见 `/tmp/tyf_r5/b4/r4r-final-run.log`。期间发现并修复 2 个 SDK 缺陷：

- **D-MEDIA-VALIDATION**：`MediaUnderstandingPlugin` 本地预检（超限/空文件/坏扩展名）与 `/config` 拉取的裸异常直接逃逸工具边界（`IllegalArgumentException`/`ConnectException`），不符合"失败提示明确、结构化 ToolResult"判据。修复：预检与 config 拉取纳入 `MediaOperationException` 守卫（failed_stage=validation），document 路径同步收口；补 `preUploadValidationFailuresAreStructuredToolErrors`、`unreachablePlatformReturnsStructuredErrorWithoutResubmit` 2 项单测。
- **D-SKILL-UPLOAD**：`SkillClient.uploadArchive` multipart 文件字段名 `file` 与后端契约 `package_file` 不符（真实上传 422）。修复字段名并补 `SkillClientTest` 契约单测（断言 package_file 存在、file 不存在）。

**V1–V9 全部通过，M4 发布门槛的 R4 部分收口**；跨 SDK 残留 ~~AL-4 真实网关 401 矩阵~~ 已于 2026-12-02 本机融合网关真实验收收口（15/15，不属 R4 清单；TS-9 Dashserv 联调已于 2026-12-02 闭环）。

---

## 实施顺序与里程碑

```mermaid
graph TD
    A["R1.1 AGENTS.md 同步"] --> B["R1.2 FlowMetadataClient 测试"]
    B --> C["R1.3 worker 逻辑类测试"]
    C --> D["R1.4 starter 测试"]
    D --> E["R1.5 examples 冒烟测试"]
    E --> F["R2.1 pinning 压测"]
    F --> G["R2.2 Playwright optional"]
    G --> H["R2.3 config 回落可配"]
    H --> I["R3.1-R3.3 能力边界诚信"]
    I --> J["R4 真实验收 V1-V9 发布门槛"]
```

**里程碑（2026-11-23 回填）**：
- **M1（文档+覆盖）：已完成**。R1 全部落地，全仓测试无回归。
- **M2（健壮性）：已完成**。R2 全部落地，pinning 有 JDK 25 实测结论，Playwright 可选化与缺失隔离验证通过。
- **M3（边界诚信）：已完成**。R3 全部落地，ask_user/CLI-tunnel/cancel 边界在文档、日志与默认装配中显式化。
- **M4（发布门槛）：R4 清单已收口（2026-12-02）**。V1–V9 全部真实验收通过（V2/V4/V8 残留于 2026-12-02 以 25/25 PASS 收口，修复 D-MEDIA-VALIDATION、D-SKILL-UPLOAD 2 个缺陷；全仓 881 项回归通过）。是否标记"可发布"由用户最终确认；AL-4 真实网关 401 矩阵已于 2026-12-02 本机融合网关真实验收收口（15/15，独立项不属 R4 清单；TS-9 Dashserv 联调已于 2026-12-02 闭环）。

---

## 风险与回退

| 风险 | 影响 | 回退 |
|------|------|------|
| R2.1 改 `ReentrantLock` 引入并发语义差异 | 工具调度行为变化 | 仅改热点路径，回归 `ToolExecutionSchedulerTest`；必要时回退为 `synchronized` 并记录"pinning 可接受"结论 |
| R2.2 Playwright 标 optional 破坏已依赖传递的下游 | 下游编译缺类 | 先确认下游是否直接引用 Playwright 类；若有，先改下游再 optional |
| R2.3 回落值改可配 | 配置面扩大 | 默认值维持 -1，行为不变；仅新增可配入口 |
| R4 真实验收依赖外部环境长期不可用 | 发布阻塞 | 逐项允许"书面接受残留风险"，但须记录风险与补偿措施，不得静默跳过 |

---

## 完成定义

每个 R 项只有满足以下条件才可标记完成：
1. 代码/文档改动已落地，且与既有 Phase 无回归（`./mvnw test` 全绿、`./mvnw package` 通过）。
2. 有可验证的证据（测试输出、压测数据、文档 diff）。
3. 真实依赖相关的项（R4）明确区分"SDK 本地完成"与"真实环境完成"，不得以本地测试替代。

> 本文档的规划文字不构成"能力已实现"的说明；~~R4 未通过前，整体维持"真实验收待执行"状态。~~ **R4 已于 2026-11-29 通过 41 项、残留验收 2026-12-02 通过 25/25，V1–V9 全部收口。**
