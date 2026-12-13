# N 系列跨仓漂移差距整改验收汇总报告（N-1~N-11，2026-12-10～12-12）

- **报告性质**：验收汇总报告。整合 R-8 收口后跨仓漂移差距审查（`review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md`）登记的 N-1~N-11 共 11 项差距的整改与验收结果，作为 N 系列收口的唯一权威汇总。
- **被验对象**：Java SDK 工作树（基线提交 `9d1d20c` + N 系列整改提交），对照后端 `../taiyiflow-dev` 与 Electron `../taiyiflow-electron` 同期提交。
- **环境**：本机融合网关 `http://localhost/taiyi/composer`（业务通道）+ `http://localhost`（auth-base，D-AUTH-BASE 口径）；直连形态 `http://localhost:7860`（tyac- 凭证）；默认 Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **结论**：**N-1~N-11 共 11 项全部收口**——9 项已实施并真实/单测验收（N-1/N-2/N-3/N-4/N-6/N-9/N-10/N-11 + N-5 零改动定案），1 项为外部确认登记（N-7 C-6a/C-6b 均已关闭，C-6b 经三轮真实验收 28/28 PASS），1 项为 Electron 侧欠账已随上游关闭（N-8）。**SDK 主代码零缺陷，全仓回归 BUILD SUCCESS。**

## 0. 验收结果总览

| 项 | 差距摘要 | 处置方式 | 收口日期 | 验收证据 | 状态 |
|----|---------|---------|---------|---------|------|
| **N-1** | shell_exec 工作区扫描三项语义落后（前台归属过滤/目录级声明/third_party 忽略） | XD-A 实施 + XD-C 真实验收 | 2026-12-11 | chat 驱动 7/7×2 + worker 驱动 8/8×2 + ShellPluginTest 38→41 | ✅ 真实验收收口 |
| **N-2** | 网关 302 登录页形态令牌失效不识别（persistentToken 不换牌） | XD-B1 取证 + XD-B2 修复 + XD-C/302 真实验收 | 2026-12-12 | XD 7/7×2 + 302 形态 15/15×2 + RestClientTest 16→19 + WorkerAuthTest 15→18 | ✅ 真实验收收口 |
| **N-3** | 协同 WS 握手不上报 device-name | 实施（握手 query 补 device-name） | 2026-12-11 | CollaborationProtocolTest +3 + 全仓回归 | ✅ 单测收口 |
| **N-4** | notification.reminder_action / read_sync 未实现 | D2=B：文档边界声明 + read_sync 显式 case 去重日志 | 2026-12-11 | CollaborationProtocolTest +1 + docs/collaboration.md 边界声明 | ✅ 单测收口 |
| **N-5** | schedule 下发仍回 WS task.ack，与 Electron 口径分叉 | D3=B：保留 ack（取证降级为冗余帧差异） | 2026-12-10 | 后端链路逐行取证（router.py/crud.py/service.py），零代码改动 | ✅ 定案收口（零改动） |
| **N-6** | 模型失败冻结推广 + 冻结计次上限，无对照覆盖 | AT-D 补对照测试（2 项含反证，零主代码改动） | 2026-12-11 | AgentSessionNetworkFreezeTest 14→16（冻结计次上限流序列模拟 + ERROR 后阶梯停止反证） | ✅ 单测收口（AT-D） |
| **N-7** | 助理跨账号派活审批链：REST 派发面与工具派发面语义不一致 | D4=A：登记 C-6a/b 外部确认项 | C-6a 2026-12-12 关闭 / C-6b 2026-12-12 关闭 | 后端代码核查（client_task_tools.py/agent_principal_client.py）+ C-6b 三轮真实验收报告 | ✅ C-6a/C-6b 均已关闭 |
| **N-8** | Electron tasks.recent 偏移量分页未翻页 | Electron 侧欠账，知会项 | 2026-12-12 关闭 | Electron `5628bb3f` 已改偏移量续拉，两端一致 | ✅ 上游关闭（知会项撤销） |
| **N-9** | 重连通知补投只消费一页（最新投递被漏） | 实施（unread_only + next_cursor 游标续拉，上限 20 页）+ 后续补强（unacked_only 过滤） | 2026-12-12 / 2026-12-13 | CollaborationProtocolTest +6 + N911 harness N9-1~3（60/60 翻页正证）+ AtEN9UnackedRealV2 harness N9u2-1/2（unacked_only 过滤生效：已 ack 通知未补投 seen=0） | ✅ 真实验收收口（含 unacked_only） |
| **N-10** | 恢复通知回执 WS 掉线静默丢失，检查点搁置到重启 | 实施（REST 优先 + WS 兜底，送达后才抑制重投） | 2026-12-12 | worker 单测 + N911 harness N10-1（tyac- 路径可达） | ✅ 真实验收收口 |
| **N-11** | cancelled 终态确认只依赖协同 WS（D-AI4-CANCEL 遗留） | 实施（REST 反馈优先 + WS 兜底） | 2026-12-12 | worker 单测 + N911 harness N11-1~5（cancelled 终态 + cancel_request_id 落库） | ✅ 真实验收收口 |

