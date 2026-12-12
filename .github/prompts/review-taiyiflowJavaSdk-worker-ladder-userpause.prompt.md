# Review: TaiyiFlow Java SDK — worker 恢复阶梯静默续跑用户暂停检查点缺陷（D-WORKER-LADDER-USERPAUSE）

> **文档定位**：缺陷审查 + 修复记录。2026-12-12 排查「SDK 与后端未对齐计划项」过程中发现的真实缺陷，已完成 SDK 侧修复与回归验证；后端侧无缺陷（resume 入口不拦截 user-paused 检查点属既定语义，由客户端守卫负责）。

## 0. 结论速览

| 编号 | 缺陷 | 定性 | 状态 |
|------|------|------|------|
| D-WORKER-LADDER-USERPAUSE | worker S-12 恢复阶梯对 `status=paused` 检查点直接 resume，缺少 `requiresUserResume` 守卫，可静默续跑用户手动暂停的运行 | 高（语义违背 + 真实可达） | **已修复**（提交 `f64e6c7`，2026-12-12） |
| OBS-BACKEND-PAUSED-IDS | 后端 `733ffc2791` 会话列表新增 `paused_session_ids`，SDK `SessionClient.list()` 返回原始 JsonNode 被动透传、无消费逻辑 | 低（信息性） | 无需 SDK 改动；后端提交信息提及「分组列表」但 `SessionGroupPage` 实际未加字段，属后端侧口径备注 |

## 1. D-WORKER-LADDER-USERPAUSE 缺陷详情

### 1.1 缺陷描述

`AgentSessionTaskHandler.runRecoveryLadder()`（S-12 有界恢复阶梯）在探测到可恢复检查点后，仅以 `isWaitingRecoveryCheckpoint()`（waiting/外部工具结果未齐）作为「不 resume」的唯一守卫，对其余检查点（含 `status=paused`）一律 `session.resume(checkpoint)`。**未检查 `requiresUserResume`**，导致用户手动暂停的运行可能被阶梯静默续跑。

### 1.2 触发链（真实可达）

1. worker 执行平台派发的任务（AgentSessionTaskHandler 真实模型执行）；
2. 用户从桌面（人类终端）手动暂停该会话 → 服务端落 `status=paused` + `requires_user_resume=true` + `pause_reason=user` 检查点，流上发 `agent_loop_checkpoint_created`（userPause）事件；
3. **竞态窗口**：若此刻 worker 流先断连（网络抖动/容器重启），会话进入 DISCONNECTED，userPause 流事件未达或后达；
4. 协同 WS 重连 `connection.ready` → `recoverDisconnectedSessions()` → 恢复阶梯启动；
5. `selectRecoveryCheckpoint()` 的 status 过滤含 `paused`，命中该检查点；
6. `isWaitingRecoveryCheckpoint()` 只拦 `waiting`，`paused` 漏过；
7. `session.resume(checkpoint)` → core `resume()` 的 `requireCheckpointResumeState()` 允许 DISCONNECTED、`validateCheckpoint()` 只校验 id/runId/sessionId 归属——**均不检查 requiresUserResume**；
8. 后端 resume 入口（`process.py:4694+`）只校验 `user_id` 与 origin 终端归属（worker 作为原发起终端时归属匹配放行），**不拦截 user-paused 检查点** → 运行被静默续跑。

### 1.3 对照口径（三侧取证）

| 侧 | 行为 | 取证 |
|----|------|------|
| **core 断连恢复路径** | 对 `isRequiresUserResume()` 检查点走 `pauseForUser()`（置 PAUSED，不 resume），语义正确 | `AgentSessionImpl.java:1380-1385`；测试 `AgentSessionRecoveryTest.autoReconnectStopsForRequiredUserResume` |
| **Electron 前端恢复** | 恢复前显式检查 `requires_user_resume`，命中置 `waiting_user_resume` 并跳过、上报 attention | `taiyiflow-electron/src/stores/assits/agent-loop-recovery.js:101,411` |
| **后端 resume 入口** | 只校验 user_id + origin 终端归属，不拦截 user-paused 检查点（守卫责任在客户端） | `taiyiflow-dev/src/backend/base/taiyiflow/processing/process.py:4740-4753`；全文件仅 1 处 `requires_user_resume` 且为事件透出非拦截 |

