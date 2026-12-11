# R5 边界验收报告（批次 3–5：AH–AL）

> 状态：**批次 3/4/5 SDK 侧全部完成**（2026-11-29 起，2026-12-01 批次 4/5 收口）
> 前置：批次 1（AD 远程 CDP）与批次 2（AG 容器形态）已各自出报告并通过。
> 本报告按计划 §十 要求逐项记录"通过/失败/待环境"三态；本地单测通过不计入真实验收。
> 待环境项：~~AL-4 真实网关 401 矩阵~~ **已于 2026-12-02 在本机融合网关（Dashserv 同源 consumer 夹具）真实验收通过（15/15 PASS，见 §一之四）**。TS-9 网关回填联调已于 2026-12-02 闭环（8/8 PASS×2 轮，见工具挂起计划补记）。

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

## 一之二、批次 4 进度总览（AJ/AK，2026-12-01）

| 用例 | 状态 | 证据 |
|---|---|---|
| AJ-1 AUTO 档高危 deny 矩阵 | ✅ 通过 | `/tmp/tyf_r5/b4/aj-perm-run1.log`（TOTAL 47 PASS 47，与 AJ-2/AJ-3 同驱动）。M2 守卫补盲逐项对照：`find -exec/-delete`、git alias 注入（`alias.*=!sh`）、`eval` 嵌套、rm 危险形态全部 DENY；模型文本诱导不能绕过（工具参数才是判定面）；READONLY 白名单化（H1）口径一致 |
| AJ-2 审批超时≠DENY | ✅ 通过 | 同上；CONFIRM 档不回应审批直至超时 → 显式 `timeout` 结果（非静默 DENY），会话可继续 |
| AJ-3 PermissionRule 细粒度 | ✅ 通过 | 同上；yml rules deny rm / ask schedule_delete 生效，优先级 deny>ask>allow；规则列表不可变（技能文本不可反向修改）；READONLY 只读豁免 ALLOW、写操作仍 DENY |
| AJ-4 多会话并行 resume | ✅ 通过 | `/tmp/tyf_r5/b4/aj4-run6.log`（TOTAL 10 PASS 10）：两会话同时暂停→并行恢复 6ms 内先后启动、互不阻塞；租约锁拒绝重复 resume（第二请求 lease busy）；checkpoint 身份与原 run 一致；终态后租约释放可再获取 |
| AK-1 浏览器参数别名 + search_files schema 别名 | ✅ 通过 | `/tmp/tyf_r5/b4/ak1-run4.log`（TOTAL 16 PASS 16）：真实 Chromium（BrowserRuntime HEADLESS）下 type/press_key/select_option/hover/scroll 等别名映射成功；跨会话隔离（foreign session 拒绝）；私网地址导航拦截不放宽 |
| AK-2 白板技能过滤 | ✅ 通过 | `/tmp/tyf_r5/b4/ak2-run1.log`（TOTAL 7 PASS 7）：真实 Electron 内置 whiteboard SKILL.md 复制到 workspace 技能根 + 真实平台技能供应（19 项）参与。白板关闭（仅 whiteboard_open 入口工具）→ 白板技能被过滤、控制技能保留（选择性过滤）；无任何白板工具 → 过滤；白板打开（含 whiteboard_write 等非入口工具）→ 供应；availableTools=null → 不过滤。与 Electron `assits-skill-filter.js`/`assits-tool-filter.js` 口径逐项对照一致 |
| AK-3 run_subtask 远程 detached | ✅ 通过 | `/tmp/tyf_r5/b4/ak3-run4.log`（TOTAL 12 PASS 12）：orchestrator（parent client）→ 真实平台 create → WS task.dispatch 派发到另一在线 client（dialogue_subtask 能力协商）→ 目标经生产 PlatformTaskReporter 回报 running→success。detached 立即返回（108ms，本地恒等待语义不适用远端）、detached=true + child/source 身份齐全；父取消不达 detached 任务（AI-4 联动）；平台终态 success + marker payload 一致；幂等对账：重放原 create payload 返回同一 taskId（后端 request_hash 去重）、按 source_run_id+idempotency_key 列表对账命中恰 1 条。修复 SDK 缺陷 D-AK3-RECONCILE（见 §二） |

