# 审查报告：R-8 收口后跨仓漂移差距清单（Post-R8 Cross-Repo Drift Gap Review）

- 日期：2026-12-10
- 审查人：智能体（逐行核查两仓代码 + 全部 36 份 `.github/prompts` 计划/报告/提案盘点）
- 对照基准：
  - 本仓 HEAD `9d1d20c`（PN 系列外部确认项清单）
  - 后端 `../taiyiflow-dev` 分支 `feature/background-attention`，HEAD `5fea884b85`（协议权威）
  - Electron `../taiyiflow-electron` HEAD `b7d9c65c`（执行控制与工具运行时参照）
- 性质：**审查报告，非实施计划**。本报告不改动任何代码；N 系列差距如需实施，另行立项或在既有系列（GS/SC/PN/S）内登记后推进。
- 触发背景：用户要求盘点「计划中未对齐/未处理的功能」，逐项与后端与 Electron 当前代码比对核实。
- 关联文档：
  - `.github/prompts/plan-taiyiflowJavaSdk-principal-notification-alignment.prompt.md`（P 系列唯一权威实施计划；本报告 §1-1/§1-2/§1-3 为其遗留项现状核实）
  - `.github/prompts/acceptance-taiyiflowJavaSdk-pnd2-r8-real-platform.prompt.md`（R-8 收口报告；档 b 口径与 REST payload 扩展确认项源头）
  - `.github/prompts/plan-taiyiflowJavaSdk-schedule-cancel.prompt.md`（SC 系列；Q3=B 派发重放独立议题源头）
  - `.github/prompts/plan-taiyiflowJavaSdk-graceful-shutdown-recovery.prompt.md`（GS 系列；§8.4 状态过时待回填）
  - `.github/prompts/plan-taiyiflowJavaSdk-roadmap.prompt.md`（§9.9 真实平台联调残留未逐项回填）
  - `.github/prompts/proposal-taiyiflowJavaSdk-cross-sdk-security-alignment.prompt.md`（M2 Electron 同步状态行已过时）
  - `.github/prompts/review-taiyiflowJavaSdk-schedule-security-gap.prompt.md`（S 系列；N-1 与 S 系列同属 shell/schedule 执行面但为新增差距）

## 0. 结论（一句话）

**计划内遗留项中仅「PN-C 同账号 actor 转发真实验收」是悬空的验收项，其余为待后端决策/排期的非阻塞项；但 2026-12-05～12-09 后端与 Electron 的新提交引入了 8 项未在任何计划登记的跨仓漂移（N-1～N-8），其中 shell_exec 工作区扫描语义落后（N-1）与网关 302 登录页令牌失效不识别（N-2）为功能性缺陷，建议优先立项。**

## 1. 计划内明确登记、至今未闭环的项（现状已逐项核实）

| # | 遗留项 | 出处 | 2026-12-10 核实结果 | 阻塞性 |
|---|--------|------|---------------------|--------|
| 1-1 | **PN-C 增补「同账号 actor_principal_id 转发」真实验收** | PN 计划 §4；R-8 报告遗留项 | SDK 侧 2026-12-08 已落地（`d50854c` 前置增补：taskFromPayload 解析 source_principal_*、todoChatRequest 条件转发、sameOwnerProbe 两步只读探针，8 项单测含 3 反证）；**真实平台验收从未执行**，是 P 系列唯一悬空验收项 | ~~非阻塞，但应尽快收口~~ **已于 2026-12-12 收口（28/28 PASS × 2 轮，报告 acceptance-taiyiflowJavaSdk-pnc-actor-real-platform.prompt.md，SDK 零改动零缺陷）** |
| 1-2 | **REST 通知面结构化 payload 扩展（档 b 真实可达性）** | R-8 报告 §3-1/§5 | 后端 `ClientNoticeCreate`（agent_principal_client.py）**仍无 payload 字段**——REST `sendNotice` 的 task_result 通知 payload={} 不触发档 b 对账；携带结构化 payload 的通知仅 S-14 调度 notice 与后端内部终态通知两条通道。~~待产品决策是否扩展~~ **2026-12-12 用户确认：不扩展**（档 b 的正式输入是后端内部终态通知；开放自由 payload 会让「通知内容即权威」的 b 档可被伪造），SDK 维持单测覆盖收口口径不变 | 已关闭（不扩展） |
| 1-3 | **C-2 tyac- 白名单最终排期确认** | PN 确认清单 §三 | `PRINCIPAL_CREDENTIAL_ALLOWED_PREFIXES` 未扩展；后端已答复倾向维持不扩展且为设计原则口径（授权动作用账号凭证、主体凭证只做执行）。SDK 本地拒绝口径正确，~~仅剩排期确认~~ **2026-12-13 用户确认：维持不扩展为终态口径，排期确认关闭** | 已关闭 |
| 1-4 | **SC「派发重放」独立议题未立项** | SC 确认清单 Q3=B | 后端明确「本期只补投取消，派发重放另行立项」：`dispatch_schedule_task` 无 presence 时事件丢失→执行记录直接 failed 的既有缺口~~至今未立项~~ **2026-12-12 已立项**：后端方案选「离线排队、上线补投」，计划见 `taiyiflow-dev/.github/prompts/plan-scheduleDispatchReplay.prompt.md`（~~待确认，未实施~~ **2026-12-12 后端已实施入库**：`381a3599bb` 执行记录增加离线排队时间字段 / `3bccd0dd85` 离线派发改为排队、到期或被新一轮取代时置失败 / `3ed970de3a` 终端上线后补投排队记录；补投复用 `schedule_task.dispatch`，SDK 既有接收链路直接兼容、零改动）。~~真实平台验收未执行~~ **2026-12-13 用户确认：后端侧真实验收已由后端团队完成，SDK 侧零改动无验收行为，归口关闭** | 已关闭（归口后端团队，SDK 侧无动作） |
| 1-5 | **roadmap §9.9 真实平台联调残留未逐项回填** | roadmap Phase S/T/U/V/W/X/Y/Z | ~~表内「跨进程补传与死信联调（T）」「跨实例接管与取消竞态（V）」「产物上传元数据真实性（W）」「MCP 后端配置下发联调（Y）」「生产压测（S）」部分已被 R4/R5/GS 验收覆盖，但计划表未逐项回填，哪些真正闭环已不可辨认~~ **2026-12-13 核实：U/V/W/Z 四行已在 2026-12-11 AT-C L-3b 回填时更新为已覆盖，S/T/X/Y 保留为外部/后续验收项且表后总结段已明确说明，无需再改** | 已关闭 |
| 1-6 | **GS 计划 §8.4 状态过时** | GS 计划 §8.4 仍写「待环境」 | ~~GS-E R2 已于 2026-12-04 真实收口（10/10 PASS，报告 acceptance-taiyiflowJavaSdk-gs-real-platform.prompt.md 在库），后端排空分支已合并部署（`0bc959ca29`）。计划 §8.4 与执行清单未回填~~ **2026-12-13 核实：§8.4 已在 2026-12-11 AT-C L-3a 回填时划线标注已收口，无需再改** | 已关闭 |
| 1-7 | ~~观察项未关闭：OBS-GS-1（排空日志缺失）、OBS-1/OBS-2（R5）、SchedulePlugin 本地定时器与平台 report 契约核对（worker-disconnect 审查备注）~~ | 各报告 | ~~均未复现/未阻塞，但也无关闭记录~~ **2026-12-13 用户确认全部关闭**：三项观察项均未复现、未阻塞任何验收，经用户确认登录关闭，不再跟踪 | ~~观察项~~ **已关闭** |

