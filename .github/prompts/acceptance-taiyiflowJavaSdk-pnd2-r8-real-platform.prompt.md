# 真实平台验收报告：PN-D2 R-8（账号凭证 sendNotice → 主体通知投递全链路）

- **日期**：2026-12-10
- **被验对象**：taiyiflow-javasdk PN-D2 SDK 侧实施（`PrincipalClient.NoticeCreate`/`createNotice` + `DigitalWorker.sendNotice` + tyac- 本地拒绝边界），工作区未提交改动（PrincipalClient/DigitalWorker + 单测），core+worker 回归 205 tests BUILD SUCCESS 基线。
- **环境**：本机融合网关（`http://localhost/taiyi/composer` 用户通道 ssoauth），禁止直连后端；后端为 taiyiflow-dev `feature/agent-loop-graceful-shutdown`（含 notices 端点 merge `da2f9b6b31`）；Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **结论**：**R-8 全部 16/16 PASS × 2 轮（run2/run3），SDK 零改动零缺陷**。C-1 全链路（后端端点 + SDK 包装 + 真实投递）闭环。

## 1. 凭证与夹具

| 项 | 值 |
|----|----|
| 来源方凭证 | root SSO accessToken（`refresh_sso.py` 实时换发，账号凭证形态，REST-only；仅存 `/tmp/tyf_r8/sso_token`，0600，不入仓库） |
| 来源方 SDK 面 | 构建未 start 的 `DigitalWorker`（apiKey=SSO，无 tyac-），直接调 `sendNotice`/`dispatchTodo`——与 start 后同一 REST 面，不开 WS（R-1b 既定语义：裸账号凭证建协同 WS 在本机网关必败） |
| 目标主体 | R-4 留存 agentbot `fa536bfb-e180-5b03-b1c4-1943d96f20ba`（owner=root 100000，flow=cc0d4d2f，task_kinds 含 todo；**注意：R-4 报告记载已删除，实际平台仍在且 active，本次沿用**） |
| 目标凭证 | 管理面 `POST /agent-principals/{id}/credential/reset` 重置签发（R-6 后旧 tyac 全部失效，本次重新签发；仅存 `/tmp/tyf_r8/target_tyac`，0600） |
| 目标 worker | PN-B 双凭证叠加：SSO Bearer + agentbot tyac- 独立头，clientType=desktop（首帧），协同自报 agentbot，defaultFlowId=cc0d4d2f |
| harness | `/tmp/tyf_r8/R8Smoke.java`（classpath：仓库各模块 target/classes 优先 + m2 依赖；临时验证程序，不入 SDK 仓库） |
| 日志 | `/tmp/tyf_r8/r8-real-run1.log`（harness 凭证形态错误）、`run2.log`/`run3.log`（各 16 PASS / 0 FAIL，已扫描无 tyac-/Bearer 泄漏） |

## 2. 验收矩阵（16 项 × 2 轮全过）

| 编号 | 场景 | 结果 | 证据 |
|------|------|------|------|
| R8-0 | 目标 worker tyac- 叠加上线 | PASS ×2 | connection.ready principal == agentbot `fa536bfb` |
| R8-1a | 账号凭证 `sendNotice` 最小字段 → 201 | PASS ×2 | notification_id 非空 + deliveries=1；可选字段缺省不发送，后端默认生效 |
| R8-1b | sender 服务端解析不可自报 | PASS ×2 | sender_principal_id == root 人类桌面默认 `82a7756e`（resolve_human_principal）；target/intent 默认 info 逐一断言 |
| R8-2 | dedup_key 幂等 | PASS ×2 | 同 key 未消费期间重复发送返回同一 notification_id |
| R8-3a | 目标 worker WS 收到 notification.deliver | PASS ×2 | 60s 内 onNotification 观察（Hook 原文） |
| R8-3b | payload 原文透传 | PASS ×2 | notification_id/sender/intent/content.text 逐字段与创建响应一致 |
| R8-4 | 平台 REST recent 权威记录 | PASS ×2 | GET /client/notifications/recent 含该通知，target==agentbot |
| R8-5 | 404 未知目标 detail 透传 | PASS ×2 | RestException.getStatusCode=404，detail「目标协同主体不存在」原样透传 |
| R8-6 | 本地预检零 HTTP | PASS ×2 | intent=bogus / ttl=0 构造即抛 IllegalArgumentException；前后 recent 数量不变（零平台副作用） |
| R8-7 | tyac- 形态 sendNotice 本地拒绝（C-2） | PASS ×2 | IllegalStateException 含 tyac- 指引，零 HTTP（设计原则口径文案已生效） |
| R8-8a | dispatchTodo → 201 + 派发登记 pending | PASS ×2 | taskId 非空，dispatchedTodoStatus=null（未终态） |
| R8-8b | 目标真实执行 todo | PASS ×2 | 平台协同任务终态 success（request_mode=ask，180s 内） |
| R8-8c | sendNotice(intent=task_result) 真实投递 | PASS ×2 | 目标 worker WS 收到 intent=task_result；**payload={}（REST 面无 payload 字段，见 §3-1）** |
| R8-8d | 无 payload.task_id 不触发档 b | PASS ×2 | dispatchedTodoStatus 保持 null（reconciler 对空 task_id 直接忽略，正确） |
| R8-8e | 调度 notice 携带 payload → 目标侧档 a 只读对账 | PASS ×2 | S-14 通道 notice（payload.task_id/status）→ 目标 worker 日志「task_result terminal confirmed … success」，零 mismatch 告警 |
| R8-9 | 档 c 未知 taskId 零调用 | PASS ×2 | dispatchedTodoStatus(unknown)=null；全程无 onError("task-result-reconcile") |

