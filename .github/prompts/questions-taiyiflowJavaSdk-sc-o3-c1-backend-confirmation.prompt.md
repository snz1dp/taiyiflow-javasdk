# SC 系列后端确认问题清单（O-3 / C-1）

- 日期：2026-12-08
- 提交方：taiyiflow-javasdk（SC schedule-cancel 系列）
- 接收方：taiyiflow-dev 后端团队
- 关联计划：`plan-taiyiflowJavaSdk-schedule-cancel.prompt.md` §6 O-3/C-1（🔴 唯一需先确认项）
- 取证基线：taiyiflow-dev `feature/agent-loop-graceful-shutdown` 分支（2026-12-08 本地代码逐行核对）
- 优先级：🔴 阻塞 SC-B「离线取消兜底」批次开工；SC-A（模型/迁移/CRUD）、SC-C/D（SDK 事件与接线）不受阻塞
- 已定案、无需再确认：取消 REST 是否暴露给 tyac- 凭证——**否**（白名单外，人类账号专用，与协同任务取消入口 CurrentActiveUser 一致）

---

## 一、背景与取证事实（问题成立的前提）

SC 系列要为 schedule 执行记录补「取消」能力：账号发起取消 REST → 后端持久化 cancel 字段 → 经协同 WS 下发 `schedule_task.cancel` → worker 中断并回报 cancelled。设计时假设「worker 离线时取消请求持久化，重连后补投」作为兜底。**取证发现该兜底通道当前不存在**：

| # | 事实 | 代码位置（取证基线） |
|---|------|---------------------|
| F1 | 协同任务重连补投唯一数据源 `list_client_collaboration_tasks_for_reconnect` **只查 `ClientCollaborationTask` 表**；schedule 执行记录在 `ClientScheduleRunRecord` 表，完全不在覆盖范围 | `services/database/models/client_task/crud.py:522` |
| F2 | `_handle_fetch_recent_tasks`（`tasks.fetch_recent` → `tasks.recent`）仅按协同任务未终态（pending/dispatched/acknowledged/running）游标分页，无任何 schedule 分支 | `services/client/service.py:2846` |
| F3 | schedule 下发 `dispatch_schedule_task` 为「本地连接直发 → 僵尸连接摘除 → presence 检查 → Redis 广播」，**无持久化重投**；无 presence 时直接返回 False，事件即丢失 | `services/client/service.py:1554` |
| F4 | service.py 全文仅 `dispatch_schedule_task` 与 `_record_schedule_task_feedback`（:3088，回报消费）两个 schedule 方法，**无任何 schedule 重连补投 / recent 通道** | `services/client/service.py` 全文检索 |
| F5 | schedule run 记录 CRUD 已有 `list_client_schedule_run_records`（:1309）等查询，但仅供 REST 列表使用，未接入任何 WS 补投链路 | `client_task/crud.py:1309` |
| F6 | stale 回收 `fail_stale_schedule_run_records`（:1472）按「任务 timeout_seconds + 宽限」与 `timeout_minutes` 较大者把非终态记录标 `timeout`——是取消后 worker 无响应时唯一现存兜底 | `client_task/crud.py:1472` |

**连带失效的三处 SDK 侧设计假设**（已在 SC 计划中标注 BLOCKED）：
1. SC-B 步骤 1「下发失败不阻断，worker 重连补投兜底」；
2. D3=A「取消意图已持久化、重连后补投，stale 回收仅极端兜底」；
3. O-1「跨 owner 场景执行中断依赖补投」。

**后果**：若不补建通道，worker 离线期间发起的取消**永远送不达**；记录停留 running 直至 stale 回收标 `timeout`——「终态为 timeout 而非 cancelled」将从极端情况变为离线场景**常态**（O-2 连带影响，请产品方一并知悉）。

### 后端核实回执（2026-12-08，taiyiflow-dev）

- 核实分支：`feature/background-attention`（领先取证基线 4 个提交，差异为 `duration_ms` 回报消费、`device_name` 上报等，不影响下列结论）。
- 核实结论：**F1–F6 六条事实全部属实**，所引行号与当前代码一致。
- 路径更正：上表 `services/...` 在仓库中的实际路径前缀为 `src/backend/base/taiyiflow/`。

**事实补充**（下列路径均相对 `src/backend/base/taiyiflow/`）：