## 2. 新发现跨仓漂移差距（N 系列，均未在任何计划登记）

来源：后端/Electron 2026-12-05～12-09 新提交，Java SDK 尚未跟随。逐项含证据位置。

### N-1｜shell_exec 工作区扫描三项语义落后（高优先级）【已闭环：XD-A 2026-12-10 实施，ShellPluginTest 38/38 + plugins 161 tests + 全仓 BUILD SUCCESS，见 XD 计划 §7.1；**真实验收 XD-1~3 已于 2026-12-11 收口**（chat 驱动 + worker 驱动各 2 轮全 PASS，平台任务终态 + 工具记录双通道断言），见 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md】

参照：Electron `f96ad1e7`（2026-12-08，fix(agent-runtime): shell_exec 前台扫描不再按会话归属过滤文件变更，支持声明目录级目标产物）。

| 子项 | Electron 现状 | Java SDK 现状（证据） | 后果 |
|------|---------------|----------------------|------|
| N-1a 前台扫描归属过滤 | 前台命令扫描发现的变更（含 edit）一律补报；归属过滤仅后台任务保留 | `ShellPlugin.appendArtifacts`（ShellPlugin.java:353-358）对前台仍按 `workspaceAudit.hasSnapshot` 过滤 edit | 脚本修改本会话从未写过的已有文件时，前台命令的 edit 变更被漏报，产物追踪不完整 |
| N-1b 目录级 fileOperations 声明 | create/edit 支持目录路径（不存在目录以 / 结尾），执行前展开为逐文件操作（快照存在→edit 否则→create），上限 `DIRECTORY_OPS_MAX_FILES=1000`；后台任务也消费声明 | `parseDeclaredOperations`（ShellPlugin.java:446-467）只认单文件路径，目录声明无展开逻辑 | 构建/批量输出场景（dist/ 等被扫描忽略目录）产物无法经声明追踪 |
| N-1c 基线扫描忽略 third_party | workspace-baseline.js:61 忽略列表含 `third_party` | `WorkspaceAudit.IGNORED_DIRECTORIES`（WorkspaceAudit.java:43-48）**无 third_party** | 第三方源码树把工作区撑过条目上限导致扫描整体跳过（degradation） |

工具描述文案（scan_workspace/fileOperations 的 schema description）也需随 N-1a/b 同步更新，镜像 Electron 的「必须声明目标文件 + 内联代码写文件示例 + 构建目录声明示例」口径。

### N-2｜网关 302 登录页形态的令牌失效不识别（高优先级）【已闭环（定性更正）：XD-B1 取证（2026-12-10，XD 计划 §7.2）证明本机融合网关**无 302 形态**——失效形态由 Accept 协商决定（json→401 JSON / html→200 登录页直出），SDK RestClient 固定 Accept json 使既有 401 换牌已覆盖主链路，原「302 不识别导致不换牌」前提在本机不成立；真实边界是 200 HTML 直出以解析异常逃逸，已按 XD-B2 方向 A（用户定案）修复：RestClient 2xx text/html 防御判定转 401 脱敏语义，WorkerAuth 零改动，RestClientTest 7/7 + WorkerAuthTest 15/15 + 全仓 BUILD SUCCESS（XD 计划 §7.3）；302+Location 判定不实施，待生产网关取证再立项；**真实验收 XD-4/5 已于 2026-12-11 按取证口径收口**（persistentToken 伪造令牌→网关 401→恰好一次换牌→worker 上线且 REST 通道 200；apiKey REST 面严格 fail-fast 零换牌 + worker connectTimeout 有界失败，两面拆分取证），见 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md】

参照：Electron `e240e86c`（2026-12-07，fix(agent-runtime): 工具的服务端请求令牌失效时换取新令牌并重试一次）。

- Electron 判定逻辑（http-client.js `isAuthExpiredResponse`）：401 直接判失效；`resp.redirected` 且最终 URL 跳出 API 前缀（302→登录页 200 HTML）也判失效；用持久令牌换牌后重试一次，换牌失败抛「登录已过期」，重试后仍失效按原 HTTP 错误处理。换牌函数并发去重（update-manager）。
- Java SDK 现状：
  - `WorkerAuth.executeWithRetry`（WorkerAuth.java:191-202）**只认 RestException.statusCode==401**；
  - `RestClient` 的 JDK HttpClient（RestClient.java:54-57）未显式设置 followRedirects，默认 NEVER——网关 302 会以 3xx 状态码抛出（非 401），不触发换牌；若未来改为跟随重定向则会拿到 200 HTML 在 `mapper.readTree` 抛解析异常，同样不触发换牌。
- 后果：融合网关下 persistentToken 过期时，worker REST 调用（任务回报、schedule、principals 等）直接失败且不换牌。与 R4 h2c 同类的网关形态缺陷。
- 建议：按 debug 流程先取证（本机融合网关 + 过期 persistentToken 复现 302 形态），确认后在 worker auth 面立项修复；判定口径镜像 Electron（302 目标跳出 API 前缀才算失效，API 内正常重定向不算）。

