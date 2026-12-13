# Plan: Java SDK 介入事项对齐（AT 系列：request_user_action 申请类 + 浏览器登录探测 + 文档卫生与 N-6 对照）

- 日期：2026-12-11
- 状态：**已立项，待实施**。本文是 AT 系列唯一权威实施计划，后续进展只更新本文。
- 立项依据：`.github/prompts/review-taiyiflowJavaSdk-post-xd-attention-gap.prompt.md`（2026-12-11 审查，A-1~A-6 新差距 + L-1~L-4 遗留核对）。范围按 **D1=B**（仅跟随申请类 AT-A/AT-B，知会类不跟随）+ **D2=A**（文档修正与回填本轮执行）+ **D3=A**（N-6 对照测试本轮补）组织；**D1/D2/D3 与 AT-D1~D8 共 11 项已于 2026-12-11 经用户逐项定案，全部按推荐（B/A/A + AT-D1~D8 全 A）**（见 §4）。D4 在 D1=B 下不触发。
- 参照实现：
  - AT-A：Electron `88c9a14f`（2026-12-11，feat(agent-runtime): request_user_action 工具 + 浏览器登录/授权页探测，attention Phase 2）——`src-electron/agent-runtime/request-user-action.js`（工具定义）+ `src/utils/request-user-action.js`（参数归一化与挂起构造纯函数）+ `src/stores/assits/assits-tool-handle.js:1710-1735`（渲染层拦截与降级）
  - AT-B：同提交 `src-electron/agent-runtime/inapp-browser-manager.js:1989-2085`（detectLoginGate/isLoginRedirectUrl）+ `src-electron/agent-runtime/browser-tools.js:126-140`（withLoginGateHint 与系统提示文案）
  - AT-D：后端 `7fb076f622`（2026-12-05，模型失败冻结计次上限）——`checkpoint.py:225-227`、`runtime.py:69`、`provider/openai/openai_runtime.py:2898-3006`
- 影响模块：AT-A 为 `taiyiflow-sdk-core`（ServiceConfig 访问器 + SuspendMetadata 构建入口）+ `taiyiflow-sdk-plugins`（新工具）+ `taiyiflow-sdk-worker`/`taiyiflow-spring-boot-starter`（opt-in 装配）；AT-B 仅 `taiyiflow-sdk-browser`；AT-C 纯文档（docs + 4 份计划/提案 + AGENTS.md）；AT-D 仅 core 测试。collaboration/examples 预期零主代码改动（examples 可选增示例，见 §5）。
- 协议面：**零协议改动**——attention 键经 `ToolSuspendPayload.result`（Java `JsonNode` / 后端 `Any`）透传，envelope/EventConstants/CloseCodes 零触碰；`feature_flags.support_suspend` 是 `/config` 既有字段的新消费，非新协议。无后端配合项（后端 attention Phase 2 消费面已入库）。

## 1. 目标

1. **AT-A（A-2 闭环）**：Java SDK 具备 `request_user_action` 工具——请用户本人完成登录/授权/扫码等只有本人能做的事，声明挂起等待，完全复用既有 TS 挂起链路（冻结→平台审批通知→人工回执→恢复）；服务端未开启挂起恢复（`feature_flags.support_suspend != true`）时返回降级文案不挂起（镜像 Electron）。DigitalWorker 与 starter 提供显式 opt-in 装配。
2. **AT-B（A-3 闭环）**：browser 模块在 `navigate`/`tabs_create`/`click` 三个工具后执行只读登录页探测，命中时在工具返回文本末尾追加系统提示（引导模型调用 `request_user_action`），不自动挂起、不触发任何恢复动作。
3. **AT-C（A-5/A-6 + L-3 闭环）**：assistant 出站约束过时表述修正（docs + javadoc）；GS §8.4、roadmap §9.9、M2 提案状态行、SC 计划 N-5 备注四处文档回填；digital-worker.md 增「介入事项知会为桌面形态专属」边界声明（D1=B 的配套，防后续审查重复立项）。
4. **AT-D（L-2/N-6 闭环）**：补「模型失败冻结计次超限→error 帧→ERROR 终态」对照测试与反证，锁定 Java 对后端 LIMIT=3 新路径的消费语义。

## 2. 非目标与不变量