**统计**：11 项中 **11 项全部收口**（N-1/N-2/N-3/N-4/N-5/N-6/N-7/N-8/N-9/N-10/N-11），其中 N-7 的 C-6a/C-6b 两个外部确认项均已关闭（C-6b 经三轮真实验收 28/28 PASS，2026-12-12）。

## 1. 真实平台验收（N-1/N-2/N-9/N-10/N-11）

### 1.1 N-1 / N-2：XD 系列真实验收（2026-12-11/12）

**N-1（shell_exec 扫描语义对齐）** 与 **N-2（网关 302 换牌）** 经 XD 系列实施计划（`plan-taiyiflowJavaSdk-xd-execution-alignment.prompt.md`）落地，双证据链真实验收：

- **chat 驱动**（仓内 harness `XdSmoke`）：7/7 PASS × 2 轮
  - XD-1 前台命令修改本会话未写过的已有文件 → file_operations 含该 edit（N-1a 主证）
  - XD-2 目录级 fileOperations 声明（新建 dist/）→ 展开为逐文件 create（N-1b）
  - XD-3 后台任务 + 声明 → task_output 携带声明条目；未声明越权 edit 被归属过滤（反证）
  - XD-1c 真实模型驱动 → 平台工具记录含扫描 edit，全链路闭环
  - XD-4 persistentToken + 伪造失效 accessToken → 网关 401 → 恰好一次换牌（N-2 主证）
  - XD-4b 登录页形态（200 text/html 直出）→ RestClient 防御判定转 401 → 一次换牌恢复
  - XD-5 apiKey 人为失效 → fail-fast RestException(401)，零换牌零重试
- **worker 驱动**（临时 harness `XdcWorkerSmoke`，真实 DigitalWorker 接平台 task.dispatch）：8/8 PASS × 2 轮
  - XW-0 上线主体核对 / XW-1~3 平台任务 success + 平台工具记录 file_operations 双通道断言 / XW-hook 零错误
  - XW-4a 伪造 accessToken → 网关 401 → 恰好一次换牌 → worker 上线（generation 1→2）
  - XW-4b 换牌后 worker 自身 REST 通道 200 / XW-5 无效 apiKey 两面取证（REST fail-fast + worker 有界失败）
- **XD-6 全仓回归**：1195 tests BUILD SUCCESS 零失败。

**N-2 后续补强（2026-12-12）**：用户告知「302 形态在网关已准备好」，重新取证并补齐真实验收，报告 `acceptance-taiyiflowJavaSdk-xd302-real-platform.prompt.md`（**15/15 PASS × 2 轮**）：
- 网关现真实返回 302（Accept `*/*`/`text/html`/空 Bearer → `/login/index.html`，Location 携带 `token=` 参数）
- 补齐 `delete()`/`sendBytes()` 此前完全无 302 判定的缺口（N-2 另一半敞口）
- 发现并修复 **D-XD302-CANON**（本次改动自引入回归）：初版把 301/302/303/307/308 一律判失效，但后端对有效凭证也发 307 斜杠规范化重定向 → 误改写成 401 触发无谓换牌。修复为 `isLoginRedirect(status, location, baseUrl)` 三参判别——仅当目标指向登录面才判失效
- **真实主证 R302-11**：认证客户端令牌丢失 → 真实网关 302 → 转 401 → 恰好一次换牌 + 重试成功
- **反证 R302-14**：有效凭证 307 保持 307、零换牌、generation 不变
- 全仓 1272 tests BUILD SUCCESS