### N-3｜协同 WS 握手不上报 device-name（中优先级）【已闭环：2026-12-11 实施，CollaborationPlugin `deviceName()` setter + buildWebSocketUrl query + DigitalWorker Builder/默认主机名 + worker.yml `identity.device-name` 配置链路；新增单测 3 项（ProtocolTest），全仓 BUILD SUCCESS】

参照：后端 `0c92e1b074`（2026-12-08，feat(client): 客户端连接上报主机名，定时任务列表返回任务所属终端名称）；Electron client-collab.js:766-768 已上报。

- 后端消费：握手 headers/query 读 `device-name`（service.py:1862-1863，截断 64 字符）落设备在线记录 device_metadata；`/agents/client/schedules` 返回项补 `target_device_name`。
- Java SDK 现状：`CollaborationPlugin` 握手 query（CollaborationPlugin.java:650-665）只有 client-id/device-id/connection-role/device-type/client-type/instance-id/capabilities，**无 device-name**。
- 后果：Java worker 承载的定时任务在平台/Electron 列表显示不了所属终端名。
- 建议改动面：握手 query 增 device-name（主机名，截断 64）；配置面可留 worker.yml 覆盖项；补协议对照单测。

### N-4｜notification.reminder_action / notification.read_sync 未实现（中优先级）【已闭环（D2=B）：2026-12-11 实施，`notification.read_sync` 从 default 静默丢弃改为显式 case + 首次 INFO/后续 DEBUG 去重日志；docs/collaboration.md 登记 reminder_action/read_sync 边界声明；新增单测 2 项（ProtocolTest 1 + LoaderTest 0，read_sync 测试在 ProtocolTest），全仓 BUILD SUCCESS】

- 后端：`reminder_action`（snooze/dismiss）已登记协议表并消费（notifications.py）；`sync_client_notification_read` 向本实例内该用户**所有具备 notification.v1 capability 的连接**广播 `notification.read_sync`（service.py:3885-3914），并跨实例发布。
- Electron：两者均有（EVENT.NOTIFICATION_REMINDER_ACTION 发送 + EVENT.NOTIFICATION_READ_SYNC 入站处理，client-collab.js:97-98/931-933）。
- Java SDK 现状：声明 `notification.v1` capability（CollaborationPlugin.java:59），但 **reminder_action 无发送入口；read_sync 落入 default 分支静默丢弃**（CollaborationPlugin.java:778）。
- 定性：与 P 系列审查「capability 声明与实现不符」同性质但程度轻——read_sync 丢弃只影响多端已读同步观察，不影响通知投递/ack/对账主链路；reminder_action 是提醒 snooze 交互，数字人形态可能本就不需要。
- 建议：二选一——①补 read_sync 入站观察（WorkerHook 或日志）+ reminder_action 发送入口；②在 docs/collaboration.md 显式登记「Java worker 不实现 reminder_action/read_sync」边界（镜像 CLI-tunnel 事件族的处理方式）。**不允许维持现状的静默丢弃且无文档**。

### N-5｜schedule 下发仍回 WS task.ack，与 Electron 最新口径分叉（**已降级为冗余帧差异，D3=B 定案保留**）

参照：Electron `9ca73d70`（2026-12-07，fix(schedule): 定时任务下发后不再经 WebSocket 回执 task.ack，执行状态统一走回报接口）。

- Electron 移除原因：服务端要求 task.ack 必带 task_id，定时任务回执只带 schedule_id/run_record_id，每次下发被 invalid_envelope 拒绝。
- Java SDK 现状：`handleScheduleTaskDispatch` 仍 `sendScheduleAck`（CollaborationPlugin.java:921），靠 SC-E 修复的 `task_id=run_record_id` 占位（:578-580）通过校验，后端 `_record_schedule_task_feedback` 把 ack 映射为 running（service.py:3275-3276）。
- 定性（**2026-12-10 定案前取证更正**）：**功能可用非缺陷，且无状态语义分歧**。初稿曾表述「两端下发即 running 的时点语义不一致」——经核实后端 `router.py:353-357` 在 WS 下发成功瞬间即经 `mark_dispatched` → `update_run_record_dispatched`（crud.py:1167-1168，行级锁、仅 pending 推进）把 run record 置 running 并写 started_at，**不依赖客户端 ack**；Electron 移除 ack 后其记录同样在下发时刻被后端置 running。两端 running 时点实际一致，差异只剩 Java 多发一帧幂等冗余的 ack（后续 ack 再映射 running 无副作用）。取证详见 §5.3。
- 定案（D3=B）：保留 ack；在 SC 计划登记口径备注「Java 保留下发 ack，后端幂等映射 running，与 Electron 移除 ack 后最终状态一致」。零代码改动。

### N-6｜模型失败冻结推广 + 冻结计次上限，无对照覆盖（低优先级，需验证）

参照：后端 `7fb076f622`（2026-12-05，fix(agent-loop): 模型失败网络冻结推广至直连与所有可重试错误，新增冻结计次上限）。

- 后端变化：可重试模型失败统一冻结（不再限客户端隧道离线归因）；`model_failure_freezes` 计数（checkpoint.py:225-257），`MODEL_FAILURE_FREEZE_LIMIT=3`（runtime.py:69），超限转真实 error。
- Java SDK 现状：network-freeze 识别按 `pause_reason=network` 谓词消费（StreamEvent.java:169-187），**理论上零改动兼容**冻结帧；但「同一 checkpoint 反复冻结-恢复 3 次后 ERROR」新路径无对照测试，GS/AI-2 系列均未覆盖；ERROR 后 worker 回报 failed 是确定性失败语义（正确），但恢复阶梯（S-12）在该场景的轮次消耗行为未验证。
- 建议：补 AgentSessionNetworkFreezeTest 对照用例（冻结计次超限→error 帧→ERROR 终态）+ 择机真实验证；非缺陷，属覆盖缺口。

### N-7｜助理跨账号派活审批链：REST 派发面与工具派发面语义不一致（低优先级，外部确认项）

参照：后端 `40b1ad32e1`（2026-12-09，feat(agent_principal): 助理跨账号派活按目标名单准入并由目标一侧的人审批）+ `fb60ad7729`（机器人发起的工具调用按派活人解析审批人）。

