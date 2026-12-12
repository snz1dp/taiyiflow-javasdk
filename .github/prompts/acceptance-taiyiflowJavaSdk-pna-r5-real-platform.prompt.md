# 真实平台验收报告：PN-A R-5（worker 收 task_result 通知 → Hook 观察 + 只读对账）

- **日期**：2026-12-05
- **被验对象**：taiyiflow-javasdk PN-A SDK 侧实施（`WorkerHook.onNotification` / `DigitalWorker.onNotification` 装配 / `TaskResultReconciler` 三档只读对账 / ready 后 `fetchRecentNotifications` 补投），工作区 HEAD `47b38a1`（SDK 主代码零改动）。
- **环境**：本机融合网关（`http://localhost/taiyi/composer` 用户通道 ssoauth + `http://localhost/taiyi/backend` 服务通道 jwtauth），禁止直连后端；Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **结论**：**R-5 收口，19/19 PASS × 2 轮（run7/run8），SDK 零改动零缺陷**。R-1~R-5、R-7/R-7b 全部收口；P 系列真实验收仅剩 R-6（凭证重置踢线）。

## 1. 关键口径发现（验收前逐行核实后端权威代码）

**真实协同任务终态通知在真实环境永远不投给智能体 worker**——这不是缺陷，是后端方向语义：

1. `service.py _notify_terminal_task`（:3316）：task_result 通知方向恒为 **执行主体 → 任务来源主体**（`source_principal=executor, target_principal=requester`），且仅 `command_payload.notify_on_terminal=true` 时发送。
2. 人类账号 REST `createTodo`（`agent_principal_client.py:156`）来源恒为 `resolve_human_principal(is_service_account=False)` → **desktop 默认主体**（root 桌面默认 `82a7756e`）；人类 web chat `send_todo` 同理。
3. `notifications.py connection_inbox_scope`（:168）：**智能体主体（AGENT_KINDS）收件箱只含投给自己的通知**，不吸账号级 default 的通用通知。

三者叠加：协同任务终态通知的收件人恒为人类桌面默认主体，智能体 worker（assistant/agentbot）不在收件范围。因此：

- **档 b（来源方派发登记 → 通知即终态权威零平台调用）的真实权威输入**（worker 作为来源方派发并收到自己任务的终态通知）在当前后端不可达——人类账号 REST 派发来源落桌面默认主体，tyac- 形态 `dispatchTodo` 被 SDK 本地拒绝（C-2 白名单边界，R-4 已收口）。档 b 由 `DigitalWorkerNotificationTest` 单测覆盖（本次复核 9/9 通过），真实环境验证其边界语义（R5-8a/b/c 反证）。PN-D2 通知发送（C-1 待后端确认）落地后档 b 才有真实可达路径。（**后续进展 2026-12-10**：C-1 已收口、PN-D2 已实施并随 R-8 真实验收收口（16/16 × 2 轮，报告 acceptance-taiyiflowJavaSdk-pnd2-r8-real-platform.prompt.md）；**档 b 口径修正**：后端 `ClientNoticeCreate` 无 payload 字段，REST sendNotice 的 task_result 通知 payload={} 不触发档 b，本机网关形态组合下档 b 真实全链路不可达，维持单测覆盖收口，见 R-8 报告 §3-1。）
- **真实环境 worker 收 task_result 的可达通道是 S-14 调度 notice**：`schedule/router.py _route_to_principal_notice` 允许 `action_kind=notice` + `notice_payload.intent=task_result` + `target_principal_id=智能体主体` + `payload.task_id/status` → `create_principal_notice` 真实投递。本 harness 以此驱动 PN-A 全链路（Hook 观察 / 档 a / 档 c / 幂等 / 隔离 / ack）。

## 2. 验收矩阵（19 项 × 2 轮全过）

被验 worker S：SSO Bearer + agentbot tyac- 独立头叠加（R-1b 口径），`clientType=desktop` 首帧，双 Hook（好 Hook 观察 + 坏 Hook 故意抛错）。