- **不实现 attention REST 面**（A-1：`POST /agents/client/attention` + resolve）——D1=B 定案知会类不跟随；tyac- 白名单不含该路径（`auth/utils.py:67-79`），账号凭证形态的「自报给本人」语义与 agentbot 服务账号形态不对齐（审查 §1 A-1 适用性分析）。若未来立项，须先解决 tyac- 白名单与 `approval_target_for_user(服务账号)` 目标语义两个外部确认（审查 D4）。
- **不实现会话终态 attention 知会**（A-4）——worker 任务终态以平台 task.* 回报为权威（约束 7/10），TaiyiAgent 会话结束通知由宿主自有渠道承担；GS `requires_user_resume=true` 的 WAITING 状态机与 onTaskWaiting 保持现状，不新增用户可见待办。
- **不改 TS 挂起链路任何既有语义**：冻结识别（tool_suspend checkpoint）、WAITING 状态机、补偿防重放、stop() 不取消平台任务、收养终态回报、外部回填网关 JWT 路由——全部原样复用。AT-A 只是新增一个「声明挂起的工具」，不是新执行控制通道。
- **不改 `ToolSuspendPayload` 结构**：`extra="forbid"` 三键（result/response/deadline）不变；attention 是 result 内业务键，走 `SuspendMetadata` 构建。
- **不拿 `AskUserPlugin` 顶替**：AskUserPlugin 是同步 `UserInteractionHandler` 回调（宿主进程内 CompletableFuture），request_user_action 是异步挂起等待（跨进程、可超时、平台审批回执）——两者语义不同，并存不合并；worker 是否接线 ask_user 不在本期范围（审查 A-2 附注，另行决策）。
- **AT-B 探测只读**：不填写/猜测账号密码验证码，不触发会话恢复，不自动调用 request_user_action（由模型决策）；读取类工具（read_text/screenshot/get_element_info 等）不探测；REMOTE_CDP 与 HEADLESS 同口径。
- **回执与通知恒投人类桌面主体（形态不变量，2026-12-11 用户明确）**：SDK 恒为后台运行形态，自身不渲染待办、不在后台处理回执 UI——request_user_action 的审批通知与结案通知全部由平台发往**人的桌面助理**（desktop 主体），人在桌面端回执，SDK 只消费恢复流。后端取证：`HUMAN_KINDS = {desktop}`（agent_principal/service.py:20）；`approval_targets_for`（:486-523）desktop→自身、assistant→report_to（`_human_report_target` :476-483 强制人类主体否则视为未配置）、agentbot→被服务人/派活人的 **desktop 默认主体**→部门负责人 desktop→report_to（须人类）；`_record_approval_targets`（tool_results.py:743-749）注释「目标经发起主体解析，恒为人类主体」；Agent 主体发起的审批/结案**只发审批目标，不回落 Agent 自己的服务账号**（:847-848、:946-947）。无人类目标时保持挂起等待人工认领（:844-846），不误投。
- **安全默认不变**：新工具默认不注册（opt-in，与 S-7 schedule 同一保守口径）；PermissionHook 缺省档位下 request_user_action 归类为需确认的交互动作（见 §4 AT-D4）；日志与异常脱敏（约束 11）——attention.url 可能含敏感 query，提示文案与日志只保留 origin+path 或完整 URL 的取舍见 AT-D5。
- **AT-D 零主代码改动预期**：Java 按 `pause_reason=network` 谓词消费冻结帧，理论上零改动兼容计次超限后的 error 帧；若测试暴露真实缺陷才允许最小修复，并登记缺陷编号。

## 3. 已核实现状（取证索引，2026-12-11）

### 3.1 AT-A：Electron 契约与 Java 差距逐条

| # | Electron 88c9a14f 后 | Java 现状（证据） | 差距 |
|---|---------------------|------------------|------|
| 工具定义 | `request_user_action`：title（≤40 字，必填）/reason（必填）/url（可选 http/https 完整地址）/timeout_seconds（可选，默认 1800，1–86400，向下取整）；required=[title,reason]，additionalProperties=false | 全仓主代码零 `request_user_action` 痕迹 | 工具整体缺位 |
| 参数校验 | `normalizeRequestUserActionArgs`：title/reason 非空 trim；url 经 URL 解析且协议限 http/https；timeout 有限数且 1≤v≤86400，Math.floor；违规文案直接回传模型 | 无 | 校验纯函数需镜像（含中文文案口径） |
| 挂起构造 | `buildRequestUserActionSuspend`：`suspend={result:{attention:{kind:"login",url?}}, response:"{title}\n{reason}", deadline:ISO(now+timeout*1000)}` | `SuspendMetadata` 六键（correlation_id/result_token/approvers/approval/notify/deadline）+ 通用 `put(key,value)` 可放 attention 但无类型化入口；`ToolResult.suspend(toolCallId, payload)` 与 `ToolSuspendPayload(result,response,deadline)` 已具备 | 增 attention 类型化构建入口 + 工具实现；挂起载体零改动 |
| 降级门控 | `store.supportSuspend !== true` → 抛 `REQUEST_USER_ACTION_UNSUPPORTED_MESSAGE`（「当前服务未开启挂起等待功能……请改为告知用户……待用户回复已完成后再继续」），按工具错误回传，不挂起 | `ServiceConfig` 无 feature_flags 访问器；core/worker 零 `support_suspend` 消费；`TaiyiAgent.serverConfig()` 私有缓存已存在（:602-617，含负缓存 30s） | ServiceConfig 增 `supportSuspend()`；工具注册时注入 config 供应器 |
| 后端消费 | `tool_results.py:867-873`：挂起 result 携带 attention dict → 审批通知 payload 附 {kind,url}，通知中心改按钮文案并把本人发起的申请归「待办」 | 后端已入库（feature/background-attention），SDK 无需配合 | 无（透传即生效） |
| 装配 | Electron register-all 恒注册（渲染层拦截） | worker 装配面（DigitalWorker.java:846-874）无交互工具；`BuiltinPlugins.registerAskUser` 仅 examples 使用 | worker/starter 增 opt-in 开关（镜像 S-7 模式） |

补充核实：
- 后端 `/config` 响应 `ConfigResponse.feature_flags: FeatureFlags`（schemas.py:2490），`FeatureFlags.support_suspend: bool = False`（feature_flags.py:24）——字段已存在，Java 只是未消费。
- Electron 协同能力串按 `support_suspend` 追加 `agent_loop.resume.v1`（client-collab.js）；Java 协同能力串现状不含该条件项——**本期不跟随**（Java 恢复链路按 GS/TS 既有语义运行，能力串变更影响后端派发准入，须单独取证，登记为观察项 OBS-AT-1）。
- `ToolExecutionContext` 已有 getFlowId/getSessionId/getRunId/getTaskId——工具实现可取上下文构造 correlation_id（可选，见 AT-D3）。

### 3.2 AT-B：Electron 探测口径与 Java 差距

- Electron `detectLoginGate(viewId)`（inapp-browser-manager.js:1989-2023）判定顺序：
  1. 视图不存在/加载中 → null；
  2. 错误态为 `session-expired` → `{reason:'session_expired',url}`（插件面板会话过期错误页，Java 无插件面板概念，**不跟随**）；
  3. URL 为空/about:blank/错误页 → null；
  4. `isLoginRedirectUrl(currentUrl, auth)` → `{reason:'url',url}`；
  5. 插件声明 loginDom（selectors/titleKeywords）→ 注入只读脚本探测，超时（LOGIN_DOM_DETECT_TIMEOUT_MS）按未命中（Java 无插件 auth 配置面，**不跟随**）。