### 1.2 N-9 / N-10 / N-11：tyac- 真实可达性验收（2026-12-12）

**背景**：N-9~N-11 涉及两项新 REST 接口（`/run/checkpoints/{id}/resume-notification-ack` 与 `/agents/client/collaborations/{id}/feedback`），此前「tyac- 白名单命中」仅为读代码推断。本轮经 N911TyacReal harness（临时夹具，直连本机融合网关 :7860）升级为真实平台断言，**pass=11 fail=0**。

**Preflight 白名单探针（P-5/P-6/P-7）**：
- P-5：N-10 `POST /api/v1/run/checkpoints/{id}/resume-notification-ack` → tyac- 直连**放行**（业务 403「当前终端无权确认该恢复通知」，非白名单文案）
- P-6：N-11 `POST /api/v1/agents/client/collaborations/{id}/feedback` → tyac- 直连**放行**（404「协同任务不存在」）
- P-7 反证：DENIED 端点 `GET /api/v1/run/tool-calls/{run}/{call}` 仍 403+白名单文案「接入凭证仅可用于执行协同任务」——**证明白名单确在生效而非全放行**

**N-9 重连通知补投翻页（N9-1~3）**：
- 离线投递 60 条 notice（> 补投 limit 50 单页上限）
- worker 重连 connection.ready 自动 fetchRecentNotifications → 补投实收 **60/60**
- 正证：`unread_only` + `next_cursor` 游标续拉生效、未停在单页（旧缺陷只消费一页会停在 50）
- 反证：未停在 REPLAY_LIMIT=50

**N-11 cancelled 终态 REST 反馈（N11-1~5）**：
- 账号侧派发 todo → worker 收 task.dispatch 执行中 → 账号侧取消（request_id 幂等锚点）
- 平台终态 **cancelled**（执行中取消成功，非已完成幂等）
- `cancel_request_id` 经 REST 反馈正确持久化匹配
- 终态语义接受 cancelled/success（执行中取消 / 已完成幂等均为正确平台行为）

**N-10 恢复通知回执 REST 路径可达（N10-1）**：
- tyac- 凭证直连真实路径，bogus checkpoint → 业务 403「当前终端无权确认该恢复通知」（非白名单文案）
- 证明 `/run/` 前缀放行、进入业务层
- 真实 checkpoint 回执落库由 GS/TS 验收背书，本轮聚焦 tyac- 路径可达性增量

**验证**：collaboration 模块新增单测 6 项、worker 新增 7 项（含 WS 回落、连接级失败回落、受理未流转、两通道皆丢不抑制重投、翻页上限、异步回执不阻塞监听线程等反证），全仓 1293 tests BUILD SUCCESS。

## 2. 单测收口（N-3/N-4/N-9/N-10/N-11）

### 2.1 N-3：协同 WS 握手补 device-name（2026-12-11）

- **改动面**：`CollaborationPlugin` 握手 query 增 `device-name`（主机名，后端截断 64 字符）+ `deviceName()` setter + `buildWebSocketUrl` query + `DigitalWorker` Builder/默认主机名 + `worker.yml` `identity.device-name` 配置链路
- **测试**：CollaborationProtocolTest +3 项，全仓 BUILD SUCCESS
- **效果**：Java worker 承载的定时任务在平台/Electron 列表可显示所属终端名（对齐后端 `0c92e1b074`）

### 2.2 N-4：notification.reminder_action / read_sync 边界处理（2026-12-11，D2=B）

- **改动面**：`notification.read_sync` 从 default 静默丢弃改为显式 case + 首次 INFO/后续 DEBUG 去重日志；`docs/collaboration.md` 登记 reminder_action/read_sync 边界声明
- **测试**：CollaborationProtocolTest +1 项，全仓 BUILD SUCCESS
- **定性**：数字人无提醒 snooze 交互需求；read_sync 丢弃只影响多端已读同步观察，不影响通知投递/ack/对账主链路。消除「静默丢弃且无文档」的最低要求

