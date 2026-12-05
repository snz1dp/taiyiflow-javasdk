# 真实平台验收报告：PN-B R-6（凭证重置踢线 → 停止重连 + onError("credential") → 换凭证重启恢复）

- **日期**：2026-12-05
- **被验对象**：taiyiflow-javasdk PN-B SDK 侧实施（`CollaborationPlugin` connection.kicked → `stop()` 不重连 → kickedHandler；`DigitalWorker.onKicked` tyac- 形态 reason 含「凭证」→ `onError("credential")` + `runtime.offline()`；旧凭证重启 start fail-fast），工作区 HEAD `4274519`（SDK 主代码零改动）。
- **环境**：本机融合网关（`http://localhost/taiyi/composer` 用户通道 ssoauth + `http://localhost/taiyi/backend` 服务通道 jwtauth），禁止直连后端；Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- **结论**：**R-6 收口，24/24 PASS × 2 轮（run1/run2），SDK 零改动零缺陷**。至此 **P 系列真实验收 R-1~R-7（含 R-1b/R-7b）全部收口**。

## 1. 后端权威语义（验收前逐行核实）

1. **重置先踢线再覆盖哈希**（`agent_principal_manager.py _reset_credential`:529-533）：`kick_principal_connections(reason="接入凭证已重置")` 先执行，随后 `issue_agent_principal_credential` 覆盖凭证哈希——旧进程收到 kicked 时旧凭证已查不到，任何重连必被拒绝。注释明示「旧凭证立即失效：先踢线再覆盖哈希，旧进程重连时凭证已查不到」。
2. **踢线投递**（`service.py kick_principal_connections`:1878 / `_kick_local_connection`:1117）：向该主体全部本地连接下发 `connection.kicked {reason}` 并关闭 WS，同时 Redis 广播到其他实例。
3. **旧凭证建连拒绝**（`service.py _resolve_credential_principal`:1852-1876）：凭证查不到 → `ValueError("接入凭证无效或已被重置")` → `start_client_connection` 发 `connection.error {message}` 后关闭 WS（:575-583）。**注意后端是先 accept 再拒绝**——WS 握手成功、应用层拒绝，SDK 侧表现为 ready 超时而非握手 403。
4. **重置端点双形态**：assistant 走 owner 自助端点 `POST /agents/client/principals/{id}/credential/reset`（`_owned_assistant` 校验 owner 本人 + kind=assistant）；agentbot 走管理面 `POST /agent-principals/{id}/credential/reset`（manager 角色）。两者收敛到同一 `_reset_credential`，踢线语义一致。

## 2. SDK 断言面（PN-B 实施形态，代码取证）

- `CollaborationPlugin.handleMessage` connection.kicked 分支（:697-704）：`stop()`（stopped=true → `scheduleReconnect` 因 `running=false` 不再调度，`start()` 因 stopped 拒绝重启）→ `kickedHandler.accept(reason)`。
- `DigitalWorker.onKicked`（:791-798）：tyac- 形态（`auth.principalCredential() != null`）且 reason 含「凭证」→ `onError("credential", IllegalStateException("Principal credential is no longer valid (接入凭证已重置); replace the credential secret and restart the worker"))`；随后 `runtime.offline()`（terminated=true、OFFLINE、offlineLatch 释放）。
- 旧凭证重启：后端 connection.error 拒绝 → 插件 `Unhandled collaboration event: connection.error`（debug）+ 服务端关 WS → 插件指数退避重连（5s 起）持续被拒 → `DigitalWorker.start()` readyLatch 20s 超时 → `onError("start")` + `IllegalStateException` 抛出 + 插件 stop + runtime.offline（fail-fast，无成功建连）。
- 新凭证重启：正常 ready，principal 归属目标主体。

## 3. 验收矩阵（A=assistant 自助重置 / B=agentbot 管理面重置，各 12 项 × 2 轮全过）

被验 worker：SSO Bearer + 目标主体 tyac- 独立头叠加（R-1/R-1b 口径），`clientType=desktop` 首帧，MANUAL 恢复策略，每阶段独立 clientId（v1/stale/v2）便于平台连接归属断言。