| 编号 | 场景 | 结果 | 证据 |
|------|------|------|------|
| R5-0a | worker tyac- 叠加上线 | PASS ×2 | connection.ready principal == agentbot `fa536bfb` |
| R5-1a | onNotification 观察 task_result（调度 notice 通道） | PASS ×2 | payload 原文到达，intent=task_result |
| R5-1b | payload 原文透传 | PASS ×2 | intent/task_id/status/delivery_id/notification_id 逐字段断言 |
| R5-5a | 坏 Hook 抛错隔离 | PASS ×2 | 好 Hook onError(stage="notification")，异常不逃逸 |
| R5-5b | 坏 Hook 不破坏好 Hook 观察 | PASS ×2 | 好 Hook 仍收到同一投递 |
| R5-2a | 档 c：未知 taskId 零登记写 | PASS ×2 | dispatchedTodoStatus 保持 null；日志 "unknown task …; no reconciliation query" |
| R5-6a | 插件自动 ack | PASS ×2 | 平台 delivery.ack_at 已置（handler 前 ack） |
| R5-3a | 重启补投装配 | PASS ×2 | worker 重启后 ready → fetchRecentNotifications(50) → 同投递再次到达 onNotification |
| R5-3b | delivery_id 去重 | PASS ×2 | 10s 重投窗口内同 delivery_id 零重复 Hook 观察 |
| R5-4a | 人类 send_todo → agentbot 真实创建 | PASS ×2 | 平台协同列表 REST 权威提取 taskId（D-TOOLREC-DICT 口径） |
| R5-4b | worker 真实执行 SUCCESS（执行注册表命中） | PASS ×2 | onTaskFinish SUCCESS |
| R5-4c | 对账前平台终态 success | PASS ×2 | GET /collaborations/{id} status=success |
| R5-4d | 档 a：注册表命中任务的 task_result 到达 | PASS ×2 | 调度 notice 携带该 taskId → onNotification 观察 |
| R5-7a | 档 a 只读反证 | PASS ×2 | 对账后平台任务 status/version 不变 |
| R5-7b | 平台==本地一致零告警 | PASS ×2 | 无 onError("task-result-reconcile")；日志 "terminal confirmed … success"（GET 真实发生且仅一次的进程内断言由单测覆盖） |
| R5-2b | 执行注册表 ≠ 派发登记 | PASS ×2 | dispatchedTodoStatus(taskA) 保持 null |
| R5-8a | 真实协同终态通知存在 | PASS ×2 | 平台 recent 含 taskA 的 task_result（target=人类桌面默认） |
| R5-8b | 通知方向权威 | PASS ×2 | target_principal_id == root 桌面默认 `82a7756e`（非 agentbot） |
| R5-8c | 智能体收件箱隔离反证 | PASS ×2 | worker 对人类目标投递零观察（按 delivery_id 区分调度 notice） |

**取证口径说明**：
- `DigitalWorker` 内部 RestClient 无注入缝（构造器内 `new WorkerRestClient`），真实环境"GET 恰一次/零写"以**平台权威状态不变 + 对账日志**取证；进程内精确断言（命中在途仅一次 GET、RecordingReporter 零交互反证、task_id+status 去重、GET 失败 60s 冷却）由 `DigitalWorkerNotificationTest` 9 项单测覆盖，本次复核 `Tests run: 9, Failures: 0, Errors: 0` BUILD SUCCESS。
- 档 c 的"零平台调用"在 run8 日志直接可见：重启补投的 6 条历史 task_result（含前轮 unknownTask）全部落 "unknown task …; no reconciliation query"，无 GET。
- 档 a 的 GET 真实发生在 run7/run8 日志 "task_result terminal confirmed for task {taskA}: success"（该日志仅在 lookup.get 成功且平台终态==本地时输出）。

## 3. harness 与环境事实