- 后端工具面（send_todo）：跨账号改为挂起审批（目标一侧的人审批，审批人经 child_session_id/child_run_id 反查派活人）；`dispatch_todo_task` 生成 `child_session_id/child_run_id`（client_task_tools.py:1693-1694）。
- Java SDK 已对齐部分✅：`d50854c` todo 在平台下发 child 标识下执行（AgentSessionTaskHandler.java:193-224）。
- 未对齐/待确认部分：SDK `dispatchTodo` 走的 REST `create_client_todo`（agent_principal_client.py:256-283）以 `source_principal_type=user` 调 `dispatch_todo_task`——该路径同样生成 child 标识，但**跨账号审批挂起分支只对 assistant 来源开放**（`approval_required and source_principal.kind != assistant → PermissionError`，client_task_tools.py:1609-1611）；REST 人类来源跨账号派活直接 403。此外「跨账号 todo → 挂起审批 → Java worker 执行」全链路无真实验收。
- 建议：登记外部确认项问后端——①REST 派发面是否补齐审批挂起（或维持 403 为终态口径）；②跨账号审批链执行端验收是否需要 Java worker 参与。SDK 侧暂零改动。

### N-8｜Electron tasks.recent 偏移量分页未翻页（Electron 侧欠账，知会项）

- 后端 `4dd19feebd`（SC 阶段 3）把 tasks.recent 改 offset/limit/total 分页；Java 已改翻页消费✅（SC-C 附带变更）。
- Electron `_onTasksRecent`（client-collab.js:1881-1888）仍单页消费、`fetchRecentTasks` 只传 limit（:635）——**>20 条未终态任务会漏**。
- 定性：Electron 侧缺陷，非 Java 问题；跨 SDK 对齐时应知会桌面团队。
- **2026-12-12 关闭**：Electron `5628bb3f` 已改为「最近任务未拉完时按偏移量续拉」，两端一致，知会项撤销。

### 2026-12-12 复核新增漂移（对照后端 `8006605956` / Electron `5628bb3f`，均已于同日实施收口）

| 编号 | 差距 | 来源 | SDK 处置 |
|------|------|------|----------|
| N-9 | 重连通知补投只消费一页：后端 `notification.recent` 按 `created_at ASC` 最旧优先分页，离线通知超过一页时最新投递被漏掉 | 后端 `8006605956`（`unread_only` 过滤）/ Electron `5628bb3f`（跟随游标翻页） | `fetchRecentNotifications` 请求补 `unread_only=true`（旧后端按必填字段校验、忽略未知字段）；`notification.recent` 响应 `next_cursor` 非空且相对本次请求游标前进时自动续拉，游标停滞即停止；单次补投最多串接 20 页（约 1000 条），超限停止并告警。后续补强（请求补 `unacked_only=true`，见 §6 2026-12-12（同日三））；**unacked_only 真实验收已于 2026-12-13 收口（AtEN9UnackedRealV2 harness，已 ack 通知未补投 seen=0，报告 acceptance-taiyiflowJavaSdk-ate-n9u-real-platform.prompt.md）** |
| N-10 | 恢复通知回执在 WS 掉线时静默丢失，但本地仍登记为已回执，检查点被搁置到下次重启 | 后端 `a203a4222e` 新增 `POST /run/checkpoints/{checkpoint_id}/resume-notification-ack` / Electron `d9857101` | `sendResumeNotificationAck` 改为 REST 优先、WS 帧 `agent_loop.resume_notification_ack` 兜底，**仅当任一通道确认送达才抑制平台重投**；`ignored_*` 类回执移到执行线程，避免阻塞 REST 调用卡住 WS 监听线程 |
| N-11 | cancelled 终态确认只依赖协同 WS（D-AI4-CANCEL 遗留），WS 未连接即进入 `REPORT_UNKNOWN` 等重连补传 | 后端 `a203a4222e` 新增 `POST /agents/client/collaborations/{task_id}/feedback`（与 WS 校验同源、允许 cancelled、路径在 tyac- 白名单内） | `PlatformTaskReporter.cancelled` 改为 REST 反馈优先、WS `task.status` 兜底；反馈接口不可用（非 2xx 或连接失败）或受理后快照未变 cancelled（后端对归属/目标终端不匹配静默丢弃但仍答 accepted）时回落 WS；执行终端 `client_id/device_id` 由 `DigitalWorker.start()` 解析后接线 |

- **N-9 为何不改走 REST**：后端本轮未提供「按终端拉取未读通知」的 REST 接口，Electron 自身仍走 WS `notification.fetch_recent`；既有 REST `GET /client/notifications/recent` 不在 tyac- 白名单内，且语义为用户级、最新优先，与终端补投不同源。
- ~~**未做**：两项新 REST 接口在 tyac- 凭证形态下的真实平台可达性尚未验收（白名单命中为读代码推断）。~~ **已于 2026-12-12 真实验收收口（N911TyacReal harness，pass=11 fail=0）**：preflight P-5/P-6 白名单探针证 N-10 `resume-notification-ack` 与 N-11 `collaborations/feedback` 两路径 tyac- 直连放行（业务拒绝/404 而非白名单文案）、P-7 反证 DENIED 端点仍 403+白名单文案（白名单确在生效）；harness N9-1~3 证补投翻页 60/60（>50 单页上限）、N11-1~5 证 todo 派发→执行中取消→平台终态 cancelled→cancel_request_id 经 REST 反馈持久化、N10-1 证 tyac- REST 回执路径放行。详见 §6 2026-12-12（同日四）。
- **观察项（未处置，待定）**：worker 不标记通知已读（已读状态跨终端共享，代人类标记会隐藏桌面端通知），未读集合只增不减；未读超过单次补投上限（约 1000 条）后最新的通知在重连时不会被重放。
- 验证：collaboration 模块新增单测 6 项、worker 新增 7 项（含 WS 回落、连接级失败回落、受理未流转、两通道皆丢不抑制重投、翻页上限、异步回执不阻塞监听线程等反证），全仓 1293 tests BUILD SUCCESS（0 失败 / 0 错误 / 1 跳过）。

## 3. 已核实无需再做的项（避免误判，负面清单）

