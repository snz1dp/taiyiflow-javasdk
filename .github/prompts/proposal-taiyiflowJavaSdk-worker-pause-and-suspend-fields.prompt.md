# Proposal: TaiyiFlow Java SDK — Worker 显式暂停跨重连保持 + SuspendedToolCall 展示字段补齐（D-WORKER-PAUSE / D-SUSPEND-FIELDS，跨 SDK 对齐提案）

> **文档定位**：本提案由 Python SDK 仓（`../taiyiflow-pythonsdk`）两项已先行落地的对齐工作合并产出——Phase 22（2026-12-02，14.1 遗留 PAUSED 覆盖缺陷收口，其权威计划决策点 Q24=A/Q25=A）与 Phase 21.1（2026-12-02，后端 `839f34b7ed` 挂起调用展示字段跟进）。两项均为「Python 先行、Java 待跟随」登记项，按 H1/M2（`377dfac`）与 D-AI2-CONSUMED（`6f72f70`）提案先例合并为一份提交 Java 仓定案，避免碎片化提案。
>
> **状态**：**已定案并实施**（2026-12-02 提交提案；2026-12-03 用户定案 D1=A / D2=A / D3=A，Java 侧按推荐方案实施完毕，见 §六实施记录）。Python 侧两项均已实施并回归验证（Phase 21 后全量 1162 passed；Phase 22 后全量 **1165 passed / 49 deselected**，Ruff check/format、Mypy strict 全绿）。两侧语义一致。
>
> **基线**：Java `ce58518`（2026-12-02 缺口确认基线，逐行读码核实）；Python Phase 21 提交 `2311aba` + Phase 22 工作区改动（本文提交时待随批提交）。
>
> **权威依据**：`../taiyiflow-dev` 后端 `api/v1/schemas.py` `SuspendedToolCallResponse`（L1572-1590）、`api/v1/endpoints.py` waiting 列表（L505-533）与详情（L569-600）端点、`services/agent_loop/tool_results.py` `serialize_suspended_tool_call`（L482-505）/`load_session_titles`/`load_requesters`（L438-479）、`services/agent_principal/service.py` `default_kind_for_account`（L251-253）。D-WORKER-PAUSE 不涉及协议变更；D-SUSPEND-FIELDS 是后端已上线响应字段的客户端建模补齐，不新增端点。

---

## 〇、结论摘要

| 编号 | 缺口 | 严重度 | Java 现状（`ce58518`） | 建议 |
|------|------|--------|------|------|
| D-WORKER-PAUSE | `WorkerRuntime.online()` 只判 `terminated` 不判暂停：`DigitalWorker.pause()` 后协同连接就绪（首连晚到/断线重连）经 `onConnectionReady → runtime.online()` 无条件翻回 ONLINE 并恢复接单，违背用户显式暂停意图 | 中（暂停语义被静默破坏；对运维排空/维护窗口场景是正确性缺陷） | 存在（两个触点，见 §1.2） | `WorkerRuntime` 增显式 `paused` 标志：`online()` 守卫、`pause()` 置位、`resume()` 清位（D1）；可选公开只读 `paused()`（D2） |
| D-SUSPEND-FIELDS | `SuspendedToolCall` record 未建模后端 `839f34b7ed` 新增的 `session_title`/`requester_user_id`/`requester_name`/`requester_kind` 四个可空展示字段，waiting 列表与详情响应中这些字段被静默丢弃 | 低（纯展示信息缺失，不影响审批/回填正确性；但审批 UI/CLI 无法展示「哪个会话、谁发起的」） | 存在（record 15 个组件均无这四个字段） | record 增四个可空组件并在 `from(JsonNode)` 解析；`requester_kind` 保持 `String` 不做枚举（D3） |

两项互相独立、可分别定案；合并提交仅为减少提案碎片。Electron 侧：无 Worker 常驻暂停面（D-WORKER-PAUSE 不涉及）；审批面板已消费全部四字段（`src/components/ToolApprovalPanel.vue` L161-166、`src/api/tool-approval.js`），D-SUSPEND-FIELDS 无需 Electron 跟随。

---

## 一、D-WORKER-PAUSE：Worker 显式暂停跨重连保持

### 1.1 语义预期

`DigitalWorker.pause()` 表达的是**用户显式意图**：在用户调用 `resume()` 之前不接新任务。协同连接的重连/首连就绪是**传输层事件**，不应解除该意图；重连后的对账动作（Outbox 补传 `flushReports()`、断连会话恢复轮 `recoverDisconnectedSessions()`、waiting 收养）不是接新任务，应照常执行。

