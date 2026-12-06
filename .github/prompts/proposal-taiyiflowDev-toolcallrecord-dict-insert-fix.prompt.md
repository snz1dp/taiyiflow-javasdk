# 后端缺陷修复提案：D-TOOLREC-DICT — save_tool_call_record 共享 SA state 导致内置工具记录 INSERT 失败

- 提案日期：2026-12-05
- 提交方：Java SDK 团队（PN-C R-3 真实验收过程中发现并取证）
- 目标仓库：`taiyiflow-dev`（取证基线：分支 `feature/agent-loop-graceful-shutdown`，HEAD `ae599e0ac4`）
- 缺陷编号：**D-TOOLREC-DICT**（登记于 `acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md` §4）
- 严重度建议：**高**（服务端内置工具记录静默丢失 + `tool_call_status` 事件不发布；任务本体不受影响，但可观测性/审计/前端工具状态链路断裂）
- 状态：**已闭环**（2026-12-05 用户定案 D1=A / D2=是 / D3=是；后端已修复并回归，代码尚未提交；评审更正与实施记录见 §8；**SDK 侧复验 10/10 PASS，提案 §8.5 清单 5 项全部恢复为正式断言并通过，缺陷闭环**，见 `acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`）

---

## 1. 现象

服务端内置工具（`via_client=False`，如 `send_todo`、`list_collaboration_tasks`）执行后，工具调用记录**首次 INSERT** 抛：

```
psycopg.ProgrammingError: cannot adapt type 'dict'
```

连锁后果：
1. `mcp_tool_calls` 表无该工具记录（后续按 id 查询 404）；
2. `publish_agent_loop_tool_call_status` 未执行 → 前端/客户端收不到 `tool_call_status` 事件；
3. 关联 message 行缺失。

**不影响任务本体**：`send_todo` 的协同任务派发（dispatch）先于记录保存（save），todo 任务已真实创建并由目标主体执行成功（R-3 已验证任务终态 `success`）。R-4 的 REST `createTodo` 形态不经此工具记录路径，故此前未暴露。

## 2. 根因（已逐行核实 + 最小探针复现）

位置：`src/backend/base/taiyiflow/services/database/models/mcp_tool/utils.py` `save_tool_call_record`（196 行起，关键段 200–207 行）：

```python
async def save_tool_call_record(record: ToolCallRecord) -> ToolCallRecord:
    record = record.model_copy()                      # ← ① 浅拷贝
    ...
    if record.result is not None and not isinstance(record.result, str):
        try:
            record.result = orjson.dumps(record.result).decode("utf-8")   # ← ② dict→str
        ...
    session.add(record)                               # ← ③ 首次 INSERT 仍取 dict
```

机制链条（环境：`sqlmodel==0.0.18`，`pydantic>=2.10,<2.12.6`）：

1. **① `model_copy()` 浅拷贝共享 `_sa_instance_state`**：SQLModel 的 table 模型实例携带 SQLAlchemy `InstanceState`；Pydantic `model_copy()` 浅拷贝会把 `__dict__` 中的 `_sa_instance_state` 引用原样带到副本上，副本与原实例**共享同一个 SA state**。
2. **② dict→str 赋值只改 `__dict__`**：对副本 `record.result = <str>` 只更新 Pydantic `__dict__`；SQLAlchemy 的属性 instrumentation 以共享 state 中的 committed value 为准。
3. **③ flush 取 SA state 而非 `__dict__`**：`session.add(record)` 后 flush 从共享 state 读 `result`，仍为原始 **dict**；`result` 列是 `Column(Text)`（model.py 598 行），psycopg 无法适配 dict → INSERT 失败。

**最小探针证据**（R-3 取证时已运行）：
- `copy._sa_instance_state is orig._sa_instance_state` → `True`；
- dict→str 赋值后：`copy.__dict__['result']` 为 str，但 `sa.inspect(orig).attrs.result.value` 与 `sa.inspect(copy).attrs.result.value` **均为 dict**；
- 全新构造 `ToolCallRecord(...)` 直接赋 str → INSERT 正常。