### 1.4 影响面

- **语义违背**：「用户暂停仅由用户显式 resume 解除」是平台既定语义（GS 系列、PN 系列、Electron 均遵循）；worker 静默续跑使人类用户的暂停意图被数字人运行时覆盖。
- **副作用风险**：用户暂停的目的常是阻断在途副作用（如审批中的写操作）；静默续跑可能触发用户意图阻止的动作。
- **可达性**：需「用户暂停 + worker 流断连」竞态窗口，概率低但真实存在（容器重启场景必现窗口）。

### 1.5 修复（已实施，提交 `f64e6c7`）

`AgentSessionTaskHandler.runRecoveryLadder()` 在 `isWaitingRecoveryCheckpoint` 守卫之后增加：

```java
if (checkpoint.isRequiresUserResume()) {
    // User-initiated pause (requires_user_resume): only an explicit
    // user resume may continue the run. The ladder must not silently
    // replay it (parity with core pauseForUser and Electron
    // waiting_user_resume). Leave the session DISCONNECTED; the
    // platform resume notification drives the continuation.
    log.info("Recovery ladder skips user-paused checkpoint {} for session {}: "
            + "waiting for explicit user resume", checkpoint.getId(), session.getSessionId());
    return;
}
```

阶梯退出后会话保持 DISCONNECTED，等待平台 resume 通知（`onResumeRequested → resumeAgentLoop`）驱动显式恢复——与 waiting 检查点的「平台驱动唤醒」语义一致。

### 1.6 回归测试

新增 `AgentSessionTaskHandlerTest.recoveryLadderSkipsUserPausedCheckpointUntilExplicitResume`（镜像 `recoveryLadderLeavesWaitingCheckpointToPlatformResume` 结构）：

- 检查点响应 `status=paused` + `requires_user_resume=true` + `pause_reason=user`；
- 断言：零 resume 调用、任务不落终态（`result.isDone()==false`）、会话保持 DISCONNECTED。

验证结果：
- `AgentSessionTaskHandlerTest` 71/71（70 旧 + 1 新）全绿；
- worker 模块 238 tests 全绿；
- **全仓 1306 tests BUILD SUCCESS 零失败**（collaboration 98 + core 713 + plugins 184 + browser 21 + worker 238 + starter 38 + examples 14）。

## 2. OBS-BACKEND-PAUSED-IDS 观察项

后端 `733ffc2791`（2026-12-12 14:33，`feature/agent-loop-graceful-shutdown`）：

- `ChatSessionPage` 新增 `paused_session_ids: list[str]`，只收录「用户手动暂停、等待继续且未过期」的会话（`status=paused` + `requires_user_resume=true` + 未过期；断网冻结不计入）；
- 新增 CRUD `select_user_paused_agent_loop_session_ids` + 单测 `test_read_agent_sessions_marks_only_user_paused_sessions`（4 场景：user-paused/network-frozen/expired/finished）。

**SDK 影响评估**：`SessionClient.list()` 返回原始 `JsonNode`，新字段被动透传、无消费逻辑，**无需 SDK 改动**。SDK 当前无「会话列表暂停标记」消费场景（worker 不渲染会话列表 UI）。

**后端侧口径备注**：提交信息称「客户端需要在会话列表与分组列表中标记暂停中的会话」，但实际仅 `ChatSessionPage` 加了字段，`SessionGroupPage`/`SessionGroupRead` 并未包含——若分组列表也需标记暂停会话，属后端侧待补项（非 SDK 问题）。

## 3. 关联文档

- 修复提交：`f64e6c7`（main，2026-12-12）
- 后端参照提交：`733ffc2791`（taiyiflow-dev `feature/agent-loop-graceful-shutdown`）
- 相关计划：`plan-taiyiflowJavaSdk-graceful-shutdown-recovery.prompt.md`（GS 系列，用户暂停语义权威来源）
- 相关审查：`review-taiyiflowJavaSdk-worker-disconnect-false-failure.prompt.md`（execute() 断连假失败，同属 worker 恢复语义）