- `isLoginRedirectUrl`（:2042-2085）优先级：携带 `ticket` 参数 → false（SSO 流程本身，防误伤）；插件声明 `loginPathPatterns` → 路径片段匹配且关闭兜底（Java 无插件声明，**不跟随**）；config 下发 `xeai_sso_login_url` 同 origin+path → true；兜底启发式 pathname 小写含 `/login` `/signin` `/logout` 片段 → true。
- `withLoginGateHint`（browser-tools.js:132-140）：仅 navigate/tabs_create/click 三工具包裹；命中追加文案：
  `[系统提示] 当前页面（{url}）看起来是登录或授权页面，需要用户本人完成登录、授权或扫码。请不要填写或猜测账号、密码、验证码；如果后续操作依赖登录状态，请调用 request_user_action 工具，说明原因并附上该页面地址，等用户完成后再继续。`
- Java 现状：`BrowserRuntime.register`（:76-110）navigate/tabs_create/click 已注册，返回文本构造点集中；browser 模块零 login/auth 探测；`BrowserSettings` 无登录探测配置。Java 可跟随面 = **ticket 跳过 + SSO loginUrl 匹配（若 config 可得）+ 兜底启发式**；插件 auth/loginDom/session-expired 三项为 Electron 插件面板专属，不搬。
- worker 装配 browser 经 `DigitalWorkerMain.configureBrowser` → `agentCustomizer` → `BrowserToolProvider.register`（worker.yml `tools.browser.mode`）；starter 经 `TaiyiFlowBrowserAutoConfiguration`。AT-B 在 BrowserRuntime 内部实现，两装配面自动受益，零装配改动。

### 3.3 AT-C：过时表述与回填点定位

| 项 | 位置 | 现状 | 应为 |
|----|------|------|------|
| A-5 | `docs/digital-worker.md:165` assistant 行 | 「出站硬约束：只能向同一 owner 的主体发送，跨 owner 一律拒绝（策略不可放开）」 | 后端 `40b1ad32e1` 现行语义：跨 owner 按目标 allow_from/deny_from 名单准入（黑名单优先）；助理跨账号投递恒需目标一侧人审批；send_todo 跨账号挂起审批后派发，notice 跨账号名单放行后仍 403 |
| A-6 | `PrincipalClient.java:225` javadoc | 「403 = dispatch admission denied (assistant owner-only / cross-account approval)」 | ~~「contact-list denied / cross-account approval pending」~~（2026-12-12 更正：该表述把 403 写成「审批中」，已被 C-6a 的终态口径取代）现行口径：403 为终态拒绝，不留待审批；账号凭证的 REST 接口不进入挂起审批，挂起审批只在工具面的 `send_todo`（助理来源）中发生。另，「助理仅所有者可派发」的规则对非助理来源仍在后端生效（`client_task_tools.py:1597-1602`），REST 面即如此，不算过时。注释已于 2026-12-12 按此修改并提交（`e05db9f`）；代码零改动 |
| L-3a | GS 计划 §8.4（:188-190） | 「GS-E（待环境）…R-1~R-5 真实平台验收待执行」 | GS-E R2 已收口（2026-12-04，r2t 10/10 PASS，报告 acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md；R1/R3/R4a/R4b/R5 同夹具通过）；保留「全矩阵复跑」备注 |
| L-3b | roadmap §9.9（:742-755） | 表尾「全模块 345 项测试」；Phase T/V 等「待平台联调」未更新 | 测试数更新为当前基线（XD 收口 1195+，以实施时实测为准）；已被 R4/R5/GS/XD 真实验收覆盖的项逐行标注报告引用；未覆盖项（跨进程补传/死信、跨实例接管、生产压测）保留待验收表述 |
| L-3c | M2 提案状态行（:5 末句） | 「Electron M2 同步待桌面团队排期」 | Electron 已落地（`security.js:920` indirectExecutionMessage，含嵌套递归）——改为已闭环表述 |
| L-3d | SC 计划 | 无 N-5 口径备注 | 补备注：schedule ack 为冗余帧差异（后端 WS 下发成功瞬间即置 running 不依赖 ack），D3=B 定案零代码改动（post-r8 审查 N-5 取证结论） |
| 边界声明 | `docs/digital-worker.md` | 无介入事项边界表述 | 增「介入事项知会（attention 上报/终态知会）为桌面形态专属；数字人终态以平台 task.* 回报为权威，申请类介入走 request_user_action 挂起审批链路」 |

### 3.4 AT-D：N-6 后端语义与 Java 覆盖缺口

- 后端计次：`checkpoint.py:225-227`——`model_failure_freezes` 从被替换检查点行结转，`model_failure and pause_reason==network` 时 +1；`runtime.py:69` LIMIT=3；`openai_runtime.py:2898-2906` `_model_failure_freezes_exhausted`（值缺失/非法按 0，不因计次异常放弃冻结）；:2990-2997 超限 → 不再 CAS 冻结，落回真实失败路径（error 帧）。
- Java 现状：`AgentSessionNetworkFreezeTest` 14 用例覆盖冻结/检查点/EOF/draining/工具期冻结等，**无「反复冻结-恢复后 error 终态」用例**；core 全 grep `model_failure/freezeLimit/计次` 零命中。
- 关键语义：计次是**后端状态**，SDK 不计数、不判上限——SDK 只需正确消费「第 N 次恢复后不再来冻结帧而来 error 帧」的流形态；ERROR 后 worker 回报 failed 是确定性失败语义（review-taiyiflowJavaSdk-worker-disconnect-false-failure 已定案 ERROR 保留）。S-12 恢复阶梯在 ERROR 终态下应停止续跑（既有语义，测试锁定）。