**触发条件**：`result` 为非 str（dict/list 等）且走 `existed is None` 首次 INSERT 分支。调用侧 `_apply_action_response`（service.py 99 行起）将 `response.result` 原样赋给 `call_record.result`，服务端内置工具返回 dict 结果即命中。已存记录的 UPDATE 分支中 `values["result"] = record.result` 走 Core update 显式传值，取的是 `__dict__` 序列化后的 str，**不受此缺陷影响**——这解释了为何只有首次落表失败。

## 3. 影响面

- 所有 **dict 结果的服务端内置工具**（`via_client=False`）的记录落表与 `tool_call_status` 发布：`send_todo`、`list_collaboration_tasks` 等 P 系列协同工具，以及其他返回结构化结果的内置工具。
- 下游依赖工具记录/事件的功能：前端工具调用状态展示、按 tool_call_id 的结果查询、审计与对账。
- 客户端工具（`via_client=True`）路径的记录保存时机与结果形态不同，R-3/R-4 验收未见同类失败，但**同一函数同一浅拷贝语义**，建议一并回归。

## 4. 修复方案（三选一，推荐 A）

### 方案 A（推荐）：序列化后构造全新实例，脱离共享 SA state

在 `save_tool_call_record` 中，将 `record = record.model_copy()` 替换为**重建实例**：

```python
# 用字段值重建全新实例，确保不携带原实例的 _sa_instance_state
data = record.model_dump()
data.pop("_sa_instance_state", None)
record = ToolCallRecord.model_validate(data)
```

或更直接（避免 model_dump 对 datetime/Decimal 的往返损耗）：

```python
record = ToolCallRecord(**{
    k: v for k, v in record.__dict__.items()
    if k != "_sa_instance_state"
})
```

- 优点：改动最小（仅本函数入口一处）、语义清晰、不触碰 SA 内部 API；对已存 UPDATE 分支无影响（该分支只用副本字段值）。
- 注意点：重建后 `record` 与调用方传入实例解耦——当前函数本就返回副本且调用方（service.py 781/791/1184 行等）已按返回值使用，语义兼容；需确认无调用方依赖"传入实例被原地更新"（取证未见此依赖）。

### 方案 B：保留 model_copy，显式剥离/重置 SA state

```python
record = record.model_copy()
record.__dict__.pop("_sa_instance_state", None)
```

- 优点：一行修复。
- 风险：依赖 SQLModel 对缺失 state 的惰性重建行为（`__init__` 之外的路径），跨 sqlmodel 版本稳定性不如方案 A 显式重建；若采用需补版本兼容说明。

### 方案 C（根治，改动面大）：ORM 层 TypeDecorator

为 `ToolCallRecord.result` 列定义 dict/list→JSON 字符串的 `TypeDecorator`（process_bind_param 序列化、process_result_value 保持 str），删除函数内手工序列化。

- 优点：从根上消除"手工序列化与 SA state 不一致"这类问题，任何写入路径都安全。
- 代价：涉及模型列定义变更与全部读路径核对（`estimate_text_tokens`、UPDATE 分支、历史数据兼容），建议作为后续重构项而非本次热修。

**推荐决策**：本次按 **方案 A** 热修 + 回归测试；方案 C 登记为后续技术债。

## 5. 回归测试建议（必须覆盖）

1. **首插 dict 结果**：构造 `via_client=False`、`result={"task_id": ...}` 的 `ToolCallRecord`，调用 `save_tool_call_record` → 断言 INSERT 成功、回读 `result` 为 JSON str、`result_token_count` 已计算。
2. **事件发布**：同上场景断言 `publish_agent_loop_tool_call_status` 被调用（mock/spy）。
3. **反证保留**：修复前该用例应复现 `cannot adapt type 'dict'`（或 SA state 探针断言失败），证明用例真实覆盖缺陷。
4. **UPDATE 分支不回归**：已存 pending 记录 + dict 结果二次保存 → CAS 更新成功、result 为 str。
5. **端到端**：真实 `send_todo` 一轮 → `mcp_tool_calls` 有记录、`tool_call_status` 事件可达、按 id 查询 200。
6. **list/str/None 结果形态**：list 序列化正常；str 原样；None 不序列化。

