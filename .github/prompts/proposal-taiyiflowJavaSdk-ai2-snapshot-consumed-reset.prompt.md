# Proposal: TaiyiFlow Java SDK — run_snapshot 新观察未重置 snapshotConsumed（D-AI2-CONSUMED，跨 SDK 对齐提案）

> **文档定位**：本提案由 Python SDK 仓（`../taiyiflow-pythonsdk`）Phase 17.8 补丁（2026-12-01，快照兜底死循环修复）的 Java 同源缺陷核对产出，编号 **D-AI2-CONSUMED**，沿用 R5 AI-2（D-AI2-SNAPSHOT）缺陷族命名。Python 侧已先行修复并回归验证；按 H1/M2 提案先例提交 Java 仓定案，Java 定案并实施后两侧语义保持一致，避免各自演化。
>
> **状态**：**双侧实施完成**（2026-12-02 Java 定案 D1=A 并实施）。Python 侧修复已完成（其权威计划 §17.8 补丁，全量 993 passed / Ruff / Mypy strict 全绿）。Java 侧按 §2.1 最小修复落地：`RunContext.update(StreamEvent)` 快照分支入口重置 `snapshotConsumed=false`；对照测试 `RunContextTest.freshSnapshotSupersedesConsumedOne` / `freshNonResumableSnapshotStillNotResumableAfterConsumedReset` + `AgentSessionRecoveryTest.reattachAfterConsumedResumeSeesFreshReadySnapshotAsRecoverable`（attach→resume 消费→断连→再 attach 冻结 ready 快照→close 落 DISCONNECTED 而非 DONE）。**反证已做**：临时撤销修复行后两个关键用例分别失败（`expected true but was false` / `expected DISCONNECTED but was DONE`），恢复后全仓回归 **864 项 0 失败 0 错误 1 跳过**。
>
> **基线**：Java `ee3571a`（缺口确认基线）；修复提交 `1db654b`（2026-12-02，已推送 origin/main）；Python 17.8 补丁完成后（`models.py` RunContext / `session.py` _produce）。
>
> **权威依据**：`../taiyiflow-dev` 后端 `services/agent_loop/events.py` `_run_snapshot`（attach 权威态：run_status + 最新 checkpoint）。本提案不涉及协议、事件、REST 契约变更，只修正客户端快照观察的消费时序。

---

## 〇、结论摘要

| 编号 | 缺口 | 严重度 | 现状 | 建议 |
|------|------|--------|------|------|
| D-AI2-CONSUMED | `RunContext.update(StreamEvent)` 收到新 run_snapshot 时不重置 `snapshotConsumed`，早前 resume 消费过的标志使后续 attach 的冻结 ready 快照误判不可恢复，close `run_finished=true` 错 settle DONE | 中（需 AUTO 恢复 + resume 后断连 + 再 attach 冻结 run 的组合时序；触发后丢失可恢复执行，静默假完成） | Java 存在；Python 同源缺陷已修复 | `update(StreamEvent)` 的 `isRunSnapshot()` 分支入口重置 `snapshotConsumed = false`（新观察取代旧观察）；可选加固：close 快照兜底分支限定 attach 模式（D1） |

**同源核对结论**（Python 17.8 补丁登记的两处缺陷，对照 Java `ee3571a` 逐行核查）：

- **缺陷①（resume 流权威 close 误入快照兜底 → 死循环）：Java 不存在。** `AgentSessionImpl.startExecution`（L603-605）在 `resume`/`restart` 模式入口即 `runContext.consumeSnapshot()`，resume 流 close 时 `isSnapshotResumable()` 已为 false，不会误入兜底。Python 因 `begin()` 重置时序不同采用了 attach 模式守卫，语义等价，无需 Java 跟随。
- **缺陷②（新 run_snapshot 不重置 consumed）：Java 存在，即本提案。**

---

## 一、现状与证据（Java `ee3571a`）

### 1.1 消费标志的三个触点

`taiyiflow-sdk-core/src/main/java/io/taiyiflow/sdk/core/session/RunContext.java`：

- **L48** `private boolean snapshotConsumed;`
- **L72** `begin(ChatRequest)` 重置为 false —— 仅新执行（chat/start/retry/repeat 模板路径）触发；
- **L155** `isSnapshotResumable()` = `snapshotCheckpointResumable && "ready".equals(snapshotRunStatus) && !snapshotConsumed`；
- **L160** `consumeSnapshot()` 置 true —— `AgentSessionImpl.startExecution` L603-605 在 resume/restart 模式调用。

### 1.2 缺口位置

`RunContext.update(StreamEvent)` **L124-141** 的 `isRunSnapshot()` 分支：

```java
} else if (event.isRunSnapshot()) {
    snapshotRunStatus = event.getRunStatus();
    JsonNode checkpoint = event.getSnapshotCheckpoint();
    snapshotCheckpointResumable = checkpoint != null && ...;
    // ← 此处未重置 snapshotConsumed
    ...
}
```

`update(ResumableCheckpoint, long)`（L236-245）与 `adoptExecution`（L224）同样不触碰快照字段。`buildAttachRequest`（AgentSessionImpl L459-467）走 `recoveryRequest("attach")`，**不调用 `runContext.begin()`**，因此 attach 路径没有任何机会重置 consumed。

### 1.3 触发链（可复现时序）

