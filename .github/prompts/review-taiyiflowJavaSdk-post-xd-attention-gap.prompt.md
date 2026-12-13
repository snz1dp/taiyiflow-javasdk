# Review: TaiyiFlow Java SDK — XD 收口后「介入事项（attention）」链路差距审查报告

> **文档定位**：审查报告，非实施计划。XD 系列全部收口（2026-12-11）后的新一轮跨仓漂移审查，聚焦后端/Electron 新落地的「后台会话需用户介入事项」链路（attention Phase 1/2）与 Java SDK 的差距，兼核 post-r8-drift 审查遗留项的闭环状态。实施须另行立项并经用户定案。
>
> **审查基线**（2026-12-11）：
> - Java SDK：`main @ 7b40c8f`（XD 系列收口提交，工作区干净）
> - 后端 `../taiyiflow-dev`：分支 `feature/background-attention`，HEAD `1512a365b5`，较上次审查基线 `5fea884b85` 领先 **11 个提交**
> - Electron `../taiyiflow-electron`：分支 `feature/background-attention`，HEAD `94fdbb75`，较基线 `b7d9c65c` 领先 **15 个提交**
> - 上次审查：`review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md`（2026-12-10，D1–D4 已定案 A/B/B/A，XD 系列已实施收口）

## 0. 结论速览

| 编号 | 差距 | 优先级 | 定性 |
|------|------|--------|------|
| A-1 | attention REST 面（上报/结案）Java 零实现，且 tyac- 白名单不含该路径 | 中（需决策） | 新链路未覆盖；headless worker 适用性存疑，须先定范围 |
| A-2 | `request_user_action` 工具 Java 零实现；worker 连 `ask_user` 都未接线 | 中（需决策） | 申请类介入（登录/授权/扫码）在数字人形态完全缺位 |
| A-3 | 浏览器登录/授权页探测（detectLoginGate）Java browser 模块零实现 | 中（随 A-2） | 后台浏览器任务遇登录页即失败或空转，无暂停等待 |
| A-4 | 会话终态 attention 知会（completed/failed/await_reply）Java 无对应 | 低（需决策） | Electron 前台门控语义在 headless 形态需重新定义 |
| A-5 | `docs/digital-worker.md` assistant「跨 owner 一律拒绝（策略不可放开）」表述过时 | 低（文档） | 后端 `40b1ad32e1` 已改名单准入 + 恒需审批 |
| A-6 | `PrincipalClient.createTodo` javadoc「assistant owner-only」注释过时 | 低（文档） | 同 A-5，代码行为正确（detail 透传），仅注释误导 |
| L-1 | PN-C actor 转发真实验收仍悬空（P 系列唯一遗留验收项） | P1 carry-over | ~~与 C-6b 可同轮覆盖~~ **已于 2026-12-12 独立收口（28/28 × 2 轮）** |
| L-2 | N-6 冻结计次上限对照测试未补 | P2 carry-over | `model_failure_freezes`/LIMIT=3 无 Java 对照用例 |
| L-3 | GS §8.4 / roadmap §9.9 / M2 提案状态行 / SC 计划 N-5 备注四处文档回填未落地 | P2 carry-over | 纯文档卫生 |
| L-4 | C-6a/b 外部确认未答复 | 非阻塞 carry-over | C-6a 已于 2026-12-12 确认为终态口径（不补挂起审批）；C-6b 已于 2026-12-12 核查并答复（需要真实验收，范围见 drift-gap 报告 C-6b 表后说明），验收未执行 |

**Java 侧无需跟随的项（负面清单）见 §3。**

## 1. 新发现差距（A 系列）

### A-1｜attention REST 面零实现 + tyac- 白名单边界

后端 `30d774315f`（2026-12-10）新增客户端介入事项上报/结案接口，`dfe55d32ac` 补列宽边界用例；接口文档 `doc/backend/api/客户端介入事项上报接口.md`。

**契约取证**（`agent_client.py:1156-1240`、`schemas.py:4788-4850`、`notifications.py:739-838`）：