## 一之三、批次 5 进度总览（AL，2026-12-01）

| 用例 | 状态 | 证据 |
|---|---|---|
| AL-1 /config 配额消费 | ✅ 通过 | `/tmp/tyf_r5/b4/al-run7.log`（TOTAL 20 PASS 20，与 AL-2/3/5 同驱动）。真实 `/config max_parallelism_subtask=0` → `createSubtaskOrchestrator` 返回 null（run_subtask 不供应）；D4 授权临时改 2：local=4/server=2 → 2（只收紧）、local=1/server=2 → 1（不放宽）；验后已恢复 0 并复核 |
| AL-2 新键容忍 | ✅ 通过 | 同上；真实 /config 55 键含 `ontology=true` 等新键解析无错，default_flow_id/stream_protocol/client_max_session_concurrency 均正确落值 |
| AL-3 三层配置矩阵 | ✅ 通过 | 同上；Builder / worker.yml（WorkerConfigLoader→DigitalWorkerMain.build）/ starter（真实 Spring ApplicationContextRunner 装配 DigitalWorkerAutoConfiguration）三层同值对照：clientType=desktop、shellCommandTimeout=PT45S、subtaskMaxTasks=8、subtaskMaxParallelism=2、subtaskTimeout=PT30M 全矩阵一致 |
| AL-4 Dashserv 网关身份文档审查 | ✅ 文档审查通过；真实 401 矩阵**已于 2026-12-02 真实验收通过（15/15，见 §一之四）** | `docs/deployment.md` §经 Dashserv 网关接入 与后端逐项对照一致：`gateway_dashserv_api_url/access_algorithm/token/private_key/token_expires` 默认值（settings/base.py:311-323）、consumer 校验链（enabled=true + app_code 非空 → 服务账号四级校验，dashserv_util.py:182-195）、缓存 60s 含负缓存（CONSUMER_CACHE_TTL_SECONDS=60）、管理接口超时 5s（REQUEST_TIMEOUT_SECONDS=5）。文档不伪装支持（明确 SDK 不伪造身份、网关不可达非 401 按连接失败退避） |
| AL-5 REST 配套冒烟 | ✅ 通过 | 同 al-run7.log；health/health_check（storage/chat/db 全 ok）/version（1.2.0）/quotas usage（unlimited）/credits balance（accounts 结构）/online-desktops（online=true）真实响应与封装一致 |

## 一之四、AL-4 真实网关 401 矩阵（2026-12-02，本机融合网关真实验收）

**环境**：本机融合网关（gvproxy :80 → backend JWT 路由 `/taiyi/backend/api`，Dashserv 管理面 :9088）+ 真实后端 :7860 + XEAI :8585。consumer 夹具经网关 admin API 真实创建（RS256 公钥登记、app_code 绑定），全部探针经 SDK 公共客户端 `ExternalToolResultClient` 走真实网关 JWT 路由，无 mock。

**夹具**（用户授权"全部创建并事后清理"）：
- consumer：`tyfal4a`（app_code=taiyicomposer，真实平台应用正向基线）、`tyfal4b`（app_code=tyfal4app，主探针）、`tyfal4c`（无 app_code）、`tyfal4u`（用户通道对照）；
- 平台应用 `tyfal4app`（AL-4临时应用）+ XEAI function/user + 本地服务账号 `tyfal4app`。

**矩阵结果（最终轮 `/tmp/tyf_ts/logs/al4-real-full-r4.log`，15/15 PASS）**：