1. AUTO 恢复发现冻结 ready checkpoint → `resume(checkpoint)` → `startExecution` 消费快照（`snapshotConsumed=true`）；
2. resume 流异常断连（网络抖动 / watchdog / 服务端重启），run 在服务端仍冻结或再次冻结于 ready checkpoint；
3. `beginDisconnect` → AUTO `recover()` 探测 `isOriginalRunActive(session)` 为真 → `buildAttachRequest` attach（不 begin、不重置 consumed）；
4. 服务端 attach 首帧回放 `run_snapshot`（`run_status=ready` + ready checkpoint，后端 `_run_snapshot` 权威态）→ `update(StreamEvent)` 更新 snapshotRunStatus/snapshotCheckpointResumable，但 **consumed 仍为 true**；
5. attach 流 close `run_finished=true`（订阅结束，生产者未执行）→ `handleStreamClose` L1205 `isSnapshotResumable()` 返回 **false** → 落入正常完成分支 → **错 settle DONE**。

后果：可恢复的冻结执行被静默判定完成，Worker/调用方不再 resume，任务结果丢失。与 D-AI2-SNAPSHOT 修复前的「误判 DONE」同族，但触发面更窄（需要 resume 消费在先）。

### 1.4 Python 同源修复（已落地，供对照）

`src/taiyiagent/models.py` RunContext.update 的 `is_run_snapshot` 分支入口：

```python
elif event.is_run_snapshot:
    # A fresh snapshot is a new observation and supersedes any consumed
    # one; otherwise a stale snapshot_consumed=True (set when an earlier
    # resume began) would make a later attach's frozen ready snapshot
    # read as non-resumable and missettle DONE (Java d6aa402 parity).
    self.snapshot_consumed = False
    ...
```

回归用例（Python `tests/unit/test_protocol_robustness.py::test_fresh_snapshot_supersedes_consumed_one`）：

```python
context.update(_run_snapshot("ready", _ready_checkpoint()))
context.consume_snapshot()
assert not context.is_snapshot_resumable
context.update(_run_snapshot("ready", _ready_checkpoint()))  # 新观察
assert context.is_snapshot_resumable  # Java 现状：false（缺口）
```

---

## 二、建议修复

### 2.1 最小修复（推荐）

`RunContext.update(StreamEvent)` 的 `isRunSnapshot()` 分支入口加一行：

```java
} else if (event.isRunSnapshot()) {
    // D-AI2-CONSUMED：新快照是新的 attach 观察，取代任何已消费的旧观察；
    // 否则早前 resume 置位的 consumed 会让本次冻结 ready 快照误判不可恢复。
    snapshotConsumed = false;
    snapshotRunStatus = event.getRunStatus();
    ...
}
```

语义：**新观察取代旧观察**。consumed 的含义是「当前这份快照已被一次 resume 取代」；新快照到达即开启新一轮观察，旧消费记录失效。resume/restart 入口的 `consumeSnapshot()` 语义不变（其权威 close 仍不受快照兜底影响，缺陷①的防线保留）。

### 2.2 可选加固（D1 决策点）

`handleStreamClose` L1205 的快照兜底分支额外限定当前流为 attach 模式（Python 已实施该守卫）。Java 因 resume/restart 入口消费快照，正常时序下不需要；但作为纵深防御可防未来新增执行模式漏消费。**推荐 A：仅做 2.1 最小修复**，守卫不加（避免引入与 Java 现有消费时序冗余的第二套防线）；如 Java 维护者偏好双保险可选 B。

### 2.3 对照测试建议

- `RunContextTest`：`freshSnapshotSupersedesConsumedOne`（§1.4 用例直译）；
- `AgentSessionRecoveryTest`：AUTO「resume 消费 → 断连 → attach 冻结 ready 快照 → close」时序落 DISCONNECTED/恢复而非 DONE（Python 对照 `test_recovery.py::test_auto_attach_to_ready_snapshot_resumes_checkpoint` 的变体，前置一次 resume 消费）。

---

## 三、影响面与风险

- **不改协议**：run_snapshot 事件、close 语义、REST 契约均不变；只修正客户端观察消费时序。
- **行为收紧方向**：修复后原本错判 DONE 的场景改为可恢复（DISCONNECTED → resume），不会把原本正确 DONE 的场景改为恢复——resume/restart 入口消费快照的防线（缺陷①不存在的原因）保证权威 close 仍走正常完成。
- **回退**：单行改动，revert 即回退；无迁移成本。
- **Electron**：桌面端无 run_snapshot 消费标志机制（其 attach 恢复走独立链路），本提案不涉及 Electron 跟随；如桌面团队后续引入同构标志需同步该语义。

---

## 四、决策点

| 编号 | 问题 | 选项 | 推荐 |
|------|------|------|------|
| D1 | 修复范围 | A：仅 `update(StreamEvent)` 快照分支重置 consumed（最小修复）；B：A + close 兜底分支 attach 模式守卫（纵深防御） | **A**（Java 消费时序已防缺陷①，守卫冗余） |

**已定案（2026-12-02）：D1 = A（最小修复）**。Java 已实施并回归（864 项通过，含反证验证）；Python 已先行实施（A + 守卫，Python 因 begin() 时序需要守卫），两侧语义一致性以「新观察取代旧观察」为准。

---

## 五、来源与追溯

- Python 权威计划：`../taiyiflow-pythonsdk/plans/001-python-sdk-implementation.md` §17.8 补丁（含 Java 同源核对结论，2026-12-01）。
- 前序提案先例：`proposal-taiyiflowJavaSdk-cross-sdk-security-alignment.prompt.md`（H1/M2，已双侧实施）；`proposal-taiyiflowJavaSdk-ai2-attach-redispatch.prompt.md`（D-AI2-ATTACH 定性撤销后归档为观察项）。
- 缺陷族：R5 AI-2（D-AI2-SNAPSHOT，Java `d6aa402` 已修复 attach 冻结快照误判 DONE 的主路径；本提案是其消费时序的残留边界）。