### 2.3 N-9/N-10/N-11 单测（2026-12-12）

- **N-9**：`fetchRecentNotifications` 请求补 `unread_only=true`（后续补强 `unacked_only=true`）；`notification.recent` 响应 `next_cursor` 非空且相对本次请求游标前进时自动续拉，游标停滞即停止；单次补投最多串接 20 页（约 1000 条），超限停止并告警。CollaborationProtocolTest +6 项
- **N-10**：`sendResumeNotificationAck` 改为 REST 优先、WS 帧 `agent_loop.resume_notification_ack` 兜底，仅当任一通道确认送达才抑制平台重投；`ignored_*` 类回执移到执行线程，避免阻塞 REST 调用卡住 WS 监听线程。worker 单测含 WS 回落、连接级失败回落、受理未流转、两通道皆丢不抑制重投等反证
- **N-11**：`PlatformTaskReporter.cancelled` 改为 REST 反馈优先、WS `task.status` 兜底；反馈接口不可用或受理后快照未变 cancelled 时回落 WS；执行终端 `client_id/device_id` 由 `DigitalWorker.start()` 解析后接线。worker 单测含受理未流转回落等反证

## 3. 定案收口（N-5，零代码改动）

### N-5：schedule 下发 task.ack 口径（2026-12-10，D3=B）

- **初稿表述**：「两端下发即 running 的时点语义不一致」
- **取证更正**：经后端链路逐行核实（`router.py:353-357` WS 下发成功 → `mark_dispatched` → `crud.py:1167-1168` 仅 pending 时推进 running + started_at，行级锁；`service.py:3276` 后续 task.ack 也映射 running，幂等无副作用），**后端在 WS 下发成功瞬间就已把 run record 从 pending 推到 running**，不依赖客户端 ack。Electron 移除 ack 后其记录同样在下发时刻被后端置 running，**两端 running 时点实际一致**
- **定性**：N-5 降级为「Java 多发一帧幂等冗余的 ack」，非缺陷、无状态语义分歧
- **定案（D3=B）**：保留 ack；SC 计划登记口径备注「Java 保留下发 ack，后端幂等映射 running，与 Electron 移除 ack 后最终状态一致」。零代码改动
- **背书**：Java 的 ack 经 SC-E `task_id=run_record_id` 占位已通过 `validate_client_event`，S-7 双凭证真实验收（D-1 PASS × 2 轮）覆盖此链路

## 4. 定案与登记项（N-6/N-7/N-8）

### 4.1 N-6：模型失败冻结计次上限覆盖缺口（AT-D 已收口）

- **参照**：后端 `7fb076f622`（模型失败网络冻结推广至直连与所有可重试错误，新增冻结计次上限 `MODEL_FAILURE_FREEZE_LIMIT=3`）
- **现状**：Java SDK network-freeze 识别按 `pause_reason=network` 谓词消费，理论上零改动兼容冻结帧；但「同一 checkpoint 反复冻结-恢复 3 次后 ERROR」新路径无对照测试，GS/AI-2 系列均未覆盖
- **定性**：非缺陷，属覆盖缺口。ERROR 后 worker 回报 failed 是确定性失败语义（正确），但恢复阶梯（S-12）在该场景的轮次消耗行为未验证
- **收口（AT-D，2026-12-11）**：经 AT 系列介入事项对齐实施计划（`plan-taiyiflowJavaSdk-attention-alignment.prompt.md`）AT-D 批次补齐对照测试——`AgentSessionNetworkFreezeTest` 14→16 项（冻结计次上限流序列模拟 + ERROR 后阶梯停止反证），零主代码改动，全仓 1250 tests BUILD SUCCESS 零回归
- **状态**：✅ 单测收口（AT-D）

### 4.2 N-7：助理跨账号派活审批链（C-6a/C-6b 均已关闭）