- `POST /api/v1/agents/client/attention`：请求体 `ClientAttentionCreateRequest`——`kind`（六选一：`ask_user`/`confirm`/`resume_required`/`await_reply`/`completed`/`failed`）、`session_id`/`run_id` 至少一个非空（≤64 字）、`title`（≤512）、`text`（≤200）、可选 `flow_id`/`session_title`/`deadline`/`dedup_key`（≤118，缺省 `attention:{kind}:{session_id 或 run_id}`，无前缀服务端补齐）/`client_id`。返回 `{id, token, created}`；`created=false` 表示命中去重返回原条目（并发上报同键时只有本次生成的 token 才算新建）。
- `POST /api/v1/agents/client/attention/{id}/resolve`：请求体 `{token, outcome}`，outcome 七选一（`answered`/`approved`/`rejected`/`timeout`/`cancelled`/`viewed`/`resumed`）；token 不匹配 409、非本人 403、不存在 404；重复调用幂等；结案同时 `sync_client_notification_read`。
- 服务端语义：source 固定 `resolve_principal(kind="assistant", owner_user_id=caller)`，target 固定 `approval_target_for_user(caller)`（本人账号级桌面默认主体），**请求体不可声明来源/目标，不能跨账号**；待办类四种 kind 入「待办」、completed/failed 入「通知」；TTL 7 天（`ATTENTION_TTL_SECONDS`）；**不计每目标每小时上限、不挤占他人额度（D10），但每发送者每分钟限频仍生效**；429=发送者限频、403=权限、400=校验失败。
- **鉴权边界**：文档明确「登录账号凭证」；`auth/utils.py:67-79` 的 `PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 不含 `/agents/client/attention`——**tyac- 主体凭证调用必 403**（与 S-7 根因②同款边界）。

**Java 现状**：主代码零 attention 痕迹（core/plugins/browser/worker 全 grep 无命中）；所有 Java 计划/文档零登记（仅分支名 `feature/background-attention`  incidental 命中）。

**适用性分析（决策关键）**：该接口的设计场景是「用户离开前台后仍能在通知中心看到触点」——Electron 渲染层实现（`src/api/agent-attention.js` + `user-attention` store 前后台/聚焦门控）。Java SDK 两种形态：
- **DigitalWorker（headless 数字人）**：任务终态已有平台权威回报（task.result/error + task_result 通知），审批已有 TS 系列挂起链路；attention 的「本人助理→本人桌面」定向语义与 agentbot 服务账号形态不完全对齐（agentbot 的 owner 是服务账号，`approval_target_for_user(服务账号)` 是否有真实人类目标存疑）。assistant 形态（owner 本人）语义吻合，但 tyac- 白名单挡路，账号凭证形态可用。
- **TaiyiAgent（嵌入方主动调用）**：宿主 Java 后台若驱动多会话，后台会话提问/失败知会可能有价值，但宿主通常有自己的通知渠道。

### A-2｜`request_user_action` 工具零实现 + worker 交互工具缺位

Electron `88c9a14f`（Phase 2，2026-12-11）新增 `request_user_action`：请用户本人完成登录/授权/扫码等只有本人能做的事，会话挂起等待。

**契约取证**：
- 工具 schema（`src-electron/agent-runtime/request-user-action.js`）：`title`（≤40 字，必填）、`reason`（必填）、`url`（可选，http/https 完整地址）、`timeout_seconds`（可选，默认 1800，1–86400）。
- 挂起构造（`src/utils/request-user-action.js` `buildRequestUserActionSuspend`）：回传 `suspend: {result: {attention: {kind: "login", url?}}, response: "{title}\n{reason}", deadline: ISO}`——**完全复用既有 TS 挂起链路**（冻结、通知、审批、回填、恢复零新协议）。
- 后端消费（`agent_loop/tool_results.py:867-873`）：挂起 result 携带 `attention` dict 时，审批通知 payload 附 `{kind, url}`，通知中心据此改按钮文案（「已完成，继续 / 放弃 / 打开页面」）并把**本人发起的申请归入待办**而非「我发起的」。
- 后端 `ToolSuspendPayload.result` 为 `Any`（`schemas.py:4248`），attention 键可透传，**协议层零改动**。
- 服务端未开启挂起恢复时 Electron 返回降级文案（`REQUEST_USER_ACTION_UNSUPPORTED_MESSAGE`），不挂起。

**Java 现状**：
- `ToolSuspendPayload.result` 是 `JsonNode`——**协议载体已天然兼容 attention 键**，无需改 envelope；但 `SuspendMetadata` 构建器只有 correlation_id/result_token/approvers/approval/notify/deadline 六键，无 attention 入口。
- 无 `request_user_action` 工具定义与实现。
- **worker 连 `ask_user` 都未接线**：`AskUserPlugin` 存在于 plugins 模块（同步 `UserInteractionHandler` 回调形态），但 `DigitalWorker` 装配面（`BuiltinPlugins.registerAll/registerMedia/registerSchedules/registerSkills`）不含交互工具，`registerAskUser` 仅 examples 使用。headless 数字人遇到需要问人的场景当前无任何工具面。
- 注意形态差异：Electron 的 `request_user_action` 是**挂起等待**（异步、跨进程、可超时），Java `AskUserPlugin` 是**同步 CompletableFuture 回调**（宿主进程内）；两者不是同一语义，不能拿 AskUserPlugin 直接顶替。

### A-3｜浏览器登录/授权页探测零实现

Electron Phase 2 在内置浏览器 `navigate`/`tabs_create`/`click` 三个工具后执行只读探测 `detectLoginGate(viewId)`（`inapp-browser-manager.js`）：依次看地址特征（`isLoginRedirectUrl` + 插件 auth 配置）、面板会话过期错误页（`session-expired`）、插件声明的登录 DOM 特征（selectors/titleKeywords）；命中时在工具返回文本末尾追加系统提示，由模型决定是否调用 `request_user_action`。探测只读、不触发会话恢复；读取类工具与 chrome_session 桥接路径不探测。

**Java 现状**：browser 模块（HEADLESS Chromium / REMOTE_CDP）零 login/auth 探测逻辑。后台浏览器任务遇登录页会带着失败继续或空转结束——与 Electron 修复前同款缺陷。依赖 A-2（探测命中后的落点工具）。

### A-4｜会话终态 attention 知会零实现

Electron Phase 1（`426ee646`）：后台会话一轮终态按 `session-outcome-attention.js` 归类上报——用户主动 cancel/pause 不通知；出错→`failed`；正常结束且末句以问号结尾→`await_reply`（已知局限：问号+引号/强调结尾漏判）；否则→`completed`。是否真正打扰由前后台/聚焦门控决定。恢复流程进入 `waiting_user_resume` 上报 `resume_required`（`agent-loop-recovery.js`）。

**Java 现状**：worker 任务终态走平台 task.* 回报（权威），无 attention 知会；TaiyiAgent 会话结束无用户通知面。GS 系列 `requires_user_resume=true` 时 Java 已有 WAITING 状态机与 onTaskWaiting，但**不产生用户可见的待办**（平台审批通知只覆盖工具挂起，不覆盖「需手动继续」）。

**适用性**：同 A-1，headless 形态下「前台门控」不存在，若跟随需重新定义触发条件（如：仅 task 终态且 notifyOnTerminal、或仅 WAITING 无人认领时）。

### A-5｜docs/digital-worker.md assistant 出站约束表述过时

`docs/digital-worker.md:165` 主体表格 assistant 行仍写「**出站硬约束：只能向同一 owner 的主体发送**，跨 owner 一律拒绝（策略不可放开）」。

后端 `40b1ad32e1`（2026-12-09）已移除该硬约束：`agent_principal/service.py:411-465` 现行语义——跨 owner 按目标 `allow_from`/`deny_from` 名单准入（黑名单优先；XEAI 名单不可达按拒绝）；**助理跨账号投递恒需目标一侧人审批**（不看 require_owner_approval 配置）；send_todo 跨账号挂起本次工具调用、审批通过后服务端按暂存参数派发并重新校验。notice 跨账号名单放行后仍可能 403（审批挂起）。

**影响**：文档误导使用方以为跨 owner 派发不可用；实际 assistant 账号凭证形态可走「名单准入+审批」链路。SDK 代码行为正确（403 detail 透传、无本地 owner 硬校验），仅文档需修正。

### A-6｜PrincipalClient.createTodo javadoc 过时

`PrincipalClient.java:225` 注释「403 = dispatch admission denied (**assistant owner-only** / cross-account approval)」——当时建议改为「contact-list denied / cross-account approval pending」。**2026-12-12 更正**：该建议已作废。C-6a 确认 403 为终态口径，注释应写成终态拒绝，不留待审批；账号凭证的 REST 接口不进入挂起审批，挂起审批只在工具面的 `send_todo`（助理来源）中发生。另外「owner-only 过时」的说法不准确：「助理仅所有者可派发」对非助理来源仍在后端生效（`client_task_tools.py:1597-1602`），REST 面即如此。注释已按终态口径修改并提交（`e05db9f`）。代码零改动。

## 2. 上次审查遗留项闭环核对（L 系列）

| 项 | 上次状态 | 本次核实 | 结论 |
|----|----------|----------|------|
| L-1 PN-C actor 转发真实验收 | 悬空（P 系列唯一） | AGENTS.md 仍标「真实验收待执行」；XD-C 验收未覆盖 | ~~仍悬空，P1~~ **已于 2026-12-12 收口（28/28 PASS × 2 轮，报告 acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md，P 系列无悬空验收项）** |
| L-2 N-6 冻结计次对照测试 | D 定案后待补 | core test 全 grep `model_failure/freezeLimit/计次` 零命中 | **未补**，P2 |
| L-3a GS §8.4 回填 | 待回填 | §8.4 仍写「GS-E 待环境…R-1~R-5 待执行」，但 GS 真实验收报告已收口（R2 10/10，R1/R3/R4a/R4b/R5 同夹具通过） | ~~**未回填**，状态行与事实不符~~ **已回填**（2026-12-11 AT-C L-3a，GS 计划 §8.4 状态行已更新为已收口） |
| L-3b roadmap §9.9 回填 | 待回填 | 表尾仍写「全模块 345 项测试」（当前全仓 1195+）；Phase S–Y「待平台联调」项部分已被 R4/R5/XD 覆盖未更新 | ~~**未回填**~~ **已回填**（2026-12-11 AT-C L-3b，roadmap §9.9 四行 + 总结段已更新为 1262 项基线） |
| L-3c M2 提案状态行 | 待更新 | 提案仍写「Electron M2 同步待桌面团队排期」；实际 Electron `security.js:920` `indirectExecutionMessage` 已落地（含嵌套递归） | **未更新**，Electron 已闭环 |
| L-3d SC 计划 N-5 口径备注 | D3=B 定案待补 | SC 计划 grep 无 N-5/冗余帧备注 | **未补** |
| L-4 C-6a/b | 已登记待答复 | C-6a 已确认（2026-12-12，终态口径）；C-6b 已于 2026-12-12 核查并答复（需要真实验收，范围见 drift-gap 报告 C-6b 表后说明），验收未执行 | **部分关闭**：C-6a 关闭，C-6b 已答复、待安排验收，非阻塞 |
| N-3/N-4（device-name/read_sync） | XD 期已实施 | AGENTS.md 已登记闭环 | 已闭环，无需动作 |
| XD-A/XD-B1/XD-B2/XD-C | 已收口 | 7b40c8f 在 main，报告齐全 | 已闭环 |

## 3. 负面清单（核实后确认 Java 无需跟随）

1. **attention 协议载体**：后端 `ToolSuspendPayload.result: Any` + Java `JsonNode`——attention 键透传零协议改动，不存在 envelope 缺口（若实施 A-2 只需 SuspendMetadata 增构建入口 + 对照单测）。
2. **`GET /run/tool-calls/waiting`**：Java `SuspendedToolCallClient` 已实现（TS 系列），Electron `d3d92857` 的等待状态条是渲染层 UI，Java 无对应面也不需要。
3. **Electron 渲染层 UI 提交**（审批弹窗拖动/收起 `80466ceb`、通知卡片入队 `e16bbec8`、顶栏前进按钮 `c03bdf5c` 等 9 个）：纯桌面 UI，与 SDK 无关。
4. **后端缓存命中统计/每日趋势接口**（`1e8792a6b2`、`99bdeab343`）：管理面统计，SDK 无消费场景。
5. **后端消息范围修正**（`01e26fb48e`）：应用管理员消息可见性，平台内部权限修正，SDK 零影响。
6. **协同主体管理接口文档**（`b0d9a107dd` 等 4 个 docs 提交）：后端管理面文档，SDK 主体治理边界不变（SDK 不创建/改写主体）。
7. **语音模式工具清单修复**（88c9a14f 附带）：Electron 语音专属，Java 无语音面。
8. **ASR 多标签修复**（`a097276f`）：桌面专属。

## 4. 建议处理顺序（待用户定案后执行）

1. ~~**P1：L-1 PN-C actor 转发真实验收**（搭 C-6b 同轮）——P 系列最后一项悬空验收~~ **已于 2026-12-12 独立收口（28/28 PASS × 2 轮，SDK 零改动零缺陷，报告 acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md）**；C-6b 已于 2026-12-12 核查并答复（需要真实验收，范围见 drift-gap 报告 C-6b 表后说明），验收尚未安排（非阻塞）。
2. **P2：A-5/A-6 文档修正一批**（零代码改动，低风险）+ L-3 四处文档回填 + L-2 N-6 对照测试。
3. **决策后：A-1~A-4 是否立项**——核心问题是「headless 数字人是否需要 attention 链路」（见 §5 D1）。若立项，建议结构：
   - AT-A：`request_user_action` 工具 + SuspendMetadata.attention 构建入口 + 挂起链路复用（A-2，协议零改动）
   - AT-B：browser 登录探测（A-3，依赖 AT-A）
   - AT-C：attention REST 客户端 + 终态/WAITING 知会（A-1/A-4，需先解决 tyac- 白名单与 agentbot 目标语义两个外部确认）
   - 若定案不跟随：在 digital-worker.md 增边界声明（「介入事项知会为桌面形态专属，数字人终态以平台 task.* 回报为权威」），避免后续审查重复立项。

## 5. 决策点（待用户定案）

| 编号 | 问题 | 选项 | 倾向 |
|------|------|------|------|
| D1 | A-1~A-4 attention 链路 Java 是否跟随 | **A** 全量跟随（AT-A/B/C 三批）；**B** 仅跟随申请类（AT-A/B：request_user_action + 浏览器探测，复用 TS 挂起链路零新 REST）；**C** 不跟随，文档边界声明 | **B**——申请类（登录/授权）是 headless 浏览器任务的真实痛点且协议零改动；知会类（A-1/A-4）在 headless 形态语义需重定义且 tyac- 白名单挡路，价值/成本比低 |
| D2 | A-5/A-6 文档修正与 L-3 回填是否本轮执行 | **A** 本轮一批执行；**B** 攒到下轮 | **A**（零风险纯文档） |
| D3 | L-2 N-6 对照测试是否本轮补 | **A** 本轮补；**B** 随 AT 系列或下轮 | **A**（上次定案已承诺，拖欠两轮） |
| D4 | 若 D1 含 AT-C：tyac- 白名单是否申请后端扩展 `/agents/client/attention` | **A** 登记外部确认项问后端；**B** 仅账号凭证形态支持，tyac- 本地拒绝（镜像 C-2 口径） | **B**——attention 是「自报给本人」的授权侧动作，与 C-2「授权动作用账号凭证」设计原则一致；但 agentbot 服务账号的 `approval_target_for_user` 语义仍需后端确认（若 D1=B 则本项不触发） |

## 6. 取证索引

- 后端 attention 端点：`taiyiflow-dev/src/backend/base/taiyiflow/api/v1/agent_client.py:1156-1240`
- 后端 attention schema：`schemas.py:4788-4850`（ClientAttentionCreateRequest/Result、ResolveRequest/Result）
- 后端 attention 服务：`services/client/notifications.py:71-74`（常量）、`:609-620`（限频豁免）、`:739-838`（create/resolve）
- 后端 attention 审批归类：`services/agent_loop/tool_results.py:867-873`
- 后端 tyac- 白名单：`services/auth/utils.py:67-79`
- 后端 assistant 跨 owner 现行语义：`services/agent_principal/service.py:411-465`（`40b1ad32e1`）
- 后端接口文档：`doc/backend/api/客户端介入事项上报接口.md`
- Electron attention API：`src/api/agent-attention.js`；终态归类：`src/stores/assits/session-outcome-attention.js`
- Electron request_user_action：`src-electron/agent-runtime/request-user-action.js` + `src/utils/request-user-action.js`
- Electron 登录探测：`src-electron/agent-runtime/inapp-browser-manager.js` `detectLoginGate`（`88c9a14f` +44 行）
- Electron M2 已落地：`src-electron/agent-runtime/security.js:920` `indirectExecutionMessage`
- Electron 计划：`.github/prompts/background-session-attention-plan.md`（D1–D14 已拍板；阶段 1 已提交、阶段 2 已实施未真机、阶段 3 回归未做；范围声明不含 chatui/cli，未涉及 Java）
- Java 零实现取证：core/plugins/browser/worker 主代码 grep `attention|request_user_action` 零命中；`DigitalWorker` 装配面无 registerAskUser；`SuspendMetadata` 六键无 attention；`ToolSuspendPayload.result` 为 JsonNode（载体兼容）
- Java 过时表述：`docs/digital-worker.md:165`、`PrincipalClient.java:225`
- 遗留项取证：GS 计划 §8.4（:188-202）、roadmap §9.9（:742-760）、M2 提案状态行（:5）、SC 计划无 N-5 备注、core test 无 model_failure 对照

## 7. 变更记录

- 2026-12-11：立项审查。三仓基线盘点（Java 7b40c8f / 后端 1512a365b5 / Electron 94fdbb75）；A-1~A-6 新差距取证、L-1~L-4 遗留核对、负面清单 8 项、决策点 D1–D4 待用户定案。本报告为审查报告，未改动任何代码。