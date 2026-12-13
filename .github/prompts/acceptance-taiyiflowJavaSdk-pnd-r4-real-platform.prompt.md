# PN-D 真实验收报告：R-4 账号凭证形态 todos 派发（2026-12-04）

- **被验对象**：taiyiflow-javasdk PN-D SDK 侧实施（PrincipalClient / DigitalWorker.dispatchTodo / TodoDispatchRegistry / TaskResultReconciler b 档 / tyac- 本地拒绝边界），全仓 1071 tests BUILD SUCCESS 基线。
- **环境**：本机融合网关（用户通道 `http://localhost/taiyi/composer` ssoauth + 服务通道 `http://localhost/taiyi/backend` jwtauth），禁止直连后端；后端为 taiyiflow-dev 工作区（含未提交的 X-Taiyi-Principal-Credential 双通道改造）。
- **结论**：**R-4 全部 12/12 PASS（run3），SDK 零改动零缺陷**。R-4 收口；PN-D 真实验收矩阵仅剩 C-1/C-2 外部确认项解锁后的补充场景。（**后续进展 2026-12-10**：C-1 已收口、PN-D2 已实施，~~补充场景为 sendNotice 真实验收待排期~~ **sendNotice 真实验收已于 2026-12-10 收口（R-8，16/16 PASS × 2 轮）**；C-2 后端倾向维持不扩展，无解锁场景。）

## 1. 凭证与夹具

| 项 | 值 |
|----|----|
| 来源方凭证 | root SSO accessToken（实时获取，账号凭证形态，无 tyac-；仅存 `/tmp/tyf_r4/sso_token`，umask 077，不入仓库） |
| 目标主体 | R-4 专用 agentbot `fa536bfb-e180-5b03-b1c4-1943d96f20ba`（owner=root 100000，served_user_id=100000，flow=cc0d4d2f，task_kinds 含 todo；验收后已停用并删除） |
| 目标凭证 | 管理侧签发 tyac-（`/tmp/tyf_r4/target_tyac`，随主体删除失效） |
| 目标 worker | PN-B 双凭证叠加：SSO Bearer + tyac- 独立头，clientType=desktop（首帧白名单），协同自报 agentbot，defaultFlowId=cc0d4d2f |
| Flow | `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`（沿用 PnbSmoke/DflowSmoke） |
| harness | `/tmp/tyf_r4/R4Smoke.java`（classpath 复用 `/tmp/tyf_pnb/cp.txt`，指向仓库各模块 target/classes） |
| 日志 | `/tmp/tyf_r4/r4-real-run1.log`（harness 凭证形态错误）、`run2.log`（环境前置：发起主体禁用）、`run3.log`（12 PASS / 0 FAIL，已扫描无凭证泄漏） |

## 2. 验收矩阵（run3，2026-12-04 23:26–23:28）

| 编号 | 场景 | 结果 | 证据 |
|------|------|------|------|
| R4-0 | 目标 worker tyac- 叠加上线 | PASS | connection.ready principal == R4 agentbot |
| R4-1a | 账号凭证 `PrincipalClient.createTodo` → 201 + taskId | PASS | ClientCollaborationTaskRead.id 非空 |
| R4-1b | task_kind=todo；principal_id=目标主体；source_principal_id=root 桌面默认主体（82a7756e） | PASS | 三字段逐一断言 |
| R4-3 | 同 idempotency_key + 不同 prompt → 409 | PASS | detail「协同任务幂等键已被不同的规范化创建负载使用」透传（RestException.getDetail），未产生第二任务 |
| R4-2a | 目标 worker 真实执行 todo（PN-C AgentSessionTaskHandler 链，request_mode=ask） | PASS | onTaskFinish SUCCESS（180s 内） |
| R4-2b | 平台任务终态 success | PASS | GET /agents/client/collaborations/{id}.status=success |
| R4-2c | chat 会话 principal_id 归属目标 agentbot 主体（非人类 default） | PASS | result_payload.session_id → SessionClient.get principal_id == 目标主体 |
| R4-4a | 来源方主体收到 task_result 通知（REST 兜底 NotificationClient.recent） | PASS | intent=task_result 且 payload.task_id 命中，60s 内到达 |
| R4-4b | 通知 payload 携带终态 status=success、sender=目标主体（b 档权威输入） | PASS | payload.status=success；sender_principal_id=目标主体 |
| R4-5 | notification-policy GET/PUT 往返（max_notice_per_hour 20→30→还原） | PASS | PUT 返回 AgentPrincipalRead 与再次 GET 一致；验收后还原 20 |
| R4-6 | tyac- 形态 `DigitalWorker.principals()` 本地拒绝（C-2 边界） | PASS | IllegalStateException，零 HTTP 请求（不绕过不换通道） |
| R4-7 | 目标离线 + fail_if_offline → 400 | PASS | detail「目标主体当前离线，无法派发待办。」透传 |