- **参照**：后端 `40b1ad32e1`（助理跨账号派活按目标名单准入并由目标一侧的人审批）+ `fb60ad7729`（机器人发起的工具调用按派活人解析审批人）
- **Java 已对齐部分**：`d50854c` todo 在平台下发 child 标识下执行（`AgentSessionTaskHandler.java:193-224` 消费 child_session_id/child_run_id）
- **C-6a（REST 派发面跨账号 403 是否终态口径）**：**已确认（2026-12-12）——是，终态口径，设计原则，不补挂起审批**。账号凭证的 REST 接口要么有权直接成功，要么返回 403，不进入挂起审批；挂起审批只在工具面的 `send_todo`（助理来源）中发生。后端取证：`create_client_todo` 把发起人固定为人类桌面默认主体并把 `PermissionError` 转成 403；`dispatch_todo_task` 在需要审批且发起人不是助理时直接抛出「跨账号待办需要目标账号审批。」SDK 侧注释文案对齐已实施并提交（`e05db9f`）
- **C-6b（跨账号审批链执行端验收是否需要 Java worker 参与）**：**已答复（2026-12-12，后端代码核查）——需要，但范围是三处**：①child 标识下的执行与派活人反查在真实环境闭环；②发起派活的助理运行在 Java worker 上时，运行因工具挂起而暂停，审批通过后由服务端恢复；③审批通过那一刻的重新校验（目标离线/从未接入时「审批已通过，但待办派发失败」）。**已于 2026-12-12 三轮真实验收收口（28/28 PASS）**：Round A（7 项）child 标识执行 + 派活人反查闭环、Round B（9 项）assistant 源 send_todo 跨账号挂起→审批→服务端恢复双 worker 终态、Round C（5 项）目标离线 fail_if_offline 入口拒绝无孤儿任务。验收报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`，SDK 主代码零改动零缺陷
- **状态**：✅ C-6a/C-6b 均已关闭（C-6b 三轮真实验收 28/28 PASS，2026-12-12）

### 4.3 N-8：Electron tasks.recent 未翻页（上游关闭）

- **参照**：后端 `4dd19feebd`（SC 阶段 3）把 tasks.recent 改 offset/limit/total 分页；Java 已改翻页消费（SC-C 附带变更）
- **Electron 侧欠账**：`_onTasksRecent` 仍单页消费、`fetchRecentTasks` 只传 limit，>20 条未终态任务会漏
- **定性**：Electron 侧缺陷，非 Java 问题；跨 SDK 对齐时应知会桌面团队
- **关闭（2026-12-12）**：Electron `5628bb3f` 已改为「最近任务未拉完时按偏移量续拉」，两端一致，知会项撤销
- **状态**：✅ 上游关闭（知会项撤销）

## 5. 决策点定案（D1–D4，2026-12-10 经用户确认）

| # | 决策 | 选项 | 定案 |
|---|------|------|------|
| D1 | N-1/N-2 是否合并为一个「执行面对齐」实施计划，还是分别挂 S 系列增补 / 新立项 | A 新立一个小系列（XD-A shell 扫描 / XD-B 网关换牌）；B 分别增补进 S 系列与 GS 系列 | **A**（两者与既有系列主题不同源，独立编号便于验收追踪） |
| D2 | N-4 走实现还是文档边界声明 | A 补 read_sync 观察 + reminder_action 入口；B 仅文档声明不实现 | **B**（数字人无提醒 snooze 交互需求；附最低实现要求） |
| D3 | N-5 ack 口径 | A 跟随 Electron 移除 ack；B 保留并登记口径差异 | **B**（定案前补充取证推翻「时点语义不一致」前提，问题自答） |
| D4 | N-7 是否登记外部确认项 | A 登记（C-6）；B 不登记 | **A**（问题清单收窄为 C-6a/b 两问） |

## 6. 全仓回归与质量

| 验收节点 | 日期 | 全仓测试数 | 结果 |
|---------|------|-----------|------|
| XD-A 实施 | 2026-12-10 | — | ShellPluginTest 38/38 + plugins 161 tests BUILD SUCCESS |
| XD-B2 实施 | 2026-12-10 | — | RestClientTest 7/7 + WorkerAuthTest 15/15 + 全仓 BUILD SUCCESS |
| XD-C 真实验收 | 2026-12-11 | 1195 tests | BUILD SUCCESS 零失败 |
| OBS-XD-2 增强 | 2026-12-11 | — | collaboration 87 + worker 209 全绿，全仓 BUILD SUCCESS |
| N-3/N-4 实施 | 2026-12-11 | — | ProtocolTest +5 + 全仓 BUILD SUCCESS |
| N-9~N-11 实施 | 2026-12-12 | 1293 tests | BUILD SUCCESS（0 失败 / 0 错误 / 1 跳过） |
| N-2 302 形态验收 | 2026-12-12 | 1272 tests | BUILD SUCCESS 零失败 |
| N-9 后续补强 | 2026-12-12 | 1297 tests | BUILD SUCCESS（**真实平台验收未执行**：tyac- 直连验证 `unacked_only` 在真实后端生效，待环境就绪后补验） |
| 后台产物整理对齐 | 2026-12-12 | 1280 tests | BUILD SUCCESS 0 失败 0 错误 1 跳过 |

**凭证与日志卫生**：所有真实验收凭证经 0600 临时文件注入，日志零凭证泄漏（tyac-/Bearer/forged/invalid 令牌模式扫描 0 命中）；临时工作区清理、探针任务全部终态、误建主体停用删除。

## 7. 收口动作与文档登记

- 本报告整合 N-1~N-11 全部验收结果，作为 N 系列收口唯一权威汇总
- 审查报告 `review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §2 各项标注闭环状态
- XD 实施计划 `plan-taiyiflowJavaSdk-xd-execution-alignment.prompt.md` §6 完成定义全勾选
- AGENTS.md 计划文档清单登记本报告