| # | 对应事实 | 补充 |
|---|---------|------|
| S1 | F3 | 派发返回 False 后，调用方 `services/schedule/router.py:365` 将执行记录置为 `failed`（「下发定时任务到客户端失败」）。现有派发缺口的后果是「记录直接失败」，而非「记录滞留」。 |
| S2 | F6 | 回收阈值自 `triggered_at` 起算，仅回收 pending / running 两种状态；任务配置了 `timeout_seconds` 时，阈值取「超时 + 300 秒」与 30 分钟中的较大者。 |
| S3 | F6 | 「唯一兜底」仅指客户端执行的 run；服务端执行的 run 在 `services/schedule/executor.py:68` 按任务超时另行收尾，不走该回收。 |

**答复 Q2 / Q3 时需一并处理的后端缺口**（原文未覆盖）：

| # | 缺口 | 位置 | 说明 |
|---|------|------|------|
| G1 | 回报状态映射无 `cancelled` | `services/client/service.py:3139` | `_record_schedule_task_feedback` 的 `task.status` 映射只有 running / success / failed / timeout；worker 回报 `status=cancelled` 或发送 `task.cancel` 事件均会落为 `running`。 |
| G2 | `cancelled` 状态没有写入方 | `services/database/models/client_task/model.py:437` | 状态值已定义，但后端没有任何代码写入它。 |
| G3 | 协议事件表未登记 schedule 事件 | `services/client/protocol.py:42` | `CLIENT_EVENT_REGISTRY` 中没有 `schedule_task.dispatch`。该表只校验客户端发往服务端的事件（`services/client/service.py:2699`），服务端下发不受影响；但若新增由客户端发起的 `schedule_runs.fetch_recent`，必须先登记，否则会被以 `unsupported_event` 拒绝。 |

---

## 二、O-3：schedule 离线补投能力缺失——是否补建、如何补建

### Q1（核心）：是否随 SC 系列补建 schedule 的重连补投通道？

- **选项 A（推荐）**：随 SC 系列补建。取消能力若无离线兜底，「取消」在 worker 重启/断线窗口内实质失效，与协同任务取消的可靠性口径不一致。
- **选项 B**：本期不补建，接受「离线取消停留 running → stale 回收 timeout」为既定语义。若选 B，请明确：
  - 该语义是否为产品可接受口径（O-2 后果知会）；
  - SDK 侧将把 SC-B 离线部分整体移出范围，SC-E 验收按「持久化成功 + 下发失败语义」降级断言，不承诺执行中断。

### Q2：若补建（Q1=A），通道形态选哪种？

- **选项 A**：新建独立事件对 `schedule_runs.fetch_recent` / `schedule_runs.recent`，数据源新增 `ClientScheduleRunRecord` 未终态查询（可仿照 `list_client_collaboration_tasks_for_reconnect` 的游标分页模式）。
  - 优点：与协同任务通道完全解耦，`tasks.recent` 契约零改动，旧 SDK 不受影响；
  - 代价：新增一对事件 + 一个 CRUD 查询 + SDK 侧新增消费分支。
- **选项 B**：把 schedule run 纳入既有 `tasks.recent` 数据源（混合返回，payload 加 `task_kind=schedule` 区分）。
  - 优点：SDK 复用既有 `fetchRecentTasks` 链路（CollaborationPlugin.java:448）；
  - 代价：改动既有通道契约，需确认 Electron/CLI/Python 各端对混合数据的兼容性；`tasks.recent` 的 status 过滤、游标语义需扩展。
- **SDK 侧倾向**：选项 A（独立事件），与「schedule 回报走 `task.*` 但记录表独立」的现状更一致，且避免波及已收口的协同任务补投验收。请后端定夺。

### Q3：补投范围——只补投「取消请求」还是补投全部未终态 schedule run？

- **选项 A**：仅补投「已持久化 cancel 字段且未终态」的记录（`schedule_task.cancel` 重发），最小改动，只服务取消语义。
- **选项 B**：补投全部未终态 schedule run（含漏掉的 `schedule_task.dispatch`），顺带修复 F3「无 presence 时派发事件丢失」的既有缺口。
  - 注意：选 B 涉及**派发重放的副作用边界**——需明确幂等口径（run_record_id 幂等？worker 已执行过的 run 重连后不得重放），与 AGENTS.md「状态未知不得重放副作用」约束对齐。
- **SDK 侧倾向**：本期先 A（取消补投），B 作为独立议题另行立项。请确认。

### Q4：补投触发时机与去重口径？

- 触发点建议：`connection.ready` 之后由 worker 主动 `schedule_runs.fetch_recent`（对齐协同任务 `tasks.fetch_recent` 模式，service.py:2684），还是后端 ready 后主动推送？
- 去重：worker 已收到过的 cancel_request_id 重复补投时，SDK 按 cancel_request_id 幂等丢弃——后端是否需要投递侧去重（如 cancel_delivered_at 标记），还是允许重复投递、由端侧幂等兜底（协同任务现行口径）？
- 分页/上限：是否沿用 `tasks.fetch_recent` 的 limit≤100 + updated_at/task_id 游标模式？