### 1.2 Java 缺口位置（`ce58518` 逐行核实）

`taiyiflow-sdk-worker/src/main/java/io/taiyiflow/sdk/worker/WorkerRuntime.java`：

**触点①：`online()` 无暂停守卫（L38-45）**

```java
void online() {
    synchronized (monitor) {
        if (!terminated) {
            acceptingTasks = true;
            state = activeTasks == 0 ? WorkerState.ONLINE : WorkerState.BUSY;
        }
    }
}
```

`pause()`（L47-54）仅置 `acceptingTasks=false; state=PAUSED`，不留任何「显式暂停」记录；`resume()`（L56-58）直接委托 `online()`。因此 `online()` 无法区分「连接就绪的例行上线」与「用户显式恢复」。

调用点：`DigitalWorker.java` L255-260 `onConnectionReady`：

```java
.onConnectionReady(payload -> {
    flushReports();
    agentSessionTaskHandler.recoverDisconnectedSessions();
    runtime.online();          // ← 暂停期间重连就绪：无条件翻回 ONLINE
    readyLatch.countDown();
})
```

**触点②：任务完成回调的状态重算（L167-174 `completeTask()`）**

```java
private void completeTask() {
    synchronized (monitor) {
        activeTasks--;
        if (!terminated) {
            state = acceptingTasks ? WorkerState.ONLINE : WorkerState.PAUSED;
        }
        monitor.notifyAll();
    }
}
```

此触点在触点①发生后才有破坏性：暂停期间在途任务跑完时 `acceptingTasks` 本应为 false（保持 PAUSED，这一支本身正确）；但若重连已把 `acceptingTasks` 翻回 true，完成回调会把状态进一步固化为 ONLINE。**根因在触点①**——只修 `onConnectionReady` 调用点（跳过 online）治标不治本，任何未来新增的 `online()` 调用点都会复现。

### 1.3 触发链（可复现时序）

1. Worker 在线运行，用户调用 `pause()` → `acceptingTasks=false`、`state=PAUSED`、`taskExecutor.pauseAll()`；
2. 协同 WS 断线重连（网络抖动/服务端重启），或首次 `start()` 时连接就绪晚于 `pause()`；
3. `onConnectionReady` 触发 → `runtime.online()` 只判 `!terminated` → `acceptingTasks=true`、`state=ONLINE`；
4. 平台派发新任务 → `submitWithHandle` 放行 → **暂停中的 Worker 静默恢复接单**。

后果：运维以为 Worker 已暂停（排空/维护窗口），实际仍在执行平台任务；`state()` 观察值也随之失真。

### 1.4 Python 同源修复（已落地，供对照）

`src/taiyiagent/worker/worker.py` `WorkerRuntime`（Phase 22，Q24=A/Q25=A）：

```python
def online(self) -> None:
    # An explicit pause survives reconnects: connection-ready must not
    # silently resume accepting tasks (Phase 22).
    if not self._terminated and not self._paused:
        self._accepting = True
        ...

def pause(self) -> None:
    if not self._terminated:
        self._accepting = False
        self._paused = True
        self._state = WorkerState.PAUSED

def resume(self) -> None:
    if not self._terminated:
        self._paused = False
        self.online()
```

要点：
- `_paused` 是独立于 `_accepting` 的**意图标志**，仅 `resume()` 清除；`drain()` 内部 `pause()` 同样置位（排空后保持暂停直到显式 resume，与 Java `drain→pause` 语义一致化）；
- `aclose()` 后 `terminated` 拒绝一切复活（含 resume），既有语义不变；
- 任务完成回调 `_complete` 按 `_accepting` 三态重算（BUSY/ONLINE/PAUSED），Python 此处原本正确，无需改；
- 重连后的 Outbox 补传/死信对账/断连恢复轮**不受影响**（它们在 `online()` 之前独立执行）；
- 公开只读属性 `paused`（Q25=A），`health_status()` 字段不变，`DigitalWorker` 公开 API 不变。

回归用例（Python `tests/unit/test_worker_runtime.py`，3 个新增）：
- `test_explicit_pause_survives_reconnect_ready`：pause → 模拟重连 ready → 状态保持 PAUSED、dispatch 拒绝 → resume 后恢复接单；
- `test_pause_holds_when_inflight_task_completes`：暂停期间在途任务完成不翻转状态；
- `test_runtime_pause_flag_guards_online_and_resume`：标志与 drain/aclose/terminated 交互。