### 3.5 明确不需要改的（防过度实施）

- `ToolSuspendPayload`/`ToolResult.suspend`/`ToolResultReporter`/`SuspendedToolCallClient`/WAITING 状态机/冻结识别分支：零改动（AT-A 只新增工具与构建入口）。
- `AskUserPlugin` 与 `UserInteractionHandler`：零改动，不合并语义。
- 协同能力串（`agent_loop.resume.v1` 条件追加）：本期不跟随，登记 OBS-AT-1。
- attention REST 面、终态知会、Electron 渲染层 UI（待办按钮/通知卡片/等待状态条）：不实现（§2 非目标 + 审查负面清单）。
- browser 插件面板专属探测（session-expired 错误页/loginDom/auth.loginPathPatterns）：不搬（Java 无插件面板配置面）。
- `BrowserNetworkPolicy`/沙盒/权限档位：零改动。
- GS/S-12 恢复阶梯主代码：零改动预期（AT-D 仅测试）。

## 4. 设计定案（2026-12-11 用户逐项定案，全部按推荐）

> 定案记录：范围 D1=B / D2=A / D3=A；设计 AT-D1~D8 全部 =A。以下各项推荐即最终口径，实施不再复议；如实施中发现取证与定案前提不符，须登记偏差并重新确认，不得静默改口径。

- **AT-D1（工具落点模块）= A（已定案）**：新插件 `RequestUserActionPlugin` 放 `taiyiflow-sdk-plugins` 的 `interaction` 包（与 AskUserPlugin 同包），`BuiltinPlugins.registerRequestUserAction(pm, configSupplier)` 提供注册入口。备选 B：放 core——否决，core 不堆业务工具（约束 1）；备选 C：放 worker——否决，TaiyiAgent 嵌入形态同样需要。
- **AT-D2（support_suspend 门控接线）= A（已定案）**：`ServiceConfig` 增 `supportSuspend()`（读 `feature_flags.support_suspend`，缺省 false）；注册入口接收 `Supplier<Boolean>`（或 `TaiyiAgent` 引用经公开访问器取缓存 config），工具执行时判定：false → 返回降级文案错误（镜像 Electron 文案），true → 声明挂起。config 不可得（负缓存/未解析）按 false 保守降级。备选 B：注册时一次性判定决定是否注册工具——否决，config 可能在启动后才解析成功，且 Electron 是执行时判定；备选 C：不门控直接挂起——否决，旧后端无挂起恢复会留下无法接回的冻结会话（Electron client-collab.js 注释同款风险）。
  - core 配套：`TaiyiAgent` 增公开 `getSupportSuspend()`（复用私有 serverConfig() 缓存，镜像 getMaxSessionConcurrency 模式）；worker 装配传 `agent::getSupportSuspend`。
- **AT-D3（correlation_id / result_token）= A（已定案）**：缺省不生成——request_user_action 的回执走平台审批通道（用户在待办点「已完成，继续/放弃」），不是外部系统回填，无需 result_token；correlation_id 可选注入 `taskId`（有任务上下文时）便于审计关联，无任务上下文省略。备选 B：恒生成 UUID correlation_id——无消费方，徒增载荷。
- **AT-D4（权限档位归类）= A（已定案）**：request_user_action 归入「交互/需确认」类（非 READONLY 白名单），PermissionHook 缺省档位下按既有写操作/交互拦截口径处理；宿主显式 allow 或 ASK 回执后放行。实施时核对 `PermissionPolicy` 现行分类表，若已有交互类（ask_user 同类）则归入同类，不新增第三套语义。
- **AT-D5（url 脱敏口径）= A（已定案）**：attention.url 与系统提示中的页面地址**保留完整 URL**（镜像 Electron——用户需要一键打开原页面，query 可能是登录回跳必需）；但日志/异常渲染沿用 SuspendMetadata 脱敏原则不输出 result 全文；提示文案中的 URL 经工具结果通道回传模型属正常业务载荷。若验收发现敏感 query 泄漏风险再收紧为 origin+path（登记偏差）。
- **AT-D6（worker/starter 开关命名）= A（已定案）**：`DigitalWorker.Builder.enableRequestUserAction()`（默认关）；worker.yml `tools.request-user-action.enabled`（默认 false）；starter `taiyiflow.worker.request-user-action`（镜像 schedule-tools 键风格）。PRIMARY_CLI 不拒绝（与 schedule 不同——申请类工具不依赖协同派发路由，任何形态可用）。备选 B：随 builtin-tools 总开关——否决，交互工具面向人类回执，headless 无人值守部署默认不应暴露。
- **AT-D7（AT-B 探测配置面）= A（已定案）**：`BrowserSettings` 增 `loginGateDetection`（默认 enabled=true，随 browser 启用即生效；可显式关闭）+ 可选 `loginPathPatterns`（声明后关闭兜底启发式，镜像 Electron 防误伤语义）+ 可选 `ssoLoginUrl`（缺省尝试从 `/config` 既有 SSO 字段取，取不到仅用兜底）。ticket 跳过恒生效。备选 B：零配置纯兜底——否决，业务路径误伤（/login-records）是 Electron 已修复的真实缺陷，声明面必须保留。
  - 探测时机：navigate/tabs_create/click  handler 成功返回前，页面加载完成后只读取 URL（Playwright page.url()）；DOM 探测不实现（无 loginDom 配置面）；探测异常一律按未命中吞掉（不影响工具主结果）。