### Q5：批次与排期影响确认

- Q1=A 时，SC-B 需**新增补投批次**（工作量不止 cancel 字段透传），且 SC-A 的 CRUD 设计需预留补投查询（未终态 + cancel 字段过滤）。请后端给出：
  - 后端侧改动（事件对 + CRUD + ready 链路）预计随哪个分支/提交交付；
  - SDK 侧 SC-B 拆分为「在线取消」（不阻塞，可先行）与「离线补投」（待后端通道就绪）两个子批次是否认可。

---

## 三、C-1：外部确认项汇总（与 O-3 同源，需一并闭环）

| 编号 | 问题 | 状态 | 需要的答复 |
|------|------|------|-----------|
| C-1a | schedule 重连补投通道是否随 SC 系列补建（=Q1） | 🔴 待确认 | A/B 二选一；选 B 需产品知会 O-2 后果 |
| C-1b | 通道形态：独立 `schedule_runs.recent` vs 并入 `tasks.recent`（=Q2） | 🔴 待确认 | A/B 二选一 + 事件名/字段契约草案 |
| C-1c | 补投范围：仅取消 vs 含派发重放（=Q3） | 🔴 待确认 | A/B；选 B 需附幂等口径 |
| C-1d | 触发时机/去重/分页契约（=Q4） | 🔴 待确认 | 按 Q4 三小项逐条答复 |
| C-1e | 取消 REST 暴露给 tyac- 凭证 | ✅ 已定案否 | 无需答复（人类账号专用，白名单外） |

**闭环标准**：C-1a~d 有明确答复并回写 SC 计划 §6 后，SC-B 离线兜底子批次方可开工；答复前 SC-A/C/D 照常推进。

---

## 四、无需确认、仅知会的事项（🟢/🟡）

1. **O-1（🟡 SDK 侧验收取证）**：取消下发复用 `_find_local_worker_connection(owner_user_id, ...)`，worker 连接 owner 与 schedule 创建账号不一致时送不达（与 S-7 派发根因①同机制）。取消请求仍持久化、审计不丢；执行中断依赖 O-3 结论。已列为 SC-E 显式验收用例，不要求后端改动，仅知悉该边界存在。
2. **O-2（🟢 已定案不做）**：「取消后 N 秒无回报强制 cancelled」的延迟任务机制本期不做（D3=A）。但若 C-1a=B（不补建），timeout 终态将成为离线常态——该后果已并入 Q1 选项 B 的确认条件。
3. **O-4（🟢 可自证）**：`cancel_request_id`/`duration_ms` 走 WS 封套为白名单式消费（`_record_schedule_task_feedback`，S-7 duration_ms 同模式），旧后端静默忽略未知字段，向后兼容无破坏；SDK 单测补旧封套反证即闭环，无需后端改动。

---

## 五、建议答复格式

请后端团队按下列格式回复（可直接批注本文件）：

```
Q1: A / B（若 B：产品是否已知会 timeout 常态后果？）
Q2: A / B（若 A：事件名确认 schedule_runs.fetch_recent / schedule_runs.recent？）
Q3: A / B（若 B：幂等口径 = ？）
Q4: 触发 = worker 主动 fetch / 后端推送；去重 = 端侧幂等 / 投递侧标记；分页 = 沿用 tasks.fetch_recent 模式？
Q5: 后端交付分支/提交 = ？；SC-B 拆两子批次 = 认可 / 不认可
```

答复后由 SDK 侧回写 `plan-taiyiflowJavaSdk-schedule-cancel.prompt.md` §6（O-3/C-1 状态更新）与 §5（SC-B 批次范围调整），并在 AGENTS.md 计划文档索引登记。

---

## 六、后端答复（2026-12-08，taiyiflow-dev）

后端已逐条核实 F1–F6（结论见「一、后端核实回执」），答复如下。

```
Q1: A
Q2: A（事件名确认 schedule_runs.fetch_recent / schedule_runs.recent）
Q3: A
Q4: 触发 = worker 主动 fetch；去重 = 端侧幂等；分页 = offset/limit/total 偏移量分页（2026-12-08 更正，不沿用游标）
Q5: 后端交付分支 = 新开专用分支 feature/schedule-cancel；SC-B 拆两子批次 = 认可
```

### 逐项说明