## 6. 关联验收与 SDK 侧现状

- 发现场景：Java SDK PN-C R-3 真实验收（人类桌面 web chat → 服务端 `send_todo` → assistant/agentbot worker），run1 的 4 个 FAIL 全部同源本缺陷；harness 已改以平台协同任务列表 REST（`/api/v1/agents/client/collaborations?task_kind=todo`）权威提取 taskId，R-3 最终 22/22 PASS，**SDK 零改动零缺陷**。
- 后端修复落地后，SDK 侧可将 R-3 报告中降级为 OBS 的工具记录/`tool_call_status` 观察项恢复为正式断言复验（无需改 SDK 主代码）。
- 参考文档：
  - `taiyiflow-javasdk/.github/prompts/acceptance-taiyiflowJavaSdk-pnc-r3-real-platform.prompt.md` §4（缺陷登记与探针证据）
  - `taiyiflow-javasdk/.github/prompts/plan-taiyiflowJavaSdk-principal-notification-alignment.prompt.md`（P 系列计划）

## 7. 决策点（供后端团队定案）

| 编号 | 问题 | 选项 | 建议 |
|------|------|------|------|
| D1 | 热修方案 | A 重建实例 / B 剥离 state / C TypeDecorator | **A** |
| D2 | 方案 C 是否立项为后续重构 | 是 / 否 | 是（低优先级技术债） |
| D3 | 修复后是否通知 SDK 团队复验 OBS 项 | 是 / 否 | 是（R-3 观察项恢复断言） |

---

## 8. 后端评审与实施记录（2026-12-05）

### 8.1 定案

| 编号 | 定案 | 说明 |
|------|------|------|
| D1 | **A** | 仅采用方案 A 的第二种写法（过滤 `__dict__` 后用构造器重建），见 8.2 |
| D2 | **是** | 方案 C 已登记为低优先级技术债（`taiyiflow-dev/TODO.md`「待修复问题」一节） |
| D3 | **是** | 以本章节通知 SDK 团队复验，复验清单见 8.5 |

### 8.2 评审更正（后端实测，环境 sqlmodel 0.0.18 / pydantic 2.12.4 / SQLAlchemy 2.0.36）

根因与影响面的结论**成立**，已在后端环境用探针复现（SQLite 下同样失败，问题不在 psycopg）。以下三处需更正：

1. **方案 A 的第一种写法不可用**：`record.model_dump()` 后 `ToolCallRecord.model_validate(data)` 会抛校验错误——`result` 此时仍是原始 dict，过不了 `str` 校验；即使先剔除 `result`，`model_validate` 还要求 `client_ip`、`device_type`、`server_name`、`server_id` 四个必填字段，而它们不在原实例的 `__dict__` 中。
2. **方案 B 不可用**：删除 `_sa_instance_state` 后，副本再被赋值时 SQLModel 直接抛 `AttributeError: 'ToolCallRecord' object has no attribute '_sa_instance_state'`。
3. **根因表述**：共享的 SA 状态始终指向**原实例**，flush 组装 INSERT 参数时读取的是原实例的 `__dict__`；副本上改过的任何字段都不会进入 INSERT。原文「以共享 state 中的 committed value 为准」建议按此表述理解。

### 8.3 提案遗漏、已随本次一并修复的同源问题

- **`result_token_count` 首插未落库**：修复前即使是字符串结果，首次 INSERT 写入的 `result_token_count` 也是 NULL（调用方拿到的返回值是正确数字，库里为空）。
- **`tool_name` 截断首插不生效**：函数内的超长工具名截断同样发生在副本上，修复前不会进入 INSERT。

### 8.4 改动与验证