## 3. 口径说明与偏差记录

1. **来源方 REST-only（run1 失败定性）**：run1 harness 让来源方以裸账号凭证（SSO、无 tyac-）建协同 WS，被 `connection.error` 拒绝并重连至超时——与 R-1b/OBS-DF-1 既定语义完全一致（本机网关不注入身份头 + 后端 WS `_resolve_credential_principal` 拒绝非 tyac- Bearer），**属 harness 凭证形态错误而非 SDK 缺陷**。R-4 验收对象本就是账号凭证形态的 REST 派发面，run2 起来源方改为 REST-only。
2. **b 档内存缓存观察口径**：`dispatchedTodoStatus`（TodoDispatchRegistry b 档）依赖协同 WS 的 notification.deliver 投递；账号凭证形态在本机网关无法建 WS，故真实环境以 R4-4a/4b 验证「平台确实向来源方主体投递 task_result 通知且 payload 携带终态」（b 档的权威输入）；b 档缓存更新逻辑本身由 `DigitalWorkerTodoDispatchTest` / `TaskResultReconciler` 单测覆盖（含零平台调用反证）。生产网关（有身份头注入）下账号凭证形态可建 WS，b 档全链路成立。
3. **run2 失败定性（环境前置）**：root 桌面默认主体（82a7756e）当时处于 disabled 状态，后端 `ensure_principal_delivery_allowed` 返回 403「发起主体已禁用」——SDK detail 透传行为正确。临时启用该主体后 run3 全过，**验收后已还原 disabled**。
4. **幂等语义与 SDK Javadoc 一致**：后端 correlation_id 每次请求重新生成并参与规范化哈希，同 key 完全相同负载的重复请求也可能创建新任务（返回既有任务仅在哈希一致时）；R4-3 验证的是「同 key 不同负载 → 409」这一确定性分支，SDK 不做 at-most-once 承诺（PrincipalClient.TodoCreate Javadoc 已明示）。

## 4. 环境还原与清理

- root 桌面默认主体 status 还原 disabled（与验收前一致）。
- R-4 专用 agentbot：先 PUT status=disabled 再 DELETE（后端约束「仅停用的协同主体可以删除」），204 删除成功；其 tyac- 凭证随主体删除失效。
- 目标主体通知策略在 R4-5 内已还原（20/h）。
- 临时凭证文件仅存 /tmp/tyf_r4/（umask 077），日志已扫描无 tyac-/Bearer 泄漏；不入库。

## 5. 遗留

- **R-3**（人类桌面 send_todo → worker）与 **R-5**（worker 收 task_result 只读对账 GET 恰好一次）仍待执行；R-6（凭证重置踢线）/R-7（persistentToken 回归）待执行。
- **C-1**（PN-D2 通知发送口径）/ **C-2**（tyac- 白名单扩展 principals 路径）仍为外部确认项，未确认前不实施。（**后续进展 2026-12-10**：C-1 已收口、PN-D2 已实施；C-2 后端答复倾向维持不扩展且为设计原则口径，SDK 维持本地拒绝。本报告结论不变。）
- 后端双通道改造（5 文件）仍未提交，待后端团队确认头名与方案 a 安全口径后入库。