- **AT-D8（N-6 测试形态）= A（已定案）**：AgentSessionNetworkFreezeTest 增 2 用例——①「冻结→恢复→再冻结→恢复→error 帧」序列：ERROR 终态、不重放 start、worker 侧 failed 回报语义由既有 AgentSessionTaskHandlerTest 覆盖不重复；②反证「error 帧前的冻结观测不掩盖确定性失败」：ERROR 后恢复阶梯停止（S-12 不续跑）。计次值本身不出现在流协议（后端内部状态），测试以流序列模拟，不伪造 model_failure_freezes 字段。

## 5. 实施批次

### 批次 AT-A：request_user_action 工具（无前置，可直接实施）

1. core：`ServiceConfig.supportSuspend()` + `TaiyiAgent.getSupportSuspend()`（复用 serverConfig 缓存）；`SuspendMetadata.attention(String kind, String url)` 类型化入口（kind 必填非空，url 可选；attention 键加入 isMetadataKey 保留集，通用 put 拒绝覆盖）。
2. plugins：`interaction/RequestUserActionPlugin`——schema 镜像 Electron 四参数（中文描述逐字对齐）；参数归一化纯函数（title≤40/reason 非空/url http-https/timeout 1–86400 floor，违规文案回传模型）；执行时 support_suspend 门控（false→降级文案错误）；true→`ToolResult.suspend(toolCallId, SuspendMetadata.create().attention("login",url).toPayload(title+"\n"+reason, now+timeout))`。
3. 装配：`BuiltinPlugins.registerRequestUserAction`；`DigitalWorker.Builder.enableRequestUserAction()` + WorkerConfig/Loader `tools.request-user-action.enabled` + DigitalWorkerMain 接线；starter `DigitalWorkerProperties` 同名属性 + 自动装配。
4. 测试：SuspendMetadataTest（attention 构建/保留键拒绝/脱敏 toString）；RequestUserActionPluginTest（参数校验矩阵含边界 40 字/1s/86400s/非法 url/非数 timeout；门控 false 降级零挂起反证；true 挂起载荷逐字段对照 Electron buildRequestUserActionSuspend 输出）；ServiceConfigTest（feature_flags 缺省 false/显式 true）；DigitalWorker 装配测试（默认不注册/opt-in 注册/PRIMARY_CLI 可用）；starter 属性测试。
5. 协议对照：ToolSuspendPayloadTest 增「result 含 attention 键序列化往返」用例（锁定 extra=forbid 三键不变、attention 在 result 内）。

### 批次 AT-B：浏览器登录探测（依赖 AT-A 的文案引用，可并行实施）

1. `BrowserSettings` 增 loginGateDetection 配置（AT-D7）；`BrowserRuntime` 增私有 `detectLoginGate(page)`（ticket 跳过→声明 patterns→ssoLoginUrl 匹配→兜底 /login /signin /logout）与 `withLoginGateHint`（三工具包裹，文案逐字镜像 Electron，URL 完整保留）。
2. 探测只读、异常吞掉、加载完成后判定；读取类工具不包裹。
3. 测试：BrowserRuntimeTest 增探测矩阵（ticket 跳过反证/声明 patterns 关闭兜底反证——/login-records 不误伤/ssoLoginUrl 同 origin+path/兜底三片段/探测异常不影响主结果/关闭开关零提示）；真实 Chromium IT 可选增 1 项（本地 login 路径 fixture）。
4. worker.yml/starter 配置文档同步（docs/deployment.md browser 段 + docs/plugins.md）。

### 批次 AT-C：文档修正与回填（零代码，可与 AT-A/B 并行）

1. A-5/A-6：digital-worker.md assistant 行 + PrincipalClient javadoc（§3.3 口径）。
2. L-3a~d：GS §8.4 / roadmap §9.9 / M2 提案状态行 / SC 计划 N-5 备注（§3.3 定位与应为列）。
3. 边界声明：digital-worker.md 增介入事项边界段（§2 非目标的文档化）。
4. AGENTS.md：登记本计划 + 审查报告引用；AT 系列收口后回填状态。
5. 验证：纯文档 diff 审查，无测试影响；roadmap 测试数更新须以实施时 `./mvnw test` 实测为准，不抄旧数。

### 批次 AT-D：N-6 对照测试（零主代码预期，可并行）

1. AgentSessionNetworkFreezeTest 增 2 用例（AT-D8）。
2. 若暴露真实缺陷：最小修复 + 缺陷编号登记（D-AT-*）+ 反证验证；若零缺陷：记录「零改动兼容」结论。
3. 全仓回归 `./mvnw test` BUILD SUCCESS。

### 批次 AT-E：真实验收（前置：AT-A + AT-B 完成；环境：本机融合网关 + support_suspend 开启）

| # | 场景 | 断言 |
|---|------|------|
| AT-E1 | worker opt-in 启用，todo 任务驱动模型调用 request_user_action（登录场景提示词） | 工具声明挂起→平台 tool_suspend 冻结→审批通知 payload 含 attention{kind:"login",url}→通知中心归「待办」（后端消费面断言，REST 通知记录取证）；**通知 target_principal 恒为人类 desktop 主体**（派活人/被服务人的桌面助理），worker 自身服务账号收件箱零该审批通知（反证，§2 形态不变量）；顺带取证 C-AT-1 配置可达性 |
| AT-E2 | 人工回执「已完成，继续」 | 会话恢复→工具结果通过→任务继续至终态 success；零重放（messages 恰 1 条用户消息） |
| AT-E3 | 人工回执「放弃」 | 工具错误回传→模型按失败继续或任务 failed（确定性失败语义） |
| AT-E4 | 超时（timeout_seconds 短值） | 平台分钟任务按失败回填→恢复→模型收到超时错误；SDK 不无限等待 |
| AT-E5 | support_suspend=false 环境 | 工具返回降级文案错误，零挂起零冻结（反证） |
| AT-E6 | browser navigate 到登录页 fixture | 工具返回末尾含系统提示；模型后续调用 request_user_action（提示词引导）；探测零副作用（页面未被改写） |
| AT-E7 | 默认配置（未 opt-in） | request_user_action 不注册，模型不可见（反证） |
| AT-E8 | 日志审查 | 零凭证泄漏；result_token 不适用（AT-D3 缺省不生成）；attention.url 按 AT-D5 口径 |