### 1.5 建议 Java 修复

`WorkerRuntime` 最小改动（与 Python 语义一一对应）：

```java
private boolean paused;   // 显式用户暂停意图，仅 resume() 清除

void online() {
    synchronized (monitor) {
        if (!terminated && !paused) {
            acceptingTasks = true;
            state = activeTasks == 0 ? WorkerState.ONLINE : WorkerState.BUSY;
        }
    }
}

void pause() {
    synchronized (monitor) {
        if (!terminated) {
            acceptingTasks = false;
            paused = true;
            state = WorkerState.PAUSED;
        }
    }
}

void resume() {
    synchronized (monitor) {
        if (!terminated) {
            paused = false;
        }
    }
    online();
}
```

`completeTask()`/`drain()`/`offline()`/`submitWithHandle()` 均不需要改：`drain→pause` 自动置位；`offline` 置 `terminated` 后 paused 无关紧要；完成回调按 `acceptingTasks` 重算在触点①修复后自然正确。`DigitalWorker.pause()/resume()` 调用面不变。

可选（D2）：公开 `boolean paused()`（synchronized 读），供健康探针/测试观察；不建议给 `healthStatus` 面板契约加字段。

### 1.6 对照测试建议

`WorkerRuntimeTest`（现有 `pauseRejectsNewWorkAndDrainWaitsForInflightTasks`、`offlineIsTerminalAndCannotBeRevivedByLateReady` 风格直译）：
- `explicitPauseSurvivesLateOnline`：pause → online()（模拟重连 ready）→ `state()==PAUSED`、`submitWithHandle` rejected → resume() → ONLINE 接单；
- `pauseHoldsWhenInflightTaskCompletes`：submit 长任务 → pause → 任务完成 → 仍 PAUSED；
- `resumeAfterOfflineIsNoop`：offline 后 resume 不复活（terminated 优先）。

`DigitalWorker` 层面如有协同 fake 连接夹具，可加「pause → 重连 ready → dispatch 拒绝」端到端对照（Python `test_explicit_pause_survives_reconnect_ready` 即此形态）。

---

## 二、D-SUSPEND-FIELDS：SuspendedToolCall 展示字段补齐

### 2.1 后端契约（权威）

后端 `839f34b7ed`（feat(notification): 挂起工具调用返回会话标题与申请用户显示名、主体类型，按页批量查询不逐行取数）为 `GET /api/v1/run/tool-calls/waiting` 与 `GET /api/v1/run/tool-calls/{run}/{call}` 共用的 `SuspendedToolCallResponse` 增加四个可空字段（`api/v1/schemas.py` L1576-1583）：

| 字段 | 类型 | 语义 | null 条件 |
|------|------|------|-----------|
| `session_title` | `str \| None` | 所属会话标题 | 会话无标题 |
| `requester_user_id` | `str \| None` | 发起该工具调用的用户 id（`record.user_id` 直出） | 记录无 user_id |
| `requester_name` | `str \| None` | 申请用户显示名，服务端回退链 display_name → username → userid | 用户已不存在 |
| `requester_kind` | `str \| None` | 申请用户主体类型：人类账号 `desktop`、服务账号 `agentbot`（`default_kind_for_account`，与执行入口同口径） | 用户已不存在 |

注意两点口径（`load_requesters` docstring，`tool_results.py` L450-456）：
- `requester_kind` 取**账号默认类型**而非主体表反查（同一账号可同时挂 desktop/assistant 主体，运行记录不存主体类型）；
- `requester_kind` 字符串值随后端主体口径演进（`68944120f6` 已把 `virtual_person` 改名 `agentbot`，`038224f83d` 拆分 desktop 终端），**客户端不应做枚举封闭**。

`ResolvedToolCallResponse` 继承同 schema（resolved 列表同样携带），但 resolved 列表两侧 SDK 均未纳入客户端面（Python Q23=B 口径），本提案不涉及。

### 2.2 Java 缺口位置（`ce58518`）

`taiyiflow-sdk-core/src/main/java/io/taiyiflow/sdk/transport/rest/SuspendedToolCall.java` L20-25 record 组件与 L60-68 `from(JsonNode)` 均无这四个字段——响应中的字段被静默丢弃。消费方（`AgentSessionTaskHandler.adoptWaitingTask` L191-201 只用 sessionId/runId/callId；审批示例 `ToolSuspendApproval`）当前不依赖展示字段，故无正确性影响，但 CLI/上层应用无法呈现「哪个会话、谁发起的」。