- **Q1 = A**：随 SC 系列补建 schedule 的重连补投通道。
- **Q2 = A**：新建独立事件对，`tasks.recent` 的契约与数据源均不改动。
- **Q3 = A**：本期只补投「取消字段已持久化且未终态」的执行记录。派发重放不纳入本期，另行立项。
- **Q4**：
  - 触发：worker 收到 `connection.ready` 后主动发送 `schedule_runs.fetch_recent`，与协同任务的 `tasks.fetch_recent` 一致，后端不主动推送。
  - 去重：允许重复投递，由 SDK 按 `cancel_request_id` 幂等丢弃；后端不新增投递标记字段。
  - 分页（2026-12-08 更正）：偏移量分页，与 REST 列表接口一致，不沿用 `tasks.fetch_recent` 的游标。默认每页 20 条、上限 100 条，按 `cancel_requested_at` 加 `run_record_id` 从新到旧排序。
  - 已知限制：翻页期间若有记录变成终态，后面的记录前移，会有一页漏掉一条；期间新受理的取消会让记录后移，会重复返回一条。漏掉的那条仍未终态，worker 下次重连从 `offset=0` 拉取时可补上；重复由 SDK 按 `cancel_request_id` 幂等丢弃。
- **Q5**：
  - 后端改动放在新开的专用分支 `feature/schedule-cancel`（尚未创建），实施完成后再提供具体提交号。
  - 认可 SC-B 拆分为「在线取消」与「离线补投」两个子批次；「在线取消」不依赖补投通道，可先行。

### 事件契约草案（C-1b）

| 事件 | 方向 | payload |
|------|------|---------|
| `schedule_runs.fetch_recent` | 客户端 → 服务端（worker 角色） | `offset`（可选，缺省 0）、`limit`（可选，1–100，默认 20） |
| `schedule_runs.recent` | 服务端 → 客户端 | `runs`（记录数组）、`offset`、`limit`、`total`（符合条件的记录总数，不随 `offset` 变化） |

- SDK 按 `offset += len(runs)` 翻页，直到 `offset >= total` 或 `runs` 为空。

- `runs` 每项至少包含 `run_record_id`、`schedule_id`、`status`、`cancel_request_id`、`cancel_requested_at`、`updated_at`。
- 取消相关字段的命名以 SC-A 的取消字段设计为准；`runs` 每项建议与 `schedule_task.cancel` 的 payload 保持一致，SDK 侧即可复用同一处理分支。
- 两个事件都会登记到后端协议事件表（`CLIENT_EVENT_REGISTRY`），否则客户端发起的拉取请求会被拒绝。

### 附带变更：`tasks.recent` 也改为偏移量分页（2026-12-08）

为了与 `schedule_runs.recent` 保持一致，现有的 `tasks.fetch_recent` / `tasks.recent` 同步调整，事件名不变：

| 事件 | 方向 | payload |
|------|------|---------|
| `tasks.fetch_recent` | 客户端 → 服务端（worker 角色） | `offset`（可选，缺省 0，负数按 0）、`limit`（可选，1–100，默认 20）、`status`（可选，不变） |
| `tasks.recent` | 服务端 → 客户端 | `tasks`（任务数组，每项不变）、`offset`、`limit`、`total`（符合条件的任务总数，不随 `offset` 变化） |

- `cursor` 和 `next_cursor` 两个字段取消。
- SDK 按 `offset += len(tasks)` 翻页，直到 `offset >= total` 或 `tasks` 为空。
- 已知限制与 `schedule_runs.recent` 相同：翻页期间有任务变成终态会漏掉一条，下次重连从 `offset=0` 拉取时可补上。
- Java SDK 需同步修改 `CollaborationPlugin` 的续拉逻辑和 `CollaborationProtocolTest` 里带 `next_cursor` 的用例，否则只能拿到第一页（默认 20 条）。

### 一并纳入后端改动范围的两项

1. **补上 `cancelled` 终态的写入路径**：当前回报状态映射没有 `cancelled`，worker 回报取消会被记成 `running`（见「一、后端核实回执」G1、G2）。这是取消功能本身的前提，随取消字段落库一并实现。
2. **登记协议事件**：即上文的 `schedule_runs.fetch_recent` 与 `schedule_runs.recent`（G3）。

### 后续事项

- 后端改动在分支 `feature/schedule-cancel` 上实施中（阶段 1 已提交：`9afa4a76fa`）；全部完成后，再回填其余提交号。
- SDK 侧按「闭环标准」回写 SC 计划 §5、§6，并在 AGENTS.md 计划文档索引登记。