| 编号 | 场景 | 结果 | 证据 |
|------|------|------|------|
| *-0a | 重置签发 v1 新凭证 | PASS ×2 | token 以 tyac- 开头 |
| *-1a | v1 上线 principal==目标主体 | PASS ×2 | connection.ready principal_id == assistant `8f6125ac` / agentbot `fa536bfb` |
| *-1b | 平台在线归属 | PASS ×2 | 管理面 online_summary.online=true 且 connections 含 r6-{kind}-v1-cli |
| *-2a | 再次重置返回新凭证 | PASS ×2 | 新 tyac- ≠ 旧 tyac- |
| *-2b | onError("credential") 携带后端 reason | PASS ×2 | 日志 `Kicked from collaboration connection: 接入凭证已重置` → `onError stage=credential msg=Principal credential is no longer valid (接入凭证已重置); replace the credential secret and restart the worker` |
| *-2c | worker OFFLINE + 断连 | PASS ×2 | getState()==OFFLINE && isConnected()==false |
| *-2d | offline latch 释放 | PASS ×2 | 虚拟线程 await() 5s 内返回（回归时此项会失败而非挂死） |
| *-3a | 20s 观察窗零重连 | PASS ×2 | 窗口 >2× 重连基础延迟 5s；readyCount 不变、isConnected 恒 false、平台该 clientId 零连接（每 2s 轮询管理面） |
| *-4a | 旧凭证重启 fail-fast | PASS ×2 | start() 抛 IllegalStateException("Collaboration connection was not ready before timeout") + onError("start")；日志可见 3 次 connection.error 拒绝（5s/10s 退避） |
| *-4b | 旧凭证重启零建连 | PASS ×2 | 平台 online_summary 无 stale clientId 连接 |
| *-5a | 新凭证重启恢复 | PASS ×2 | v2 ready principal==目标主体 |
| *-5b | 平台在线恢复 | PASS ×2 | online_summary 含 r6-{kind}-v2-cli |

**取证口径说明**：
- 「停止自动重连」以**三重证据**断言：进程内 readyCount/isConnected + 平台连接列表轮询 + 日志无二次 `Connecting collaboration WS for client r6-{kind}-v1-cli`。kicked 后插件 `stopped=true` 是结构性保证（`scheduleReconnect` 检查 `running`，`stop()` 已置 false 并 `scheduler.shutdownNow()`）。
- 旧凭证重启的持续重连被拒是**插件层通用退避行为**（connection.error 未纳入 kicked 语义），最终由 `DigitalWorker.start()` 的 readyLatch 超时兜底 fail-fast 并 stop 插件——与 PN-B 设计一致（计划 §1 第 6 条：kicked 停止重试；建连拒绝走 start 超时失败路径），非重连风暴（20s 内仅 3 次尝试后即终止）。
- 平台在线状态以管理面 `GET /agent-principals/{id}` 的 `online_summary`（`list_online_connections` 实时查询）为权威，非自助列表（自助列表 serialize 不带 connections）。

## 4. harness 与环境事实

- harness：`/tmp/tyf_r6/R6Smoke.java`（编译运行复用 PN-B classpath `/tmp/tyf_pnb/cp.txt`），日志 `r6-real-run1.log` / `r6-real-run2.log`，均 `==== RESULT: 24 PASS / 0 FAIL ==== exit=0`。
- 凭证：root persistentToken 换发 SSO（`refresh_sso.py`，每轮刷新）；assistant tyac- 经自助端点重置、agentbot tyac- 经管理面重置（R-5 报告已登记的环境事实：自助端点对 agentbot 返回 400）。
- 主体：沿用 R-3 既有 assistant `8f6125ac-f493-5d87-87a3-11d51a98c54b` / agentbot `fa536bfb-e180-5b03-b1c4-1943d96f20ba`（未新建）。
- **环境清理（验收前置）**：发现 R-5/R-3 验收残留 java 进程 3 个（R5Smoke ×2、R3Smoke ×1，其中 agentbot 主体仍显示 r5-agentbot-cli 在线）——已 kill 并确认平台连接清零后再启动 R-6，避免在线归属断言污染。
- **环境清理（验收后置）**：两轮结束后 assistant/agentbot online_summary 均 `online=false, connections=[]`；无 R6Smoke 残留进程；两主体最终持有 v2 凭证（`/tmp/tyf_r6/{kind}_tyac_v2`），旧凭证已失效——**后续使用这两个主体的 harness 须重新重置签发**（R-3/R-5 留存的 tyac 文件已全部失效，属预期副作用）。
- 本次验收重置凭证 6 次/轮（0a/2a × A/B + 无额外），全部走真实端点，无 DB 直改。

## 5. 失败轮定性

无失败轮：run1/run2 一次性 24/24 全过。唯一前置问题是残留进程污染在线状态（§4），属环境清理项而非 SDK/harness 缺陷。

## 6. 结论与登记

- **R-6 收口**：凭证重置踢线全链路（kicked → 停止重连 → onError("credential") → OFFLINE → 旧凭证重启 fail-fast → 新凭证重启恢复）在真实网关环境按 PN-B 设计工作，SDK 零改动零缺陷。
- **P 系列真实验收全部收口**：R-1（4/4）、R-1b（2/2）、R-2（4/4）、R-3（22/22）、R-4（12/12）、R-5（19/19 ×2）、R-6（24/24 ×2）、R-7/R-7b（9/9 ×2）。
- 遗留项不变：PN-D2 通知发送待 C-1 后端确认；~~D-TOOLREC-DICT 后端修复提案待评审~~ **D-TOOLREC-DICT 已于 2026-12-05 修复闭环（后端 `d03ccdaa98` + SDK 复验 10/10 PASS，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`）**（均与 R-6 无关）。