### 2.3 Python 同源实施（已落地，供对照）

`src/taiyiagent/models.py` `WaitingToolCall`（Phase 21.1，提交 `2311aba`）：

```python
session_title: str | None = None
requester_user_id: str | None = None
requester_name: str | None = None
requester_kind: str | None = None   # plain str，前向兼容未来 principal kind
```

WireModel 入站前向兼容，未知值不拒绝。回归用例 `tests/unit/test_suspended_client.py`（waiting 列表 fixture 含 `"session_title": "报销审批会话"`、`"requester_kind": "agentbot"` 等，断言四字段透传；缺省时为 None）。

### 2.4 建议 Java 修复

record 增四个可空组件（建议插在 `sessionId` 后与 `toolName` 后，与后端 schema 字段序一致）：

```java
public record SuspendedToolCall(String runId, String callId, String sessionId, String sessionTitle,
                                String flowId, String toolName,
                                String requesterUserId, String requesterName, String requesterKind,
                                String status, String correlationId, ...) {
```

`from(JsonNode)` 对应加 `text(node, "session_title")`、`text(node, "requester_user_id")`、`text(node, "requester_name")`、`text(node, "requester_kind")`（既有 `text()` helper 对非文本/缺失返回 null，天然满足可空语义）。`requesterKind` 保持 `String`，不建枚举、不做值校验（D3）。

**兼容性说明**：record 组件追加是**源码不兼容变更**（canonical 构造器签名变化）。仓内 `new SuspendedToolCall(` 仅 `from()` 一处（已核实），测试均走 `from(JsonNode)`，无外部构造点；对外部用户，该 record 按文档口径是「响应视图」而非构造入口，风险低。如 Java 维护者顾虑二进制兼容，可选 D3=B 保留旧构造器委托新 canonical（不推荐——响应视图 record 无此必要，徒增维护面）。

### 2.5 对照测试建议

`SuspendedToolCallClientTest`：`WAITING_CALL` fixture 增四字段（如 `"session_title":"报销审批会话","requester_user_id":"u9","requester_name":"张三","requester_kind":"agentbot"`），`listWaitingSendsPagedQueryAndParsesTally` 增四断言；另加一条「字段缺省 → 四 getter 均 null」用例（旧 fixture 即是，可直接复用断言）。未知 `requester_kind` 值（如 `"future_kind"`）应原样透传不抛错。

---

## 三、影响面与风险

- **D-WORKER-PAUSE**：行为收紧方向——原本「暂停被重连静默解除」的场景改为保持暂停；正常在线 Worker（未 pause）的 `online()` 行为不变；`drain()` 后保持暂停直到显式 resume（与 Python 一致；Java 现状 drain 后重连同样会复活接单，属同一缺陷面）。单标志改动，revert 即回退，无迁移成本。不改协议、不改 `DigitalWorker` 公开 API。
- **D-SUSPEND-FIELDS**：纯增量建模，不改请求、不改端点、不改既有字段解析；旧后端（未上线 `839f34b7ed`）响应缺字段 → 四 getter 为 null，天然向后兼容。record 构造器签名变化见 §2.4 兼容性说明。
- **Electron**：两项均无需跟随（无 Worker 暂停面；审批面板已消费四字段）。

---

## 四、决策点（2026-12-03 已定案）

| 编号 | 问题 | 选项 | 定案 |
|------|------|------|------|
| D1 | D-WORKER-PAUSE 修复方案 | A：`WorkerRuntime` 显式 `paused` 标志（online 守卫 + pause 置位 + resume 清位，§1.5）；B：仅 `DigitalWorker.onConnectionReady` 判状态跳过 online（修不彻底，未来新增 online 调用点复现）；C：维持现状仅文档声明 | **A**（2026-12-03 用户定案；Python Q24=A 同口径，语义对照 §1.4） |
| D2 | 是否公开 `paused()` 只读观察 | A：公开（健康探针/测试可用，不动 healthStatus 契约）；B：不公开（包内可见即可） | **A**（2026-12-03 用户定案；Python Q25=A 同口径。注：`WorkerRuntime` 为包私有 final 类，getter 按包内可见实现，与 `state()`/`activeTasks()` 同口径；`DigitalWorker` 公开面不加字段） |
| D3 | D-SUSPEND-FIELDS 建模方式 | A：record 追加四组件 + `from()` 解析，`requesterKind` 保持 String；B：A + 保留旧 canonical 构造器委托（二进制兼容顾虑时） | **A**（2026-12-03 用户定案；仓内无外部构造点；响应视图 record 无二进制兼容承诺负担） |