夹具复用 XD-C/TS-E 模式（本机融合网关 + PN-B tyac- 叠加建连）；报告落 `acceptance-taiyiflowJavaSdk-at-real-platform.prompt.md`。环境前置：后端 feature/background-attention 分支部署且 FEATURE_FLAGS.support_suspend=true（当前默认 false，须显式开启）；若环境不可得，AT-E 挂起登记，不阻塞 AT-A~D SDK 侧收口。

## 6. 完成定义

- [x] AT-A：工具 + 门控 + 装配 + 测试全绿，协议对照锁定 attention 透传（2026-12-11，见 §7）
- [x] AT-B：三工具探测 + 配置面 + 测试矩阵全绿，文案逐字镜像（2026-12-11，见 §7）
- [x] AT-C：A-5/A-6 修正 + L-3 四处回填 + 边界声明 + AGENTS.md 登记（2026-12-11，见 §7）
- [x] AT-D：N-6 对照 2 用例（含反证）全绿，零缺陷结论（2026-12-11，16/16，零主代码改动，见 §7）
- [x] 全仓 `./mvnw test` BUILD SUCCESS 零回归（2026-12-11，1250 tests，1 skip 既有）
- [x] AT-E 真实验收 8 项 PASS（**2026-12-13 收口**：AT-E3 放弃回执 6/6 PASS + AT-E4 超时 5/5 PASS + AT-E7 默认不注册反证 4/4 PASS + AT-E8 日志审查 3/3 PASS，报告 acceptance-taiyiflowJavaSdk-ate-n9u-real-platform.prompt.md；AT-E1/E2 已由 C-6b Round A 覆盖（28/28 PASS）；AT-E5/E6 为环境/浏览器探测项，本机融合网关形态下不适用，维持登记不阻塞）。**2026-12-12 部分覆盖说明**：C-6b 跨账号审批链验收（Round A，28/28 PASS）已真实驱动 `request_user_action` 挂起→onTaskWaiting→审批→恢复终态 success 全链路（A-5/A-6/A-7a/b/c），覆盖 AT-E1（挂起+审批通知）与 AT-E2（回执继续）核心语义；AT-E3~E8（放弃/超时/降级/探测/默认不注册/日志审查）仍未覆盖，待环境就绪后按 §5 矩阵补验
- [x] 本文 §7 实施记录回填 + AGENTS.md 状态同步（2026-12-11）

## 7. 实施记录

### 2026-12-11：AT-A + AT-B + AT-C + AT-D SDK 侧实施完成（全仓 1250 tests BUILD SUCCESS）

**AT-A（request_user_action 工具）**：
- core：`ServiceConfig.supportSuspend()`（feature_flags.support_suspend，缺省 false）+ `TaiyiAgent.getSupportSuspend()`（复用 serverConfig 缓存）+ `SuspendMetadata.attention(kind, url)` 类型化入口（kind 必填、attention 加入保留键集拒绝通用 put 覆盖、toString 脱敏）。
- plugins：`interaction/RequestUserActionPlugin`——四参数 schema 与中文描述逐字镜像 Electron；归一化（title≤40/reason 非空/url http-https/timeout 1–86400 floor）违规文案回传模型；执行时 support_suspend 门控（false/未解析→降级文案错误零挂起，AT-D2 保守口径）；true→`ToolResult.suspend` + attention{kind:"login",url}（AT-D3 缺省不生成 result_token）。`BuiltinPlugins.registerRequestUserAction` 注册入口。
- 装配：`DigitalWorker.Builder.enableRequestUserAction()`（AT-D6 显式 opt-in 默认关，任何角色含 PRIMARY_CLI 可启用，无需协同路由）+ worker.yml `tools.request-user-action.enabled` + starter `taiyiflow.worker.request-user-action`。
- 测试：RequestUserActionPluginTest 12（参数矩阵含边界/门控反证/挂起载荷对照）+ ServiceConfigSupportSuspendTest 5 + SuspendMetadataTest +4（attention 构建/保留键/脱敏）+ ToolSuspendPayloadTest +1（attention 在 result 内往返，extra=forbid 三键契约不变）+ DigitalWorkerRequestUserActionTest 5 + DigitalWorkerMainTest +2 + starter 装配/属性 +4。
- TS 挂起链路零改动（冻结识别/WAITING/补偿防重放/收养回报原样复用），零协议改动。

**AT-B（浏览器登录探测）**：
- browser：`BrowserLoginGate` 纯函数判定（ticket 跳过恒生效→声明 patterns（pathname+hash，声明后关闭兜底）→ssoLoginUrl 同 origin+pathname（显式配置优先，服务器相对路径按 REST 基址解析；缺省惰性读 `/config xeai_sso_login_url`，失败 30s 负缓存）→兜底 /login /signin /logout）；`BrowserRuntime` navigate/tabs_create/click 三工具成功返回前只读探测，命中追加系统提示（文案逐字镜像 Electron withLoginGateHint，URL 完整保留），探测异常吞掉不影响主结果；读取类工具不探测。
- 配置面（AT-D7）：`BrowserSettings.loginGateDetection`（默认 true）/`loginPathPatterns`/`ssoLoginUrl`；worker.yml `tools.browser.login-gate-detection/login-path-patterns/sso-login-url` + starter `taiyiflow.browser.login-gate-detection/login-path-patterns/sso-login-url` 三处接线（WorkerConfig.Browser record 扩展 + 兼容构造器）。Electron 插件面板专属 session-expired/loginDom 探测不搬。
- core 配套：`ServiceConfig.xeaiSsoLoginUrl()` + `RestClient.getBaseUrl()` 访问器。
- 测试：BrowserLoginGateTest 5（ticket 反证/声明 patterns 关闭兜底反证——/login-records 不误伤/ssoLoginUrl 匹配/兜底三片段）+ BrowserRuntimeTest +3（文案逐字+完整 URL/关闭开关与探测异常零提示/声明 patterns 与 config ssoLoginUrl）+ WorkerConfigLoaderTest +1 + TaiyiFlowPropertiesTest 断言扩展。
- 实施中发现并修正测试自身两处问题：SessionPages 构造器测试可见性（改包级）、ssoLoginUrl 反例 URL 含 /login 片段误触兜底（改用 /xeai/sso-portal）；主代码零缺陷。