## 8. 遗留与后续（非阻塞）

| 项 | 内容 | 归口 |
|----|------|------|
| ~~N-7 C-6b~~ | ~~跨账号审批链执行端真实验收（三处范围）~~ **已关闭（2026-12-12 三轮真实验收 28/28 PASS）** | 已收口，报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md` |
| ~~C-2~~ | ~~tyac- 白名单最终排期确认~~ **已关闭（2026-12-13 用户确认：维持不扩展为终态口径）** | 已收口 |
| ~~SC 派发重放~~ | ~~无 presence 时事件丢失→failed，后端已实施（SDK 零改动）~~ **已关闭（2026-12-13 用户确认：后端侧真实验收已由后端团队完成，SDK 侧零改动无验收行为）** | 已收口，归口后端团队 |
| ~~登录面路径可配置化~~ | ~~生产网关登录页若不含 `/login` 需核对所声明片段~~ **已关闭（2026-12-13 用户确认：生产上线前核对已完成）** | 已收口 |

## 9. 变更记录

- 2026-12-12（文档卫生修正）：N-7 C-6b 已于同日三轮真实验收收口（28/28 PASS，报告 `acceptance-taiyiflowJavaSdk-c6b-approval-chain.prompt.md`），本报告 §0 结论/表格/统计、§4.2、§8 遗留表、§9 中「C-6b 待验收」表述同步更正为「已关闭」。
- 2026-12-12：本报告立项，整合 N-1~N-11 全部验收结果。N-1~N-11 共 11 项中 10 项已收口（N-1/N-2/N-3/N-4/N-5/N-6/N-8/N-9/N-10/N-11），1 项为登记项（N-7 C-6b 待验收，非阻塞）。SDK 主代码零缺陷，全仓回归 BUILD SUCCESS。N-6 经 AT 系列 AT-D 批次补齐对照测试收口（AgentSessionNetworkFreezeTest 14→16，零主代码改动）。
- 2026-12-12（口径修正）：①§6 表格 N-9 后续补强行补注「真实平台验收未执行」（tyac- 直连验证 `unacked_only` 待环境就绪后补验）；②§8 遗留表 SC 派发重放行明确「归口后端团队」（SDK 零改动，无 SDK 侧可验收行为）。与 drift-gap §6 同日三口径统一。
- 2026-12-13（文档卫生修正）：§8 遗留表 C-2 / SC 派发重放 / 登录面路径可配置化三行经用户确认全部关闭——C-2 维持不扩展为终态口径、SC 派发重放后端侧真实验收已由后端团队完成（SDK 零改动无验收行为）、登录面路径生产上线前核对已完成。与 drift-gap §1 表 1-3/1-4 同步收口。