Java 已按定案实施（§六）；Python 已先行实施完毕，无需再改动。

---

## 五、来源与追溯

- Python 权威计划：`../taiyiflow-pythonsdk/plans/001-python-sdk-implementation.md` §Phase 22（含 Java 同源核对与 Q24/Q25 决策表，第 15 节）、§21.1（`WaitingToolCall` 四字段，Java 缺口登记）。
- 前序提案先例：`proposal-taiyiflowJavaSdk-cross-sdk-security-alignment.prompt.md`（H1/M2，双侧已实施）；`proposal-taiyiflowJavaSdk-ai2-snapshot-consumed-reset.prompt.md`（D-AI2-CONSUMED，双侧已实施）。
- 后端提交：`839f34b7ed`（展示字段）、`68944120f6`（agentbot 改名）、`038224f83d`（desktop 终端拆分）；Python 对应提交 `2311aba`（Phase 21）+ Phase 22 随批提交。
- Electron 消费证据：`src/api/tool-approval.js` L12、`src/components/ToolApprovalPanel.vue` L161-166。

---

## 六、Java 实施记录（2026-12-03，D1/D2/D3 = A/A/A）

### 6.1 代码改动

**D-WORKER-PAUSE（`taiyiflow-sdk-worker`）**：`WorkerRuntime.java` 按 §1.5 落地——新增 `private boolean paused` 意图标志；`online()` 守卫 `!terminated && !paused`；`pause()` 置位；`resume()` 先在 monitor 内清位（terminated 时不清）再委托 `online()`；新增包内可见 `boolean paused()` 只读观察（D2=A，`WorkerRuntime` 为包私有类，与 `state()`/`activeTasks()` 同口径，`DigitalWorker` 公开面与 healthStatus 契约不变）。`completeTask()`/`drain()`/`offline()`/`submitWithHandle()` 未改动：`drain→pause` 自动置位（排空后保持暂停直到显式 resume），完成回调按 `acceptingTasks` 重算在触点①修复后自然正确。

**D-SUSPEND-FIELDS（`taiyiflow-sdk-core`）**：`SuspendedToolCall.java` record 追加 `sessionTitle`（`sessionId` 后）与 `requesterUserId`/`requesterName`/`requesterKind`（`toolName` 后）四个可空组件，`from(JsonNode)` 对应 `text()` 解析（缺失/非文本 → null，旧后端天然向后兼容）；`requesterKind` 保持 String 不做枚举封闭（D3=A）；javadoc 登记字段语义、回退链与后端提交号。仓内 `new SuspendedToolCall(` 仅 `from()` 一处，无其他构造点需要跟随。

### 6.2 对照测试

- `WorkerRuntimeTest` 新增 3 个（§1.6 全部落地）：`explicitPauseSurvivesLateOnline`（pause → online 模拟重连 ready → PAUSED 保持 + submit 拒绝 + paused() 观察 → resume 恢复接单）、`pauseHoldsWhenInflightTaskCompletes`（暂停期间在途任务完成不翻转状态）、`resumeAfterOfflineIsNoop`（offline 后 resume 不复活）；7 → 10 用例。
- `SuspendedToolCallClientTest`：`WAITING_CALL` fixture 增四字段（`报销审批会话`/`u9`/`张三`/`agentbot`），`listWaitingSendsPagedQueryAndParsesTally` 增四断言；`anyModeCallWithoutTallyParses` 增「字段缺省 → 四 getter 均 null」断言；新增 `unknownRequesterKindPassesThroughUnchanged`（`future_kind` 原样透传不抛错）；9 → 10 用例。

### 6.3 验证与文档

- 全仓 `./mvnw -B -ntp test`：**BUILD SUCCESS，954 tests（Failures 0 / Errors 0 / Skipped 0）**，全部 8 个模块 SUCCESS。
- 文档同步：`docs/digital-worker.md`（pause/resume 显式暂停跨重连保持语义）、`docs/execution-control.md`（SuspendedToolCall 四展示字段口径）、`AGENTS.md` 文档索引状态更新；Python 侧计划/AGENTS 的「待定案」表述同步更新为已定案已实施。
- Python 无需改动（Q24/Q25 与 D1/D2 同口径，Phase 21.1 四字段与 D3 同口径），两侧语义核对一致。