| 项 | 原记载 | 核实结果 |
|----|--------|----------|
| Electron M2 安全同步「待桌面团队排期」 | cross-sdk-security-alignment 提案状态行 | **已过时**：security.js 中 find/gfind -exec/-execdir/-ok/-okdir、git -c/--config-env 注入键守卫均已落地（security.js:893/917 等）。提案状态行应更新为 Electron 已实施 |
| 图像理解选模 + 被拒回退 | Electron `e24ac53a`（12-06） | Java `cf9409f` 已同步实施✅（MediaUnderstandingPlugin：multimodal_supported 门控、model_key_not_allowed/model_not_found/provider_unavailable 被拒去 model 重提一次） |
| child_session_id/child_run_id 执行 | 后端 fb60ad7729/40b1ad32e1 | Java `d50854c` 已跟✅（todo 分支消费 child 标识，见 N-7 已对齐部分） |
| skill_fetch AUTO 免审查 | Electron `94359827`（12-06） | Java PermissionGate 显式声明不搬 skill review policy（PermissionGate.java 注释）、PermissionPolicy.AUTO 全放行 + skill_fetch 在 READONLY 白名单，语义等价✅ |
| schedule WS 回报 duration_ms | 后端 `0001089c63`（12-08） | Java `a4b27f3` 已落地✅（AGENTS.md 已登记） |
| 终态通知剥 think | 后端 `1add3c96c1` + Electron `218f98da` | Java D-RESULT-THINK 已先行落地✅（AGENTS.md PN-D 段登记） |
| gap-remediation（R1–R4）、ai2-attach-redispatch 提案、SC 系列、PN-D2/R-8、AL-4、TS 系列 | 各计划 | 均已闭环，无残留 |

## 4. 建议处理顺序（**已按 D1–D4 定案更新**，供立项参考，非承诺）

1. **P0：XD-A（N-1a/b/c 三子项一批）+ XD-B1 取证 → XD-B2 修复（N-2）**——功能性缺陷，影响产物追踪完整性与网关下长稳运行；改动面 plugins/shell + workspace（XD-A）、worker/auth + core RestClient 判定口径（XD-B）；结构见 §5.1。
2. **P1：N-3（握手补 device-name）+ N-4（D2=B：文档边界声明 + read_sync 显式 case 去重日志，见 §5.2）**——小改动面；~~N-5 ack 口径先定案~~ **N-5 已定案 D3=B 保留 ack，仅剩 SC 计划口径备注登记，零代码改动**。
3. ~~**P1：执行 PN-C actor 转发真实验收**（§1-1）——P 系列最后一项悬空验收~~ **已于 2026-12-12 独立收口（28/28 PASS × 2 轮）**；C-6b 已于 2026-12-12 核查并答复，**并于 2026-12-12 三轮真实验收收口（28/28 PASS），C-6b 关闭**（验收报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`）。
4. **P2：N-6 补对照测试；N-7 按 D4=A 登记 C-6a/b 两问（见 §5.4）；N-8 知会桌面团队。**
5. **文档卫生一批**：GS 计划 §8.4 回填、roadmap §9.9 逐项核对回填、M2 提案状态行更新、SC 计划补 N-5 口径备注、本报告登记进 AGENTS.md 计划文档清单（已完成）。

## 5. 决策点（**已于 2026-12-10 经用户确认定案：D1=A / D2=B / D3=B / D4=A**）

| # | 决策 | 选项 | 定案 |
|---|------|------|------|
| D1 | N-1/N-2 是否合并为一个「执行面对齐」实施计划，还是分别挂 S 系列增补 / 新立项 | A 新立一个小系列（XD-A shell 扫描 / XD-B 网关换牌）；B 分别增补进 S 系列与 GS 系列 | **A**（两者与既有系列主题不同源，独立编号便于验收追踪；细化见 §5.1） |
| D2 | N-4 走实现还是文档边界声明 | A 补 read_sync 观察 + reminder_action 入口；B 仅文档声明不实现 | **B**（数字人无提醒 snooze 交互需求；附最低实现要求，见 §5.2） |
| D3 | N-5 ack 口径 | A 跟随 Electron 移除 ack；B 保留并登记口径差异 | **B**（定案前补充取证推翻「时点语义不一致」前提，问题自答，见 §5.3 与 N-5 更正） |
| D4 | N-7 是否登记外部确认项 | A 登记（C-6）；B 不登记 | **A**（问题清单收窄为 C-6a/b 两问，见 §5.4） |

### 5.1 D1=A 细化：XD 系列结构（**实施计划已立项：`plan-taiyiflowJavaSdk-xd-execution-alignment.prompt.md`，2026-12-10，未实施**）

| 阶段 | 内容 | 前置 |
|------|------|------|
| XD-A | N-1a/b/c 三子项一批：前台扫描去归属过滤（后台保留）、目录级 fileOperations 声明展开（镜像 Electron 上限 1000）、`WorkspaceAudit.IGNORED_DIRECTORIES` 补 third_party、工具 schema 文案同步（必须声明目标文件 + 内联代码写文件示例 + 构建目录声明示例） | 无，可直接实施 |
| XD-B1 | N-2 取证：本机融合网关 + 过期 persistentToken 复现 302 形态，确认 JDK HttpClient（默认不跟随重定向）实际抛出的状态码/异常形态 | 环境 |
| XD-B2 | 按取证结果修复：判定口径镜像 Electron `isAuthExpiredResponse`（302 目标跳出 API 前缀才算失效，API 内正常重定向不算），换牌复用 `WorkerAuth.refreshAfterUnauthorized` 既有并发去重，重试一次 | XD-B1 |

**必须写进 XD 计划的边界**：换牌只对 persistentToken 形态有意义；apiKey/JWT 形态无牌可换，302 应转成明确的「凭证失效」错误而非静默解析失败——这是 Java 侧比 Electron 多出的分支（Electron 只有持久令牌一种用户形态）。

### 5.2 D2=B 细化：最低实现要求（镜像 CLI-tunnel 事件族既有处理模式）

1. `docs/collaboration.md` 显式登记「Java worker 声明 notification.v1 但不实现 reminder_action 发送与 read_sync 消费」；
2. `CollaborationPlugin` 把 `notification.read_sync` 从 default 分支挪到显式 case，用 `observedCliTunnelEvents` 同款「首次 info、后续 debug」去重日志——**消除静默丢弃**（N-4「不允许维持现状」的最低要求）；
3. 若将来多端已读同步成为数字人需求（如 worker 需知道通知已被人类读过再停止催办），再升 A。

改动面约 20 行 + 文档一段，并入 P1 批次。

### 5.3 D3=B 取证依据（推翻原「先问后端」建议）

定案前沿后端链路逐行核实：

```
router.py:353-357   WS 下发成功 → mark_dispatched 回调
crud.py:1167-1168   仅 pending 时推进 → running + started_at（行级锁，终态/已 running 不回退）
service.py:3276     后续 task.ack → 也映射 running（幂等，无副作用）
```

关键事实：**后端在 WS 下发成功瞬间就已把 run record 从 pending 推到 running 并写 started_at**（`update_run_record_dispatched`，注释原话「避免执行历史长期停留'准备'」）。因此：

1. Electron 移除 ack 并没有推迟 running 时点——其记录同样在下发时刻被后端置 running。原 N-5「两端 running 时点语义不一致」表述**经取证不成立**，两端实际时点一致，差异只剩 Java 多发一帧幂等冗余的 ack（N-5 已同步更正）；
2. Java 的 ack 经 SC-E `task_id=run_record_id` 占位已通过 `validate_client_event`，S-7 双凭证真实验收（D-1 PASS × 2 轮）覆盖此链路，功能正确且有真实验收背书；
3. 移除 ack 需动 `handleScheduleTaskDispatch` + 4 处协议对照单测 + 重跑 schedule 验收，收益为零。

定案动作：保留 ack；SC 计划登记口径备注「Java 保留下发 ack，后端幂等映射 running，与 Electron 移除 ack 后最终状态一致」；原「先问后端 ack 是否被消费依赖」一问已自答——被消费，但幂等无害。

### 5.4 D4=A 细化：C-6 收窄为两问

补充取证：REST `create_client_todo` sender 恒为人类默认主体，跨账号且目标配置 `require_owner_approval` 时直接 `PermissionError → 403`（client_task_tools.py:1609-1611）；通知面同口径（notifications.py:566-568 `create_principal_notice` 跨账号需审批直接 PermissionError）。与 C-2 已定案设计原则同构：**账号凭证 REST 面做授权动作，要么有权要么 403，不进入挂起审批流；挂起审批是 agent 工具面（send_todo SUSPEND）专属**。SDK `dispatchTodo` 的 403 detail 透传语义已正确。

| 问 | 内容 | 预期 |
|----|------|------|
| C-6a | REST 派发面跨账号 403 是否为终态口径（不补挂起审批）？ | **已确认（2026-12-12 用户确认）：是，终态口径，设计原则，不补挂起审批。** 账号凭证的 REST 接口要么有权直接成功，要么返回 403，不进入挂起审批；挂起审批只在工具面的 `send_todo` 中发生。后端取证：`create_client_todo` 把发起人固定为人类桌面默认主体并把 `PermissionError` 转成 403（`agent_principal_client.py:257`、`:284`）；`dispatch_todo_task` 在需要审批且发起人不是助理时直接抛出「跨账号待办需要目标账号审批。」（`client_task_tools.py:1610-1612`），挂起审批分支（同文件 `:1647` 起）只有工具面走得到；通知面同口径（`notifications.py:569`）。SDK 侧的注释文案对齐已实施并提交（`e05db9f`，见表后说明） | 已关闭 |
| C-6b | 「助理跨账号 send_todo → 目标侧人审批 → Java worker 在 child 标识下执行」全链路是否需要 Java worker 参与真实验收？审批人反查（fb60ad7729）依赖 child_session_id/child_run_id，Java `d50854c` 已消费，但审批通过后派发落到 Java worker 的路径未验过 | **已关闭（2026-12-12 三轮真实验收收口 28/28 PASS）**：需要 Java worker 参与，范围是表后说明列出的三处，**已全部真实验收通过**——Round A（7 项）child 标识执行 + 派活人反查闭环、Round B（9 项）assistant 源 send_todo 跨账号挂起→审批→服务端恢复双 worker 终态、Round C（5 项）目标离线 fail_if_offline 入口拒绝无孤儿任务。验收报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`，已登记 AGENTS.md；SDK 主代码零改动零缺陷 | 已关闭 |

