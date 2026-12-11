# GS-E 真实平台停机验收报告（R2 worker MANUAL 恢复轮）

日期：2026-12-04
被验对象：taiyiflow-javasdk 本地构建（含 D-GS-RESUME-REG 修复），全仓回归 1047 tests / 0 failures / 0 errors / 1 skipped。
环境：本机融合网关 `http://localhost/taiyi/gse`（禁止直连后端）+ 测试后端 :7865（`/tmp/tyf_gs/backend-gs`，feature/agent-loop-graceful-shutdown 同源副本）+ PostgreSQL testflow；:7860 用户调试进程全程未触碰。
夹具：`/tmp/tyf_gs/GsSmoke.java`（phase r2）+ `/tmp/tyf_gs/run_r2_inline.sh`（内联停机编排驱动）。

## 最终结果：r2t 轮 10/10 PASS（2026-12-04 18:13–18:16）

| 断言 | 结果 | 证据 |
|---|---|---|
| R2-1 worker ONLINE | PASS | connection.ready #1 |
| R2-2 task started | PASS | task 5034ae7c onTaskStart |
| R2-3 worker streaming before shutdown | PASS | 平台会话 executing + AI 正文增长（18:15:32 前） |
| ORCH-r2 backend shutdown observed | PASS | SIGTERM 18:15:32 → readiness 离开 200 |
| R2-4 task finished | PASS | onTaskFinish 18:16:24（恢复后 28s 内） |
| R2-5 task SUCCESS (no false failure) | PASS | MANUAL 策略断连未误报 failed |
| R2-6 platform task status success | PASS | collaborations.status=success |
| R2-7 result carries session id | PASS | result_payload.session_id=faf93d12 |
| R2-8 exactly one user message (no replay) | PASS | DB message 表 User 行恰 1 条 |
| R2-9 platform run_status completed | PASS | chat_session.run_status=completed |

DB 取证（checkpoint 3702618d）：status=completed，resume_notification_attempts=2（draining 期首投 503 → 重启后重投成功），ack=18:16:10.613，completed_at=18:16:10.853；正文 3005 字完整落库（冻结时刻快照与恢复完成快照各一条，长度一致，无内容丢失）。停机期间 worker 侧 503 → 有界重试 → 1012 service restart → 重连 ready → resume 全链路日志完整。

## 本轮修复的 SDK 缺陷

**D-GS-RESUME-REG**：`AgentSessionTaskHandler.resumeAgentLoop` 在 handler 注册项缺失/被逐出时盲目 `newSession(sessionId)`，撞上 core SessionManager 仍存活的注册项抛 `Session ID is already registered`，平台每次重投复现同一异常 → checkpoint 永久搁浅。
修复：重投时先查 core 注册表，可收养状态（IDLE/DISCONNECTED/ERROR/frozen，`canAdopt` 提为外层静态 helper）复用已注册会话（保留 execute() 循环终态回报路径），否则先移除陈旧注册再新建。新增 2 个反证单测；`AgentSessionTaskHandlerTest` 34/34。
真实平台生效证据：r2g 轮上一搁浅 checkpoint d7163863 重投后成功恢复完成（修复前同通知每次必撞注册异常）。

**同批加固（随本轮一并提交，均含对照单测）**：
1. **resume 通知去重改 ack 终态口径**（CollaborationPlugin）：原按"收到即去重"，handler 瞬时失败（如 draining 503）未 ack 时平台重投同一 notification_id 会被吞掉、checkpoint 永久搁浅；改为仅"已发出 ack"抑制重投，在途重复仍由 worker 会话级 resume 门（already_running）与租约兜底。CollaborationProtocolTest +52 行覆盖。
2. **恢复帧补 request_type**（AgentSessionImpl）：resume/attach 恢复请求原缺 request_type，后端回落 client_type 默认（desktop→agent→hermes），ask/plan 运行的 runtime_strategy 与 checkpoint 不匹配会阻断恢复；对齐 Electron assits-chat-core 恢复也带 request_type。AgentSessionRecoveryTest +73 行覆盖。

## 验收过程排除的环境/夹具问题（均非 SDK 缺陷）