## 3. 关键口径发现

### 3-1. REST sendNotice 无 payload 字段——档 b 真实可达性口径修正（重要）

后端 `ClientNoticeCreate`（agent_principal_client.py:153）**没有 payload 字段**，`create_client_notice` 调 `create_principal_notice` 时不传 payload → REST 面发出的 task_result 通知 `payload={}`。而 PN-A 档 b（`TaskResultReconciler`）以 `payload.task_id` 为入口，空 payload 直接忽略（正确行为，R8-8d 实证）。

**因此「PN-D2 落地后档 b 可经 sendNotice(intent=task_result) 驱动」的预期不成立**：
- 携带结构化 payload 的通知只有 **S-14 调度 notice 通道**（`_route_to_principal_notice` 把整个 notice_payload 作为 payload 传入）与后端内部 `_notify_terminal_task`。
- 档 b 的真实权威输入仍是「本 worker 作为来源方派发 + 收到自己任务的终态通知」；本机网关下账号凭证来源方 REST-only 无 WS（R-1b），tyac- 形态 dispatchTodo 被 C-2 本地拒绝（设计原则终态）——**档 b 真实全链路在本机网关形态组合下不可达，维持单测覆盖收口**（DigitalWorkerNotificationTest 9/9 + DigitalWorkerTodoDispatchTest 4/4，本次回归复核通过）。生产网关（有身份头注入）下账号凭证可建 WS，档 b 全链路成立。
- 本次以 R8-8e 验证了**目标侧档 a** 的真实只读对账（调度 notice 携带真实终态 payload），与 R-5 口径一致。
- 若产品需要 REST 面发送携带 payload 的通知，需后端为 `ClientNoticeCreate` 增加 payload 字段（新外部确认项，非缺陷；SDK `NoticeCreate` 字段面与后端逐一对照无缺口）。

### 3-2. run1 失败定性（harness 凭证形态错误，非 SDK 缺陷）

run1 让 tyac- 叠加的目标 worker 自己调 sendNotice → SDK 本地拒绝（C-2 守卫按设计工作）。修正：来源方改为账号凭证 REST-only（构建未 start 的 DigitalWorker，同一 REST 面），目标 worker 仅做 WS 观察与 todo 执行。与 R-4 run1 同款定性。

### 3-3. R-4 留存主体状态更正

R-4 报告记载专用 agentbot「验收后已停用并删除」，本次平台查询该主体仍在且 active（credential issued=true）。本次沿用并再次重置凭证；验收后主体保持 active（与本次验收前一致），未删除。R-4 报告该句与平台事实不符，以平台为准。

## 4. 环境还原与清理

- R8-* 调度任务：harness finally 删除，验收后平台查询 leftover=0。
- todo 任务两轮均真实终态 success，无悬挂。
- 目标主体凭证本次重置后保持有效（后续 harness 可直接复用 `/tmp/tyf_r8/target_tyac`，或再次重置）。
- 临时凭证文件仅存 /tmp/tyf_r8/（0600）；run2/run3 日志扫描零凭证泄漏；harness 不入仓库。
- root 桌面默认主体状态本次未改动（active，与验收前一致）。

## 5. 回归与遗留

- **回归**：`./mvnw test -pl taiyiflow-sdk-core,taiyiflow-sdk-worker -am` → 205 tests（worker 模块），Failures 0，BUILD SUCCESS；含 PrincipalClientTest（NoticeCreate 字段对照/预检/错误映射/dedup）与 DigitalWorkerTodoDispatchTest 4 项（含 sendNotice 账号凭证面 + tyac- 反证）。
- **遗留**：
  1. ~~PN-D2 真实平台验收~~ **本报告收口（16/16 × 2 轮）**。
  2. 档 b 真实可达性：REST 通知面无 payload 字段（§3-1），本机网关形态组合下不可达，维持单测覆盖；如需 REST 面结构化 payload 需后端扩展 `ClientNoticeCreate`（~~新外部确认项，待产品决策，非阻塞~~ 2026-12-12 用户确认不扩展，本遗留项关闭；档 b 以生产网关下的内部终态通知为正式输入，维持单测覆盖收口）。
  3. PN-C 增补同账号 actor 转发真实验收仍待执行（与本报告无关，沿用 PN 计划 §4 登记）。
  4. C-2 最终排期确认（后端倾向维持不扩展，设计原则口径，非阻塞）。