> **2026-12-12 C-6a 确认后的 SDK 后续（已实施并提交 `e05db9f`）**：`taiyiflow-sdk-core` 的 `PrincipalClient.java`（派发待办、发通知两处 javadoc）原先把 403 写成「cross-account approval pending」，容易被读成「审批中、可以等待」。已改为终态表述：账号凭证的 REST 接口要么有权直接成功，要么返回 403，不进入挂起审批；挂起审批只在工具面的 `send_todo`（助理来源）中发生。派发待办的 403 列出了跨账号派给助理、联系人名单拒绝、跨账号需目标侧人审批、任务类型不接受、主体被停用。只改注释，SDK 没有自己生成的 403 用户可见文案（后端说明原样透传），行为不变。

> **2026-12-12 C-6b 核查结论（后端代码核查；**已于 2026-12-12 三轮真实验收收口 28/28 PASS，C-6b 关闭**）**：需要 Java worker 参与一轮真实验收，理由与原登记不同。验收计划见 `plan-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`（三轮断言矩阵）+ `plan-taiyiflowJavaSdk-c6b-approval-chain-execution.prompt.md`（执行方案），验收报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`，已登记 AGENTS.md；三轮全部收口（Round A 7 项 + Round B 9 项 + Round C 5 项 = 28/28 PASS），SDK 主代码零改动零缺陷。
> - **「审批通过后派发落到 Java worker」没有单独风险**：审批通过后的下发全部在服务端完成（`approval.py:176` 的 `_dispatch_approved_plan` → `client_task_tools.py:1511` 的 `dispatch_approved_todo` → `dispatch_todo_task`），最后调用与直接派发相同的 `create_and_dispatch_task`（`services/client/service.py:1163`）。该函数按目标主体找连接下发，不区分终端类型，下发内容也相同；PN-C 真实验收已在 Java worker 上把它跑通。挂起、审批通过后下发、下发失败三种情况都有后端单测（`test_client_task_tools.py:1223`、`test_agent_loop_approval.py:414`、`:446`）。
> - **Java `d50854c` 在 child 标识下执行属实**：`AgentSessionTaskHandler.java:193` 把 `child_session_id` 作为会话，`:228` 把 `child_run_id` 作为本次运行号，有单测。
> - **原登记需要更正的一点**：「审批人反查（fb60ad7729）依赖 child 标识」指的是机器人之后自己发起的工具调用（`tool_results.py:696` 按 child 会话号或运行号找派活人）；审批「派活」本身用的是目标主体一侧的审批人，不依赖 child 标识。
> - **只有 Java worker 介入才能验到的三处**：
>   1. child 标识下的执行与派活人反查在真实环境闭环。PN-C 报告没有断言 child 会话号和运行号；反查失败时审批人会回落成部门负责人，不报错。
>   2. 发起派活的助理运行在 Java worker 上时，运行因工具挂起而暂停，审批通过后由服务端恢复。PN-C 的发起方是网页对话，这种组合没有验过。
>   3. 审批通过那一刻的重新校验：目标离线且要求在线才投递，或目标从未接入时，结果是「审批已通过，但待办派发失败」（`approval.py:219`），目前只有单测。

> **2026-12-11 责任口径登记（用户确认）**：后端议题的对外确认统一由用户本人与后端团队推进，SDK 侧不再代为发起确认，仅在答复到达后回填文档与实施。当前归口用户确认的清单：①C-6b 真实验收的安排（本表；2026-12-12 已核查并答复，**已于 2026-12-12 三轮真实验收收口 28/28 PASS，C-6b 关闭**——验收报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`，已登记 AGENTS.md。C-6a 已于 2026-12-12 确认为终态口径）；②C-2 tyac- 白名单最终排期（PN 计划 §6，倾向维持不扩展已登记）；③REST 通知面 `ClientNoticeCreate` payload 扩展（PN-D2/R-8 遗留，~~待产品决策~~ 2026-12-12 确认不扩展，已关闭）；④SC 派发重放（无 presence 时事件丢失→failed，2026-12-12 已立项，见本表 1-4）；⑤N-8 Electron tasks.recent 未翻页（知会桌面团队）。