- harness：`/tmp/tyf_r5/R5Smoke.java`（编译运行复用 PN-B classpath），日志 `r5-real-run1~8.log`。
- 凭证：root persistentToken 换发 SSO（`refresh_sso.py`，每轮刷新）；agentbot tyac- 经管理面 `/agent-principals/{id}/credential/reset` 重置（**owner 自助端点 `/agents/client/principals/{id}/credential/reset` 仅 assistant 可用**，agentbot 返回 400「仅后台数字助理的接入凭证由本人签发」——环境事实，非缺陷）。
- 调度 notice 创建必须带 `flow_id`（或 owner_appid），否则 400「必须提供 owner_appid 或可解析所属应用的 flow_id」——harness 首版遗漏，修正后通过；SDK 无关。
- 调度扫描周期 5s（`dispatcher.py SCAN_INTERVAL_SECONDS`），notice 投递延迟 ~3-8s，harness 等待窗口 90s 充足。
- 清理：每轮 finally 删除全部 R5-* 调度任务（两轮后 leftover=0）；todo 任务均真实终态 success，无悬挂；临时主体沿用 R-3 既有 assistant/agentbot（未新建）。

## 4. 失败轮定性（run1~6，均为 harness/环境问题，SDK 零缺陷）

| 轮 | 现象 | 定性 |
|----|------|------|
| run1 | 来源 worker 裸 SSO Bearer 建协同 WS 被 connection.error 拒绝 | R-1b 既定语义：本机网关 WS 必须 tyac- 叠加；harness 修正 |
| run2 | tyac- 叠加后 dispatchTodo 本地拒绝 | C-2 白名单边界正确生效（SDK 守卫按设计工作）；harness 改用调度 notice 通道 |
| run3 | WS 握手 401 | SSO accessToken 过期（换牌后 ~1h TTL）；刷新后通过 |
| run4 | 调度创建 400 | notice 调度缺 flow_id；harness 修正 |
| run5 | 17/19，R5-8b/c FAIL | harness findDelivery 未区分同 taskId 的两条投递（调度 notice target=agentbot vs 真实终态 target=桌面默认）；按 target_principal_id 过滤后 run6 复跑 |
| run6 | 19/19 PASS | 首轮全过（run7 为正式计数轮，run6 结果一致） |

## 5. 遗留与后续

- **R-6（凭证重置踢线）**：P 系列真实验收矩阵最后一项，待执行。
- **档 b 真实可达性**：~~依赖 PN-D2 通知发送（C-1 后端确认）或后端开放 tyac- 派发白名单（C-2）~~ **后续进展（2026-12-10）**：C-1 已收口、PN-D2 已实施并随 R-8 真实验收收口（16/16 × 2 轮）；**口径修正**：后端 `ClientNoticeCreate` 无 payload 字段，REST sendNotice 的 task_result 通知 payload={} 不触发档 b（R8-8c/d 实证）；携带结构化 payload 的通知仅 S-14 调度 notice 与后端内部终态通知两条通道，本机网关下账号凭证来源方 REST-only 无 WS（R-1b）+ tyac- 派发被 C-2 本地拒绝（设计原则终态）→ 档 b 真实全链路在本机网关形态组合下不可达，维持单测覆盖收口（生产网关有身份头注入时成立）；如需 REST 面结构化 payload 需后端扩展 `ClientNoticeCreate`（新外部确认项；2026-12-12 用户确认不扩展）。本报告结论不变：单测覆盖 + 边界反证已收口，不阻塞 PN-A。
- **D-TOOLREC-DICT**（后端缺陷，R-3 登记）：本轮继续以协同任务列表 REST 权威提取 taskId 规避，提案已提交后端团队待评审。**【2026-12-05 更新：后端已修复（taiyiflow-dev `d03ccdaa98`），SDK 侧复验 10/10 PASS，缺陷闭环，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`】**
- 观察项：`notification.read_sync` 事件 SDK 未处理（DEBUG "Unhandled collaboration event"），不影响 PN-A 语义；如需已读同步可另立差距项。