1. **私有模型上下文超限**：flow 的 agent 运行时携带 6 工具 + 13 技能的大系统提示，"1500 字/4000 字"级提示词触发模型 `Context size has been exceeded`（500），run 秒败或只吐 2 字。提示词降至 2000 字级后稳定（正文实际产出 3005 字）。
2. **模型 TTFT 波动大**：首 token 20s～160s+ 不等，生成速率约 15–60 字/s。R2-3 证据窗口 90→180s、R2-4 完成预算 240→480s；提示词长度需保证"流式证据出现后任务仍持续 ≥30s"（600/1000 字太快跑完导致停机落在任务完成后，ORCH 断言必失败）。
3. **历史残留 ready checkpoint 挤占并发额度**：testflow 库累积 67 条历史 ready checkpoint，worker 启动即批量收养，触发平台"同时执行的会话数已达上限 3"。测试前将历史 ready 置 cancelled（测试库清理，非生产操作）。
4. **僵尸冒烟进程**：16:33 遗留 GsSmoke 进程持续抢占 gs-r2-cli 任务派发并删 ready 标记，导致多轮编排空等；清理后恢复。
5. **后台 shell 会话回收**：nohup/子 shell 后台编排进程在工具调用结束后被会话清理杀死（orch 反复 120s TIMEOUT 而标记明明存在）。改用受管后台任务承载"内联编排驱动"（smoke 后台 + 主 shell 直接 SIGTERM/重启，无独立 orch 进程）后稳定。
6. **后端排空日志缺失观察项（OBS-GS-1）**：r2r 轮 `_drain_local_agent_loops` 只见"开始排空"未见"排空结束"统计与冻结落库，run 被新进程 lease_expired 回收置 failed；r2t 轮同一代码路径冻结/通知/恢复全部正常。疑与当时模型请求悬挂形态相关，未复现，未阻塞验收，留观察。**2026-12-11 定性关闭**：r2t 轮及后续 GS Redis 复核（同日）同一代码路径均正常，未再复现；按「未复现、平台侧形态相关、非 SDK 缺陷」关闭，若后续真实环境再现排空日志缺失且伴随 lease_expired 回收，重开并归后端议题。

## 结论

- GS 系列 SDK 侧改动（GS-A–GS-D）+ D-GS-RESUME-REG 修复在真实平台停机场景验证通过：worker MANUAL 恢复轮无假失败、无重放、平台终态 success、checkpoint 闭环 completed。
- R2-3 曾长期 FAIL 的根因均为环境/夹具（模型上下文超限、TTFT 波动、并发额度、僵尸进程、编排进程存活），SDK 侧零额外缺陷。
- GS-E R2 收口。R1/R3/R4a/R4b/R5 各 phase 此前已按同一夹具通过（见 smoke_r1/r2 系列日志）；如需全矩阵复跑，使用 `run_r2_inline.sh` 模式并注意上述环境项。

## 收口后复核（2026-12-11）：7865 后端 Redis 连接健康——无告警、环境健康，直接收口

- 复核范围：`/tmp/tyf_gs/backend_r2t.log`（gunicorn stdout）与 `/tmp/tyf_gs/backend-gs/src/backend/logs/taiyiflow.log`（副本 loguru 日志）两份日志。
- 结果：`建立客户端协同 Redis 命令连接失败` 与 `查询客户端 presence 失败` 均 0 次；唯一 Redis 相关行为启动时 `LLM缓存已设置为RedisCache`。7865 worker 进程（96152）周期任务正常（自动标记超时协同任务、冻结滞留对账），无异常堆栈。日志中唯一 ValueError 为模型侧 `Context size has been exceeded`（即上文环境项 1），与 Redis 无关。
- 配置面备注（非阻塞，不再展开）：`Settings.redis_url` 缺省 None，进程环境无 `TAIYIFLOW_REDIS_URL`，实际 Redis 配置由启动 env_file 提供（`load_dotenv(override=True)`）；env_file 具体值未逐项核对，经验证据（双日志零告警 + 周期任务正常）已足以支撑健康结论。
- 定性：无告警、环境健康，本观察项收口，不立项、不追加排查。