- 修复：`src/backend/base/taiyiflow/services/database/models/mcp_tool/utils.py` `save_tool_call_record` 入口，`model_copy()` 改为重建实例。
- 测试：`src/backend/tests/unit/services/database/test_mcp_tool_compatibility.py` 新增首插 dict / list / str / None 结果、`result_token_count` 落库、工具名截断、`tool_call_status` 事件发布、原实例不被改动、pending 记录回填 dict 结果（UPDATE 分支）等用例，并为原有首插用例补了 `result_token_count` 断言。
- 结果：该文件 15 项与 `test_agent_loop_execution_persistence.py` 22 项全部通过；`test_service_routing.py`、`test_builtin_command_tools.py`、`test_switch_to_agent_tools.py` 全部通过。ruff 无新增告警。
- 反证：换回修复前的代码，新增用例中有 5 项失败（dict、list、str 结果的词元计数、工具名截断、原有首插用例的词元计数断言），证明用例真实覆盖缺陷。

**未覆盖项**：

- 提案 §5 第 5 条端到端验证（真实 `send_todo` 一轮）**后端未执行**，由 SDK 团队复验时一并覆盖。
- 单测使用 SQLite，未在 PostgreSQL 环境实跑；psycopg 下的失败形态以本提案 §2 的取证为准。
- 同模式代码 `taiyiflow/services/database/models/message/crud.py` `_strip_message_table_watermark`（对表模型 `model_copy()` 后改字段）未做深入验证，**未纳入本次修改**。

### 8.5 SDK 复验清单（R-3 降级为 OBS 的观察项恢复为正式断言）

复验前需部署包含本次修复的后端版本（分支 `feature/agent-loop-graceful-shutdown`，代码尚未提交）。

1. 真实 `send_todo` 一轮后，`mcp_tool_calls` 表存在对应工具调用记录。
2. 客户端/前端能收到该调用的 `tool_call_status` 事件。
3. 按 `tool_call_id` 查询结果返回 200（不再是 404）。
4. 记录的 `result` 为 JSON 字符串，`result_token_count` 非空。
5. `list_collaboration_tasks` 等其他返回结构化结果的内置工具同样有记录。

---

## 9. SDK 侧复验结果（2026-12-05，缺陷闭环）

**复验结论：10/10 PASS，提案 §8.5 清单 5 项全部恢复为正式断言并通过；SDK 零改动零缺陷。D-TOOLREC-DICT 缺陷闭环。**

- 被验对象：taiyiflow-dev `d03ccdaa98`（fix(mcp_tool): 工具调用记录首插改为重建实例，修复内置工具字典结果入库失败），分支 `feature/agent-loop-graceful-shutdown`，本机融合网关部署。
- 复验报告：`acceptance-taiyiflowJavaSdk-toolrec-dict-fix-verify.prompt.md`（含 5 轮过程记录与证据）。
- 清单覆盖：#1 工具记录存在 / #2 tool_call_status 事件（attach 观察端）/ #3 按 id 查询 200 非 404 / #4 result 为 JSON 字符串且 result_token_count>0 / #5 list_collaboration_tasks 同形态全过。
- 关键口径定案（复验过程中新发现，已回填报告 §3）：
  1. `tool_call_status` 只进内存通道与 attach 订阅者、**不进发起端 SSE**（后端 `process.py:1384` 设计语义）——R-3 OBS 项不可达归因更正为通道语义而非缺陷；消费方需另开 attach 观察端。
     **（2026-12-06 更正：本条已失效。后端在分支 `feature/agent-loop-graceful-shutdown` 把通道内的 `tool_call_status` 全量回投发起端队列（`events.py` 的 `_bridge_to_origin`，后端提交 `592f5db65e`，仅单元测试验证、未做真实环境复验），发起端流上可直接观察到该事件，消费方不必另开 attach 观察端；SDK 零改动即正确消费，详见复验报告 §3-1 末更正。）**
  2. 事件 `result` 为 JSON 字符串（与 REST 记录同口径），消费方解析需兼容 TextNode。
  3. messageId/taskId 以 messages 列表 + message 级 tool-calls REST 权威提取。
- 遗留（与本缺陷无关，维持不变）：方案 C（TypeDecorator 根治）已登记低优先级技术债；同模式代码 `message/crud.py` `_strip_message_table_watermark` 未纳入本次修改。