## 6. 变更记录

- 2026-12-12（同日四）：**N-9/N-10/N-11 两项新 REST 接口 tyac- 真实可达性验收收口**（N911TyacReal harness，本机融合网关 :7860 直连，pass=11 fail=0）：①preflight 白名单探针 P-5/P-6 证 N-10 `POST /api/v1/run/checkpoints/{id}/resume-notification-ack` 与 N-11 `POST /api/v1/agents/client/collaborations/{id}/feedback` 两路径 tyac- 凭证直连**放行**（分别返回业务 403「当前终端无权确认该恢复通知」/ 404「协同任务不存在」，均非白名单文案），P-7 反证 DENIED 端点 `GET /api/v1/run/tool-calls/{run}/{call}` 仍 403+白名单文案「接入凭证仅可用于执行协同任务，无权调用该接口」（证明白名单确在生效而非全放行）——原「白名单命中为读代码推断」升级为真实取证；②harness N9-1~3 证重连补投翻页：离线投递 60 条 notice，worker 重连补投实收 60/60（>50 单页上限，证明 `unread_only` + `next_cursor` 游标续拉生效、未停在单页）；③N11-1~5 证 cancelled 终态 REST 反馈：账号侧派发 todo → worker 收 task.dispatch 执行中 → 账号侧取消（request_id 幂等锚点）→ 平台终态 **cancelled**（执行中取消成功，非已完成幂等）→ `cancel_request_id` 经 REST 反馈正确持久化匹配；④N10-1 证 tyac- REST 回执路径放行（bogus checkpoint 业务 403 而非白名单拦截）。N-10b 真实 checkpoint 回执落库、N-11 cancelled 执行中取消的完整链路分别由 GS/TS 与 SC-E 验收背书，本轮聚焦 tyac- 路径可达性增量。harness 为临时夹具不随 SDK 发布；环境已清理（临时主体停用删除、凭证沿用 R-6 重置口径）。
- 2026-12-12（同日三）：**N-9 后续补强——重连补投只拉未回执**（后端 `522a57cf6d`、Java `8ab0c75`、Python `1bb3115`，均未推送）：核查发现数字人处理通知后只回执、不标记已读（`markNotificationRead` 仅测试调用），而 `unread_only` 按已读状态过滤，已处理的通知在每次重连时被重复补投，积压超过 20 页时最新的通知取不到。后端 `notification.fetch_recent` 新增可选 `unacked_only`（与 `unread_only` 同时为 true 时取交集，非布尔值返回 `invalid_envelope`）；SDK 请求补 `unacked_only=true` 并保留 `unread_only=true` 兼容旧后端（沿用「旧后端忽略未知字段」的口径，本次未重新验证）。验证：后端三个相关测试文件 169 项、SDK `CollaborationProtocolTest` 57 项通过；~~SDK 全仓回归未完成（首次运行时 browser 模块测试编译报找不到 `BrowserRuntime`，该模块本次未改动，随后单独编译通过，原因未查明）~~ **2026-12-12 复核更正：全仓回归已完成，1309 tests BUILD SUCCESS（0 失败 / 0 错误 / 1 跳过），browser 模块编译报错为一次性偶发、已消失**；真实平台验收未执行（tyac- 直连验证 `unacked_only` 在真实后端生效，待环境就绪后补验）。**已于 2026-12-13 真实验收收口（AtEN9UnackedRealV2 harness，N9u2-1/N9u2-2 全过——worker 离线时投递 3 条通知→上线补投收到 3/3→ack→断连→重连→已 ack 通知未补投 seen=0，unacked_only 过滤生效；报告 acceptance-taiyiflowJavaSdk-ate-n9u-real-platform.prompt.md）**。Electron 收到通知即回执、按已读过虑即为正确口径，无需跟进。
- 2026-12-12（同日二）：**REST 令牌口径补强**（用户明确：REST 接口都要令牌或会话令牌，用户会话令牌失效须用持久化令牌重新获取）——核查发现 N-10/N-11 两处不满足并已修正：①恢复回执的 REST 调用原由协同插件自带 HTTP 客户端发送、401 直接回落 WS 不换牌，改为 `CollaborationPlugin.restPoster` 接入 worker 的 `WorkerRestClient`（401 先用持久化令牌换取会话令牌再重试）；②cancelled 的 REST 反馈原把 401 当作接口不可用回落 WS，改为 401 交给 `executeWithRetry` 换牌重试，换牌后仍 401 则抛出进入 `REPORT_UNKNOWN`。worker 其余 REST 调用经核查均已走 `WorkerRestClient`/`executeWithRetry`。口径写入 AGENTS.md 约束 11 与 docs/digital-worker.md。新增单测 4 项（协同 2 + worker 2），全仓 1297 tests BUILD SUCCESS；core 既有测试 `AgentSessionToolSuspendTest.readyCheckpointEventSupersedesSeenFlagAndCloseCompletesDone` 存在与本批无关的时序偶发失败（全量运行 6 次失败 4 次，单独运行通过）——**已于同日修复**：根因是该测试把 ready 检查点排在 waiting 检查点之后经同一流下发，而 waiting 冻结当场关闭流传输，ready 事件与读流线程竞争、多数情况下读不到（生产中 ready 检查点来自后续 resume/attach 的新流，非产品缺陷）；测试改为冻结后直接经 `RunContext.update` 投递 ready 事件，验证点不变；同文件相邻测试 `waitingCheckpointThenResolvedIdsWithoutReadyEventLandsWaitingOnClose` 存在同性质窗口（流上排在 waiting 检查点之后的 resolving `tool_call_status` 读不到时空过、只读到 waiting 一个时误失败），一并改为冻结后直接投递并补「waiting 状态确实写入挂起调用」断言；两个测试均只改测试、未加等待或跳过，该测试类各 10 轮、core 全量各 3 轮、全仓回归均通过。
- 2026-12-12：**复核新增漂移 N-9～N-11 并于同日实施收口**（对照后端 `8006605956` / Electron `5628bb3f`，见 §2 末表）——重连通知补投补 `unread_only` + 游标翻页、恢复通知回执 REST 优先且送达后才抑制重投、cancelled 终态确认 REST 反馈优先；全仓 1293 tests BUILD SUCCESS；两项新 REST 接口的 tyac- 真实可达性未验收。§1-4 派发重放回填为后端已实施（SDK 零改动，真实验收待执行）；N-8 随 Electron `5628bb3f` 关闭。
- 2026-12-10：立项。完成 36 份计划/报告/提案盘点 + 两仓代码逐项比对；登记计划内遗留 7 项（§1）、新发现漂移 8 项（§2 N-1～N-8）、负面清单 7 项（§3）；决策点 D1–D4 待定案。本报告为审查报告，未改动任何代码。
- 2026-12-10（同日二）：XD 系列实施计划立项（`plan-taiyiflowJavaSdk-xd-execution-alignment.prompt.md`），§5.1 标注指向；N-1/N-2 进入实施轨道（计划未实施）。
- 2026-12-10（同日三）：XD-A/XD-B1/XD-B2 SDK 侧实施收口——N-1 标注闭环（XD-A，38/38 + 161 tests）；N-2 标注闭环并**定性更正**（XD-B1 取证：本机网关无 302 形态、Accept 协商决定失效形态、主链路既有 401 换牌已覆盖；XD-B2 方向 A 用户定案：RestClient 登录页防御判定转 401，WorkerAuth 零改动，7/7 + 15/15 + 全仓 BUILD SUCCESS）；302+Location 判定不实施待生产网关取证；剩 XD-C 真实验收（XD-1~6，XD-4/5 口径按取证修订）。详见 XD 计划 §7.1–7.3。
- 2026-12-11：**XD-C 真实验收收口，N-1/N-2 全链路闭环**——chat 驱动 7/7 × 2 轮 + worker 驱动 8/8 × 2 轮 + 全仓 1195 tests BUILD SUCCESS，SDK 零改动零缺陷；XW-5 口径两面拆分（REST fail-fast + worker 有界失败）；非阻塞观察项 OBS-XD-2 登记于验收报告。见 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md 与 XD 计划 §7.5。
- 2026-12-11（同日）：**OBS-XD-2 增强实施收口**——CollaborationPlugin 新增 `onConnectionError` 脱敏摘要回调（仅异常类名 + HTTP 状态码，不含原始消息/凭证），DigitalWorker 启动窗口捕获并在 readyLatch 超时文案附加凭证语义（无连接错误时保持原文案）；新增单测 7 项含反证，全仓 `./mvnw test` BUILD SUCCESS 零失败。实施记录见 XD 计划 §7.6。
- 2026-12-11（同日三）：**P1 批次 N-3 + N-4 实施收口**——N-3 协同 WS 握手补 `device-name`（主机名，后端截断 64 字符；CollaborationPlugin `deviceName()` setter + buildWebSocketUrl query + DigitalWorker Builder/默认主机名 + worker.yml `identity.device-name` 配置链路）；N-4（D2=B）`notification.read_sync` 从 default 静默丢弃改为显式 case + 首次 INFO/后续 DEBUG 去重日志，docs/collaboration.md 登记 reminder_action/read_sync 边界声明；新增单测 5 项（ProtocolTest 3 + LoaderTest 2），全仓 `./mvnw test` BUILD SUCCESS 零失败。
- 2026-12-10（同日）：**D1–D4 经用户确认定案 A/B/B/A**，§5 回填定案与细化（§5.1 XD 系列结构含 apiKey/JWT 无牌可换边界、§5.2 D2=B 最低实现要求、§5.3 D3 取证依据、§5.4 C-6a/b 两问）；**N-5 表述更正**——定案前补充取证（router.py:353-357 / crud.py:1167-1168 / service.py:3276）证明后端在 WS 下发成功瞬间即置 running，初稿「两端 running 时点语义不一致」不成立，N-5 降级为冗余帧差异、D3=B 保留 ack 零代码改动；§4 处理顺序按定案同步更新。AGENTS.md 摘要行同步。本报告仍为审查报告，未改动任何代码；XD 系列实施另行立项。
- 2026-12-13（文档卫生修正）：§1 表遗留项全部收口——1-3 C-2 维持不扩展为终态口径（用户确认）、1-4 SC 派发重放后端侧真实验收已由后端团队完成（SDK 零改动无验收行为，用户确认归口关闭）、1-5 roadmap §9.9 核实 U/V/W/Z 已在 2026-12-11 回填且 S/T/X/Y 保留为外部项表后总结已明确（无需再改）、1-6 GS §8.4 核实已在 2026-12-11 回填收口（无需再改）、1-7 观察项维持登记不关闭（未复现无需强制关闭记录）。N 系列报告 §8 遗留表三行同步划线关闭。AGENTS.md 摘要行同步。