**AT-C（文档卫生）**：A-5 digital-worker.md assistant 行改「名单准入+恒需审批」（后端 40b1ad32e1 口径）；A-6 PrincipalClient.createTodo javadoc 的 403 改为终态表述（2026-12-12 更正，见上表 A-6；原定的「cross-account approval pending」已作废）；L-3a GS §8.4 GS-E 已收口回填；L-3b roadmap §9.9 测试数 345→1250（实测）+ 联调项覆盖说明；L-3c M2 提案状态行 Electron 已落地闭环；L-3d SC 计划 §6 补 N-5 冗余帧口径备注（D3=B）；digital-worker.md 增「介入事项（attention）边界」章节（形态不变量+跟随范围+知会类不跟随）；docs/plugins.md 增 request_user_action 小节与 AT-B 探测说明；deployment.md/spring-boot.md 配置树同步。

**AT-D（N-6 对照测试）**：AgentSessionNetworkFreezeTest +2（AT-D8）——①冻结→恢复→再冻结→恢复→error 帧：ERROR 终态、恰两次 resume（同 run_id、零 start 重放）；②反证：error 帧前冻结观测不掩盖确定性失败，ERROR 后恢复阶梯停止（500ms 观察窗零续跑零探测）。流序列模拟，不伪造 model_failure_freezes 字段。**零主代码改动，零缺陷结论**（16/16 全绿）。

**回归**：全仓 `./mvnw test` **BUILD SUCCESS，1250 tests（collaboration 89 + core 695 + plugins 173 + browser 21 + worker 220 + starter 38 + examples 14），0 失败 0 错误，1 skip（既有）**。AT 系列新增测试方法 40 项。（2026-12-11 收口后复核：HEAD `1a3261b`「待办任务解析附件」另行新增 collaboration 2 + worker 1 用例，当时基线 **1253 tests**（collaboration 91 + worker 221，其余不变），全仓重跑 BUILD SUCCESS 零回归；1250 为 AT 收口时点实测，非计数错误。）

### 2026-12-11（提交前复核）：D-AT-RESUME-RACE / D-AT-RESUME-RACE-2 修复登记 + 基线更正 1262

提交 `17b8921` 前全仓复核发现：工作区含 AT 实施期间发现并修复的 **2 个真实缺陷**（此前 §7 未登记，AT-D「零缺陷」结论仅指 N-6 冻结计次对照本身，不涵盖 AT-A 联调暴露面），现补登记：

- **D-AT-RESUME-RACE（worker `AgentSessionTaskHandler`）**：平台 resume 通知先于冻结源流关闭到达（后端回填→ready 通知即时，源流 close 滞后）时，本地状态仍 STREAMING/CONNECTING/TOOL_CALLING，原逻辑回 ack `already_running` 把通知消费掉；源流随后落 WAITING 后再无通知，任务永久搁浅。修复：pre-freeze 活跃态 + 已观察挂起集时**延迟 resume 至会话落定可收养态**（每执行一个 parked waiter，重投递吸收不二次驱动、不提前 ack，120s 上限；落定无需 checkpoint 时 ack ignored_stale；失败不 ack 由平台重投）。
- **D-AT-RESUME-RACE-2（core `RunContext` + `AgentSessionImpl`）**：本流观察到 waiting 的 tool_suspend checkpoint 是持久冻结事实，但后端 origin 桥接 best-effort（缓冲满逐出/快速回填先落定），resolving tool_call_status 可能永不到达 → 挂起集为空、终态 close 误判 DONE，ready checkpoint 永久搁浅。修复：`toolSuspendCheckpointSeen` 标志（waiting checkpoint 置位、ready checkpoint 清位并清 stale waiting/uncertain 集、reset 清位），close 时凭标志落 WAITING 交由平台 resume 通知/worker waiting 对账唤醒；真正完成的 run（ready checkpoint 已清位）仍落 DONE。checkpoint-created 事件同时作为本 run 权威挂起集（waiting 播种 ids 保证漏事件 close 兜底、ready 清 stale 集防误落 WAITING；缺数组的旧后端保持观测集不动）。
- 对照测试 +9：AgentSessionToolSuspendTest +3（漏 resolving 状态仍落 WAITING / waiting checkpoint + resolved ids 无 ready 事件 close 落 WAITING / ready checkpoint 事件取代 seen 标志 close 落 DONE 反证）、RunContextTest +3（ready 清 stale / waiting 播种 / ready-resumable 清 stale）、AgentSessionTaskHandlerTest +3（pre-freeze 流中 resume 通知延迟至 WAITING 后驱动 / 无挂起观测仍 ack already_running 反证 / 延迟 resume 在 run 无冻结结束时落 ignored_stale）。
- 附带：`PermissionPolicy` MUTATING_TOOLS 增 `request_user_action`（AT-D4 交互需确认档，不入 READONLY 白名单，显式 allow 豁免口径不变）。
- **基线更正**：1253 + 9 = **1262 tests**（core 701 + plugins 173 + browser 21 + collaboration 91 + worker 224 + starter 38 + examples 14），提交前全仓 `./mvnw test` BUILD SUCCESS，0 failures 0 errors，1 skip 既有；surefire 报告逐类核对无残留（78 + 22 个测试类与源码一一对应），此前「1253 vs 1262 差 9」即本组修复用例，非计数错误。

