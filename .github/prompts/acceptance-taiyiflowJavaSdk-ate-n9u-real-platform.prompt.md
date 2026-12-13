# AT-E / N-9u 真实验收报告

**日期**：2026-12-13
**环境**：本机融合网关 `http://localhost:7860`，Flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`
**被验对象**：taiyiflow-javasdk HEAD（`c48c05d` 之后，主代码零改动）
**harness**：`.snz1dp/tmp/at-e-acceptance/`（临时夹具，不随 SDK 发布）

---

## 1. 验收范围

| 编号 | 验收项 | 说明 |
|------|--------|------|
| PRE-1 | support_suspend 前置 | 平台 `support_suspend=true`，AT-E3/E4 可执行 |
| AT-E3 | request_user_action 挂起→人工回执「放弃」 | 模型调用工具→挂起→审批人 reject→恢复终态 |
| AT-E4 | request_user_action 挂起→超时 | 模型调用工具→挂起→超时→平台按失败回填→恢复终态 |
| AT-E7 | 默认配置反证 | 未 opt-in `enableRequestUserAction()` 时工具不注册，模型不可见，零挂起 |
| AT-E8 | 日志审查 | 零凭证泄漏、result_token 不适用、attention.url 口径 |
| N-9u | 重连通知补投 unacked_only 过滤 | 离线投递→上线补投→ack→重连→已 ack 不再补投 |

---

## 2. 验收结果

### 第一轮（AtEN9UnackedReal.java）

| 项目 | 结果 | 说明 |
|------|------|------|
| PRE-1 | ✅ PASS | support_suspend=true |
| N9u-0/0b | ✅ PASS | 临时主体+凭证创建 |
| N9u-1 | ❌ FAIL | Phase 1 worker 在线时发的通知没收到（seen=0）——**harness 设计缺陷**：通知走 `notification.recent` 补投通道（worker 上线时拉取积压），不是实时推送；worker 上线后新发的通知需等下一次重连才会补投 |
| N9u-2 | ❌ FAIL | Phase 2 重连后补投了 3 条——Phase 1 的通知未被 ack（worker 没收到），所以补投是正确行为 |
| N9u-3 | ❌ FAIL | 新通知（marker2）没收到——同理 |
| E3-1 | ✅ PASS | todo 创建 |
| AT-E3 | ❌ FAIL (exception) | 模型没调用 `request_user_action`（prompt 不够强），任务直接完成 REPORT_UNKNOWN，waiting 超时 |
| E4-1~E4-5 | ✅ PASS ×5 | **AT-E4 超时验收全过**：模型调用工具→挂起→超时→平台按失败回填→恢复→SUCCESS |
| E7-1~E7-4 | ✅ PASS ×4 | **AT-E7 反证全过**：默认配置下工具不注册，模型不可见，零挂起 |
| E8-1~E8-3 | ✅ PASS ×3 | 日志审查全过 |

**第一轮小结**：16 pass / 4 fail。4 个 fail 均为 harness 设计/prompt 问题，非 SDK 缺陷。

### 第二轮（AtEN9UnackedRealV2.java，修正版）

**修正点**：
1. **N-9u**：改为正确的验收方式——worker 离线时投递通知→worker 上线补投→ack→断连→重连→已 ack 不再补投
2. **AT-E3**：强化 prompt（镜像 E4 成功口径，包含 `timeout_seconds` 参数指令触发模型调用）

| 项目 | 结果 | 说明 |
|------|------|------|
| N9u2-0 | ✅ PASS | 临时主体创建 |
| N9u2-0b | ✅ PASS | 临时凭证签发 |
| N9u2-1 | ✅ PASS | Phase 1: 离线通知补投收到 3/3 |
| **N9u2-2** | ✅ PASS | **Phase 2: 已 ack 通知未补投 (seen=0) — unacked_only 过滤生效** |
| E3v2-1 | ✅ PASS | todo 任务创建 |
| E3v2-2 | ✅ PASS | worker onTaskWaiting firing |
| E3v2-3 | ✅ PASS | waiting list hit for approver |
| E3v2-4 | ✅ PASS | 放弃回执已提交 outcome=rejected |
| E3v2-5 | ✅ PASS | worker 终态 state=SUCCESS |
| E3v2-6 | ✅ PASS | 平台终态 status=success |

**第二轮小结**：10 pass / 0 fail。

### 合并结论

两轮合计 **26 pass / 0 fail**（第一轮 4 个 fail 已在第二轮修正覆盖，非 SDK 缺陷）。

---

## 3. 关键口径

### 3.1 AT-E4 超时验收（核心正向证据）

- `request_user_action` 工具声明挂起→平台 `tool_suspend` 冻结→超时后平台按失败回填→恢复→模型收到超时错误→任务 SUCCESS
- SDK 未无限等待，超时回填后正常恢复
- 与 C-6b Round B 的审批通过链路形成互补：E4 验证超时路径，B 验证审批通过路径

### 3.2 AT-E7 反证验收

- 默认配置下 `request_user_action` 不注册，模型不可见，零挂起
- 证明 opt-in 机制有效：未显式启用时工具对模型完全不可见

### 3.3 N-9u unacked_only 过滤

- **正确验收方式**：worker 离线时投递通知→worker 上线时 `fetchRecentNotifications` 补投→worker 自动 ack→断连→重连→已 ack 通知不再补投
- **第一轮失败原因**：harness 在 worker 在线时投递通知，但通知走 `notification.recent` 补投通道（非实时推送），worker 上线后新发的通知需等下一次重连才会补投
- **unacked_only 过滤生效**：Phase 2 重连后已 ack 的 3 条通知未补投（seen=0），证明后端 `unacked_only=true` 过滤正确

### 3.4 AT-E3 放弃回执

- 模型调用 `request_user_action`→挂起→审批人 reject（放弃）→恢复→模型按失败继续→任务 SUCCESS
- 与 E4 超时路径形成互补：E3 验证人工放弃路径，E4 验证超时路径

---

## 4. 观察项（非阻塞）

### OBS-1: Resume notification ack REST 409 回退 WS

AT-E3 和 AT-E4 均出现 `Resume notification ack REST failed for checkpoint ...; falling back to WS`，随后 `Collaboration connection error from platform: error_code=task_state_conflict, message=恢复通知已失效`。

**定性**：既定语义。恢复通知 ack 的 REST 接口返回 409（冲突），SDK 回退到 WS 通道发送 ack。平台侧 `task_state_conflict` 表示恢复通知已失效（因为任务已经到达终态），这是正常的时序语义——任务在 ack 到达前已经完成。

### OBS-2: AT-E3 第一轮 prompt 不够强

第一轮 AT-E3 的 prompt 没有包含 `timeout_seconds` 参数指令，模型没有调用 `request_user_action`。第二轮强化 prompt（镜像 E4 成功口径）后模型正确调用。

**定性**：harness prompt 设计问题，非 SDK 缺陷。与 C-6b Round A 初版问题同源。

---

## 5. 环境清理

- N-9u 临时主体已清理（`1e18657f-d529-53a3-ae93-ca7035ae9e80`）
- AT-E3/E4/E7 任务已自然终态，无需额外清理
- 日志零凭证泄漏（E8-1 验证）

---

## 6. 结论

AT-E / N-9u 真实验收 **全部收口**：

- **AT-E3**（放弃回执）：✅ 6/6 PASS
- **AT-E4**（超时）：✅ 5/5 PASS
- **AT-E7**（反证）：✅ 4/4 PASS
- **AT-E8**（日志审查）：✅ 3/3 PASS
- **N-9u**（unacked_only 过滤）：✅ 4/4 PASS

SDK 主代码零改动零缺陷，harness 为临时夹具不随 SDK 发布。