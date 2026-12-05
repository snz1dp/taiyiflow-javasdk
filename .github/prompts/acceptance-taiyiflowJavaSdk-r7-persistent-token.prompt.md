# R-7 / R-7b 真实平台验收报告 — persistentToken 零配置回归（含 D-AUTH-BASE 缺陷修复）

- 日期：2026-12-05
- 环境：本机融合网关（`http://localhost`，用户通道 `/taiyi/composer`，xeai 通道 `/xeai` 挂网关根路径）；后端 taiyiflow-dev 本地部署；禁止直连后端，全部流量经网关。
- 被验对象：Java SDK PN-B 主体身份链路 + 本轮新增 `auth-base-url`（提交 `b747ee3`）。
- 凭证：root 账号 SSO 令牌经 `POST /xeai/logged/persistent_token` 真实签发 persistentToken（`data.ticket`）+ 专用 deviceId；换牌协议 `GET /xeai/sso/salt`（query 携带 URL 编码 persistent_token）→ SHA-256(deviceId+saltValue) Base64 → `POST /xeai/sso`（form：persistent_token/salt_ticket/alg/sign/device_id）。
- 结论：**R-7 + R-7b 共 7 项，7/7 PASS × 2 轮（run2/run3）**。前置发现并修复 1 个 SDK 真实缺陷 **D-AUTH-BASE**；run1 的 2 个 FAIL 均为 harness 预期口径错误（修正预期后复跑，SDK 零改动）。

## 1. 前置缺陷 D-AUTH-BASE（已修复，决策 A）

### 1.1 取证链

1. 手工协议探针：网关根地址 `http://localhost` 上 salt→sign→sso 全链路成功，whoami 确认换发 accessToken 为人类账号 root（`is_service_account=False`）——协议与凭证可用。
2. 路由事实（ingress admin 只读查询）：`xeai.2.anonymous` 路由含 `/xeai/sso` 前缀，挂**网关根路径**；用户通道 `/taiyi/composer/api/v1/xeai/sso/salt` 返回 302 跳登录页（ssoauth 拦截，路径不存在）。
3. Java 双探针复现（`AuthBaseProbe`）：
   - A：`WorkerAuth.persistentToken(...).authenticate("http://localhost/taiyi/composer")` → `AuthenticationFailureException: Persistent credentials were rejected (HTTP 401)`；
   - B：同凭证 `authenticate("http://localhost")` → SUCCESS。
4. 参照实现核对：Electron `authRequest.baseURL = 服务器根地址 + xeaiApiUrl(默认 /xeai)`；CLI `backend_base_url + auth_api_prefix(/xeai)`。Java SDK 把换牌拼在业务 baseUrl 上，与参照口径偏差。

### 1.2 定性与修复

- 定性：SDK 真实缺陷（网关部署下 persistentToken 形态换牌必然失败）；非环境/凭证问题。
- 决策（用户 2026-12-05 定案）：**A —— 新增可选 `auth-base-url`，缺省保持现状零行为变化**（与 service-base-url 同模式；不做自动推导）。
- 修复面（提交 `b747ee3`）：
  - `WorkerAuth.authenticate(baseUrl, authBaseUrl)` 重载：非空白 authBaseUrl 时初次换牌与 401 刷新均走该基址；空白回退业务 baseUrl；apiKey/jwt 静态形态忽略；`PrincipalCredentialWorkerAuth` 透传。
  - `DigitalWorker.Builder.authBaseUrl(...)` + `start()` 双参调用；`WorkerConfig` 追加组件（保留旧签名兼容构造器）；`DigitalWorkerMain` 透传。
  - starter：`taiyiflow.auth-base-url`（`TaiyiFlowProperties` + `DigitalWorkerAutoConfiguration`）。
  - 文档：`docs/deployment.md` 键树、`docs/digital-worker.md` 换牌基址节、`deploy/worker.yml` 注释。
- 单测 +6（双 HttpServer 反证：显式基址换牌与刷新零业务通道流量 / 空白回退 / 静态形态忽略 / principal 叠加透传 / yml 绑定与缺省 null / starter 装配透传与缺省）；全仓回归 **1080 tests BUILD SUCCESS**（1 skipped 为既有环境跳过）。

## 2. 验收矩阵（run2 / run3 均 7/7 PASS）

| 项 | 内容 | 结果 | 证据 |
|---|---|---|---|
| R-7b-1 | persistentToken 自报 `collaborationClientType("assistant")` | PASS×2 | `IllegalArgumentException`（人类账号形态仅允许 text/desktop/web/cli），零连接发起 |
| R-7b-2 | 自报 `agentbot` | PASS×2 | 同上，零连接发起 |
| R-7a | `auth-base-url=网关origin` 换牌 → ONLINE | PASS×2 | `WorkerState.ONLINE`；换牌走 `/xeai`（网关根），业务通道零换牌流量 |
| R-7b(ready) | ready principal == root 账号级 default 主体 | PASS×2 | `82a7756e-85a4-5404-8488-5defdbb75959`（见 §3 口径修正） |
| R-7c | 平台连接自报 client_type=text、挂 default 主体 | PASS×2 | `GET /api/v1/agent-principals/{default}` online_summary 含 `client_type=text` 连接 |
| R-7d | 真实 remote_task（flow cc0d4d2f，ask 模式）执行 | PASS×2 | `TaskExecutionState.SUCCESS`，平台任务终态 success |
| R-7e | 会话归属为平台人类默认解析（SDK 零注入） | PASS×2 | 会话 principal_id=`6626a576`（root desktop 终端主体），由平台按首帧 client_type=desktop 经 `resolve_human_principal` 解析（process.py:625-641），SDK 未传 principal_id |

## 3. 口径修正（run1 两个 FAIL 的定性，非 SDK 缺陷）

run1 预期"ready principal == desktop 终端主体（6626a576）"错误。后端权威口径：

- **WS 建连主体**（`service.py:1813` → `terminal_client_type_for`）：人类账号无凭证建连 → desktop kind；`client_type=text` 非终端别名、device_type 未传 → 主体终端值落**账号级 default**（82a7756e）。
- **会话归属**（`process.py:625-641` → `resolve_human_principal`）：SDK 不传 principal_id 时按首帧 `client_type=desktop` 解析 **desktop 终端主体**（6626a576）。

两者均为平台权威解析、SDK 零注入，与改造前行为一致——R-7"零配置回归"语义成立。harness 修正预期后 run2/run3 全过，SDK 零改动。

## 4. 遗留与清理

- 临时凭证文件（/tmp/tyf_pn5/pt、dev、加密 store）为本机临时目录产物，会话结束可清理；persistentToken 已在换牌中按后端轮换语义写入加密 store（EncryptedFileCredentialStore），未落入任何 workspace。
- 本轮未创建/修改任何平台主体或路由配置（ingress 仅只读查询）；remote_task 产生的 2 个测试会话为正常业务数据。
- P 系列真实验收进度：R-1/R-1b/R-2（PN-B）、R-4（PN-D）、R-7/R-7b（本轮）已收口；R-3（PN-C）、R-5（PN-A）仍待执行（以实施计划登记为准）。