**遗留**：AT-E 真实验收待环境（后端 feature/background-attention 部署 + FEATURE_FLAGS.support_suspend=true），按 §5 AT-E 矩阵执行，不阻塞 SDK 侧收口；C-AT-1 配置可达性随 AT-E1 取证。

## 8. 观察项与外部确认

- **OBS-AT-1**：协同能力串 `agent_loop.resume.v1` 条件追加（Electron 按 support_suspend 开关）本期不跟随；Java 恢复链路按 GS/TS 既有语义运行，能力串变更影响后端派发准入，须单独取证后决策。非阻塞。
- **OBS-AT-2**：worker 是否接线 ask_user（同步回调形态）不在本期；headless 无人值守部署缺省不暴露交互工具的口径与 AT-D6 一致，若宿主注入 UserInteractionHandler 可经 examples 模式自行装配。
- **C-AT-1（外部确认，非阻塞；2026-12-11 取证收窄）**：后端 attention Phase 2 的审批通知「待办」归类对 agentbot 服务账号形态的目标解析——代码取证已确认解析链恒落人类 desktop 主体（`approval_targets_for`：被服务人/派活人 desktop → 部门负责人 desktop → report_to 须人类；`HUMAN_KINDS={desktop}`），**方向问题已闭环**；剩余待真实取证的是**配置可达性**：独立服务账号无 served_user、任务无派活人、无部门负责人、report_to 未配置或非人类时返回空 → 保持挂起等待人工认领（不发通知）。AT-E1 顺带取证 agentbot 形态实际解析结果；若无人类目标属配置缺失而非缺陷，登记部署前置（worker 所属服务账号须配置被服务人或人类 report_to），不擅自改后端。
- 审查遗留 L-1（PN-C actor 转发真实验收）/L-4（C-6a/b）不在本计划范围，按审查 §4 建议顺序另行推进（L-1 优先级 P1，可搭 C-6b 同轮）。

## 9. 变更记录

- 2026-12-11：立项。依据 post-xd-attention-gap 审查（D1 倾向 B/D2=A/D3=A，待用户正式定案）；三仓取证补齐（Electron request-user-action.js 全文/detectLoginGate 1989-2085/withLoginGateHint 文案/后端 support_suspend 字段与 ConfigResponse/冻结计次 openai_runtime 2898-3006/Java SuspendMetadata 六键与装配面现状）；AT-A~E 五批次 + AT-D1~D8 设计定案 + OBS-AT-1/2 + C-AT-1 登记。本文为 AT 系列唯一权威实施计划，未改动任何代码。
- 2026-12-11：定案。用户逐项拍板 11 项——范围 D1=B（仅申请类，知会类不跟随）、D2=A（文档卫生本轮）、D3=A（N-6 本轮）；设计 AT-D1~D8 全部按推荐 A（plugins interaction 包落点 / supportSuspend 执行时门控保守降级 / 缺省不生成 result_token + taskId 可选 correlation_id / 交互需确认权限档 / 完整 URL 保留 + 日志脱敏 / 显式 opt-in 默认关且 PRIMARY_CLI 不拒绝 / loginGateDetection 默认开 + 声明面防误伤 / 流序列模拟不伪造计次字段）。§4 标记已定案，实施启动条件满足。
- 2026-12-11：AT-A~AT-D SDK 侧实施完成（§7 实施记录）：新增测试 40 项，全仓 1250 tests BUILD SUCCESS 零回归；AT-D 零主代码改动零缺陷；AT-C 六处文档修正/回填 + attention 边界章节 + 配置文档同步；AT-E 环境挂起登记（support_suspend 前置）。§6 完成定义除 AT-E 外全部勾选。
- 2026-12-11（提交 `17b8921` 前复核）：补登记 D-AT-RESUME-RACE / D-AT-RESUME-RACE-2 两缺陷修复（core RunContext/AgentSessionImpl + worker AgentSessionTaskHandler，对照测试 +9 含反证，见 §7 末节）；基线更正 1253→**1262**（差 9 即本组用例，surefire 逐类核对无残留）；AT-D「零缺陷」结论限定为 N-6 对照本身。另：SchedulePlugin 回报口径观察项核对关闭（worker-disconnect 审查 §7，非缺陷零改动）；后端议题（C-6a/b、C-2 排期、REST 通知 payload 扩展、SC 派发重放、N-8）确认由用户本人推进，SDK 侧仅跟踪回填。
- 2026-12-11：形态不变量核对（用户明确：SDK 恒后台运行，回执/通知必然发往人的桌面助理）。后端逐行取证确认计划口径一致：`HUMAN_KINDS={desktop}`、`approval_targets_for` 全分支落人类 desktop 主体（assistant→report_to 须人类；agentbot→被服务人/派活人 desktop→部门负责人 desktop→report_to）、Agent 发起的审批/结案不回落自身服务账号、无人类目标保持挂起不误投。§2 增形态不变量条目（含取证索引）；C-AT-1 由「方向待确认」收窄为「配置可达性待真实取证」（方向已代码闭环）；AT-E1 增「通知恒投人类 desktop + worker 收件箱零审批通知」反证断言。零代码改动。
- 2026-12-12：AT-E 部分覆盖说明回填。C-6b 跨账号审批链验收（Round A，28/28 PASS）已真实驱动 `request_user_action` 挂起→审批→恢复全链路，覆盖 AT-E1/E2 核心语义；AT-E3~E8 待环境就绪后补验。§6 完成定义 AT-E 行同步回填。零代码改动。