# 验收报告：默认 flow 兜底真实平台冒烟（DF-0~DF-4）

- 日期：2026-12-03
- 被验对象：`cc68d7e feat(worker): 任务 payload 缺 flow_id 时的默认 flow 兜底（只补缺失，payload 显式 flow 始终优先）`
- 环境：本机融合网关用户通道 `http://localhost/taiyi/composer`（禁止直连后端）；后端 `../taiyiflow-dev` 进程 :7860 经网关代理
- 结论：**12/12 PASS × 2 轮（run2/run3），SDK 零改动零缺陷**

## 1. 验收范围与前置核实

| 项 | 取证 |
|---|---|
| 平台派发不带 flow_id 是否合法 | 后端 `ClientCollaborationTaskCreate.command_payload: dict[str, Any]`（schemas.py:4823）为自由字典，`create_and_dispatch_task` 不校验 flow_id —— 缺失 flow_id 的 remote_task 可正常创建并派发 |
| `/config default_flow_id` | 经网关实测 == 冒烟 Flow `cc0d4d2f-…ec361`（DF-0 前置断言，不成立即中止） |
| Flow 首帧白名单 | `GET /agents/flows/{id}/config` → `supported_client_types=["desktop","web"]`，harness 首帧自报 `desktop`（与 Electron 一致） |
| worker 建连凭证 | 网关用户通道 WS 不注入身份头（R-1b 既定口径），worker 采用 PN-B 双凭证叠加：SSO Bearer + assistant tyac- 独立头 `X-Taiyi-Principal-Credential`；REST 派发/查询走 root SSO（任务 owner=root，与 PnbSmoke R-2 同款） |

## 2. 用例矩阵与结果（run2 / run3 均 PASS）

| 用例 | 场景 | 断言 | 结果 |
|---|---|---|---|
| DF-0 | 前置 | `/config default_flow_id` == 冒烟 Flow | PASS |
| DF-1a | `defaultFlowId(USE_SERVER_DEFAULT_FLOW)` worker 上线 | ONLINE；start() 日志 `Default flow fallback resolved from /config: cc0d4d2f-…` | PASS |
| DF-1b | 平台派发 command_payload **无 flow_id** 的 remote_task | 任务 SUCCESS；handler 日志 `has no payload flow_id; falling back to default flow cc0d4d2f-…` | PASS |
| DF-1c | 回报 result_payload | 携带真实 session_id（run2: `914ff4d0-…`） | PASS |
| DF-1d | 会话归属 | `GET /sessions/{flow}/{session}` 会话真实存在于默认 flow 下 | PASS |
| DF-2a | `defaultFlowId(FLOW)` 显式兜底 + 无 flow_id 任务 | SUCCESS（run2 task `9941df9e-…`） | PASS |
| DF-2b | 会话归属 | 会话存在于显式兜底 flow 下 | PASS |
| DF-3a | 兜底故意指向不存在 flow（`00000000-dead-…`），payload 携带真实 flow_id | SUCCESS —— 证明兜底**绝不改写**平台派发值（若错误改写必然失败） | PASS |
| DF-3b | 会话归属 | 会话落在 payload flow 而非 bogus flow | PASS |
| DF-4a | 不配兜底 + 无 flow_id 任务（反证） | 任务 FAILED | PASS |
| DF-4b | 平台终态 | `status=failed`，`error_message` == `Agent session task requires flowId (payload flow_id is missing and no default flow is configured)` | PASS |
| DF-4c | 副作用 | 无 session 产生（fail-fast 在建立会话之前） | PASS |

## 3. 取证材料

- harness：`/tmp/tyf_dflow/DefaultFlowSmoke.java`（classpath 复用 `/tmp/tyf_pnb/cp.txt`，指向仓库各模块 `target/classes`，即 cc68d7e 编译产物）
- 日志：`/tmp/tyf_dflow/dflow-real-run2.log`、`dflow-real-run3.log`（各 12 PASS / 0 FAIL；已扫描无 tyac-/Bearer 凭证泄漏）
- run1 失败记录：`dflow-real-run1.log` —— 裸 SSO Bearer 建协同 WS 被 `connection.error` 拒绝（网关不注入身份头 + 后端 WS 拒绝非 tyac- 凭证，R-1b 已知口径），属 harness 凭证形态问题而非 SDK 缺陷；改用 PN-B 叠加层后通过

## 4. 缺陷与观察

- 缺陷：无（SDK 零改动）。
- 观察 OBS-DF-1：`WorkerAuth.apiKey(sso)` 单独经网关用户通道建协同 WS 必然失败（后端 `extract_principal_credential` 无 tyac- 即回落身份头，而网关不注入）。这是 PN-B 已定案的既定语义，非本次兜底改动引入；使用方文档已要求 tyac- 叠加（docs/digital-worker.md）。

## 5. 结论

`cc68d7e` 默认 flow 兜底四条语义（SERVER_DEFAULT 解析、显式兜底、payload 优先、无兜底 fail-fast）在真实平台端到端全部成立，含会话归属与平台终态回报对账；反证用例确认 fail-fast 不产生副作用。验收收口。