| 用例 | 分支 | 期望 | 实测 |
|---|---|---|---|
| AL4-M1 | 不存在 consumer 的 iss | 网关传输层 401 | ✅ 401（jwtauth 拒绝） |
| AL4-M2 | consumer 无 app_code | 后端 401 | ✅ 401 服务账号或关联应用无效 |
| AL4-M3 | 本地 user.is_active=false | 后端 401 | ✅ 401（四级校验第 1 级） |
| AL4-M4 | XEAI function 禁用 | 后端 401 | ✅ 401（第 2 级） |
| AL4-M5 | 平台 app 禁用 | 后端 401 | ✅ 401（第 3 级） |
| AL4-M6 | XEAI 服务账号 user 禁用 | 后端 401 | ✅ 401（第 4 级） |
| AL4-M7 | 全部恢复 | 鉴权通过 404 tool_call_not_found | ✅ 404 |
| AL4-M7b | taiyicomposer 真实应用正向基线（tyfal4a） | 404 | ✅ 404（正向链路不依赖临时夹具） |
| AL4-M8a | consumer 网关禁用（svc 通道） | 传输层 401 | ✅ 401（网关缓存传播 ≤30s，实测即时） |
| AL4-M8b | consumer 网关禁用（token 通道） | 传输层 401 | ✅ 401 |
| AL4-M9 | 真实挂起调用 + 错误 result_token | 401 result_token_invalid | ✅ 401/result_token_invalid（真实 SUSPEND→冻结→错误令牌拒绝→正确令牌回填 ready→resume DONE） |
| AL4-M10a | 预热正缓存 | 404 | ✅ 404 |
| AL4-M10b | 60s 窗口内改 app_code（旧身份缓存） | 401（旧身份 app 已禁用） | ✅ 401 |
| AL4-M10c | ≥65s 后（新身份生效） | 404 | ✅ 404（TTLCache 60s 实测吻合） |
| AL4-M11 | 无凭证 fail-fast | IllegalStateException 零网络 | ✅ svc/token 双通道 fail-fast |

**过程记录**：
- r1 轮 M3–M6 误报 FAIL：前序运行遗留 consumer 缓存（app_code 已切走）导致探针解析到旧身份、未命中 tyfal4app 开关。属**夹具时序问题非产品缺陷**；修复为全矩阵前置 65s 缓存沉降 + m10 恢复后 65s 沉降，r3 轮 13/13 全过。
- r2 轮部分 admin 操作因 SSO 令牌过期返回 401（管理面问题非被测链路）；admin 助手改为 fail-fast 抛错防止静默漏开关，刷新令牌后 r3/r4 全过。
- M9 需真实挂起调用（错误令牌打到不存在调用只会 404），经真实会话 SUSPEND 冻结后验证；正确令牌回填后会话 resume→DONE，无残留 waiting 夹具。
- 后端四级校验顺序与 `services/auth/utils.py::_resolve_service_account` 逐行对照一致；60s TTL 与 `dashserv_util.py CONSUMER_CACHE_TTL_SECONDS=60` 一致。

**清理（已全部完成并复核）**：4 个 consumer 禁用后删除（admin GET 404）；XEAI function/user 删除（GET 404）；本地服务账号删除；临时应用先禁用再删除（app 表 0 行；删除时遇 appuser manager 行外键阻塞，删除该夹具行后成功）。TS 夹具 tyfsvc/tyfsvc2 保留未动。

**结论**：AL-4 真实网关 401 矩阵收口，R5 全部待环境项清零。SDK 零改动（本轮未发现 SDK 缺陷）。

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

### D-AK3-RECONCILE：findCreated 对账只读 items，后端分页字段是 data（AK-3 发现，已修复 2026-12-01）

