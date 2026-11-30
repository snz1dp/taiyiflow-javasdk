# R5 边界验收报告（批次 3–5：AH–AL）

> 状态：**执行中**（2026-11-29 起）
> 前置：批次 1（AD 远程 CDP）与批次 2（AG 容器形态）已各自出报告并通过。
> 本报告按计划 §十 要求逐项记录"通过/失败/待环境"三态；本地单测通过不计入真实验收。

## 一、批次 3 进度总览

| 用例 | 状态 | 证据 |
|---|---|---|
| AH-1 首帧九字段快照 | ✅ 通过 | `/tmp/tyf_r5/b3/ah-run6.log`（TOTAL 32 PASS 32） |
| AH-2 client_instructions 目录供应 | ✅ 通过 | 同上；默认不扫 home/workspace，显式目录（instr-approved）供应、诱饵目录（instr-home-decoy）不泄漏 |
| AH-3 attach/resume 首帧不漂移 | ✅ 通过 | 同上；attach 复用原 run_id、resume 携带 checkpoint id/version，tools/skills 快照一致（null≡[]），resume 不重发 instructions |
| AI-1 长工具不误判（短 idle 推导） | ✅ 通过 | `/tmp/tyf_r5/b3/ai1-run9.log`（TOTAL 5 PASS 5）：idle=5s，工具声明 90s 实际阻塞 20s，executions=1、toolMillis=20003、state=DONE、模型回传真实 elapsed_ms=20003 |
| AI-2 tool-calls 对账（Outbox 补传） | ⏳ 待执行 | 需制造"已执行未回传"断连场景 |
| AI-3 notification.v1 闭环 | ⏳ 待执行 | 依赖平台侧产生通知事件 |
| AI-4 子任务取消契约 | ⏳ 待执行 | 依赖真实派单 + 平台 cancel |

## 二、缺陷修复记录

### D-CAP：能力快照名字形态不一致导致长工具被拒（AI-1 阻塞缺陷）

- **现象**：AI-1 run7 中工具执行 0 次，模型收到 `Tool is not present in the subtask capability snapshot`。
- **根因**（前后端代码双向核实）：
  - SDK 首帧 `available_tools` 按 Electron 口径上报客户端形态名 `c_local_r5_long_probe`（`ToolCatalog.clientToolNames`）；
  - 后端 `load_client_mcp_tool_meta`（taiyiflow-dev `services/mcp_tool/utils.py`）匹配 `c_{server}_{tool}` 后，`_dispatch_client_tool` 下发的 `function.name` 是**裸本地名** `r5_long_probe`；
  - `ToolDispatcher` 能力快照校验用裸名查只含 `c_local_` 形态的集合 → 误拒。
- **修复**：
  - `ToolCatalog` 新增 `localClientToolName`/`isLocalClientForm`；`visible()` 同时接受两种形态；
  - `ToolDispatcher.capabilityAllows()`：裸名命中或 `c_local_{裸名}` 命中即放行；null 仍为不限、空集仍全拒、无关名仍拒（不放宽安全）。
- **对照单测**：`ToolDispatcherTest` 新增 `capabilitySnapshotAcceptsClientFormOfBareLocalToolName`、`capabilitySnapshotStillRejectsUnrelatedClientFormNames`；既有 `capabilitySnapshotCannotBeBypassedByTakeoverHook` 保持通过。
- **回归**：`./mvnw test` 全仓通过（core 438 项含新增；BUILD SUCCESS）。
- **真实复验**：`./mvnw install` 后重跑 AI-1 → run9 5/5 全过。

### D-RETRY-TEST：retry 快照断言过时（顺带修复的测试缺陷）

- `AgentSessionRetryRepeatTest.retryPreservesExplicitClientTypeAndToolSnapshot` 仍按旧契约断言 `available_tools[0].name`，与 D-TOOLS 契约（定义移入 `client_mcp_servers`、`available_tools` 只携带派生名）冲突。已更新断言为 `c_local_server_side_tool` + `client_mcp_servers.local[0].name`，并校验 retry 与首帧一致。非产品缺陷。

## 三、遗留观察项

- **OBS-1（间歇零事件 + 看门狗超时）**：ai1-run5/6/8 出现首帧后 5–8s 内零流事件即触发 `Stream idle watchdog timed out`（executions=0）。run7/run9 同配置正常。初步归类为平台侧首事件延迟（模型思考期无 heartbeat 到达）与 5s 极短 idle 的叠加，非工具期误杀（AI-1 验收目标本身已通过）。后续若复现，需核对看门狗"注册工具时长下限"是否应在 run 开始即生效，而非仅在工具执行期生效；暂不阻塞批次 3。

## 四、环境口径

- 平台：本机 taiyiflow-dev（127.0.0.1:7861），直连后端（X-Credential-* 身份），flow `cc0d4d2f-bb23-49e0-9166-e9c9700ec361`。
- 验收程序：`/tmp/tyf_r5/b3/B3AhVerify.java`、`B3Ai1Verify.java`；日志 `ah-run6.log`、`ai1-run9.log`。
- 副作用控制：独立会话前缀 `r5-b3-`，探针工具无业务副作用。