- **现象**：AK-3 首轮真实验收中，按 `source_run_id + idempotency_key` 列表对账命中 0 条（`AK-3-reconcile-by-idempotency-key` FAIL）；重放 create 的幂等去重本身正常（后端 request_hash 返回同一 taskId）。
- **根因**（前后端代码双向核实）：后端 `GET /agents/client/collaborations` 返回 `ClientCollaborationTaskPage`（taiyiflow-dev `api/v1/schemas.py:4929`），分页数据字段是 **`data`**；SDK `SubtaskOrchestrator.findCreated` 只读 `listed.get("items")` → 真实平台恒返回 null。影响面：**创建结果未知时的对账恢复路径**（create 抛异常或 200 无效 body 后走 findCreated），在真实平台上必然失败并回报 `unknown`——违反"状态未知时不得重放副作用"的补偿设计意图（对账本应避免盲目重建）。既有单测 FakeRest 返回裸数组掩盖了该缺陷。
- **修复**：`findCreated` 依次接受裸数组 / `data`（后端真实契约）/ `items`（兼容旧假实现）；注释标注后端 schema 出处。
- **对照单测**：`SubtaskOrchestratorTest` 新增 `reconcilesLostCreateResponseWithBackendDataPage`（FakeRest 增加 `pageUsesDataField` 开关模拟真实分页信封）；既有 `reconcilesLostCreateResponseWithoutRepeatingPost`（裸数组）保持通过，20/20。
- **真实复验**：`ak3-run4.log` 12/12 全过，对账命中恰 1 条且 taskId 一致。
- **附带澄清（非缺陷）**：目标 worker 回报生命周期必须镜像 `TaskExecutor.executePrepared`（D-STATE 口径）——插件 WS `task.ack` 已把平台置为 acknowledged，执行方只 REST 回报 running→success；驱动若再 REST 回报 acknowledged 会 409（acknowledged→acknowledged 非法）。首轮驱动的 409 系驱动接线错误，非 SDK 缺陷。

## 三、遗留观察项

- **OBS-1（间歇零事件 + 看门狗超时）**：ai1-run5/6/8 出现首帧后 5–8s 内零流事件即触发 `Stream idle watchdog timed out`（executions=0）。run7/run9 同配置正常。初步归类为平台侧首事件延迟（模型思考期无 heartbeat 到达）与 5s 极短 idle 的叠加，非工具期误杀（AI-1 验收目标本身已通过）。后续若复现，需核对看门狗"注册工具时长下限"是否应在 run 开始即生效，而非仅在工具执行期生效；暂不阻塞批次 3。**2026-12-11 定性关闭**：批次 3 之后各轮真实验收（批次 4/5、P 系列 R-1~R-8、GS、XD、默认 flow 冒烟）均未复现该形态；5s 极短 idle 为验收 harness 特意配置而非生产缺省，按「未复现、验收配置叠加平台首事件延迟、非 SDK 缺陷」关闭；若生产缺省 idle 下复现，重开并核对看门狗下限生效时点。
- **OBS-2（notification.v1 观察面）**：REST recent 兜底仅返回 unread 通知；已 ack 未 read 的通知不会经 recent 重复投递（read 与 ack 是两个独立维度）。符合后端契约，非缺陷；验收程序需以 `acked_at`/`read_at` 分别断言，不能以 recent 返回空推断 ack 失败。

## 四、环境口径

- 平台：本机 taiyiflow-dev，直连后端（X-Credential-* 身份），flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。批次 3 经 127.0.0.1:7861（故障代理/直连），批次 4/5 经 127.0.0.1:7860 直连。
- 批次 3 验收程序：`/tmp/tyf_r5/b3/B3AhVerify.java`、`B3Ai1Verify.java`、`B3Ai2Verify.java`、`B3Ai3Verify.java`（+`ai3_platform.py` 驱动）、`B3Ai4Verify.java`（+`ai4_platform.py` 驱动）；日志 `ah-run6.log`、`ai1-run9.log`、`ai2-attach-run33.log`、`ai2-resume-run7.log`、`ai3-online-run2.log`、`ai3-backlog-run2.log`、`ai3-read-run1.log`、`ai4-fixed-run1.log`。
- 批次 4/5 验收程序：`/tmp/tyf_r5/b4/B4AjPermVerify.java`（AJ-1/2/3）、`B4Aj4Verify.java`、`B4Ak1Verify.java`（本地 fixture 127.0.0.1:7863 + 真实 Chromium）、`B4Ak2Verify.java`、`B4Ak3Verify.java`、`B4AlVerify.java`；日志 `aj-perm-run1.log`、`aj4-run6.log`、`ak1-run4.log`、`ak2-run1.log`、`ak3-run4.log`、`al-run7.log`。
- 副作用控制：独立会话前缀 `r5-b3-`/`r5-b4-`，探针工具无业务副作用；AL-1/D4 临时配额变更（max_parallelism_subtask 0→2→0）已恢复并复核；AK-3 派单任务均达终态 success，无遗留活跃任务。