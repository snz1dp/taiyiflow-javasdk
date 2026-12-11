# XD-B2 网关 302 形态真实平台验收报告（2026-12-12，本机融合网关）

- **被验对象**：XD-B2 口径补强（2xx 非 JSON + 302 登录跳转判凭证失效），工作树当前版本
- **触发背景**：用户告知「302 的形态在网关已准备好」。XD-B1（2026-12-10）取证时本机网关**无 302 形态**，故 §7.3 曾定案「302 判定不实现」；本次网关形态已变，重新取证并补齐真实验收，闭合 N-2 的另一半敞口。
- **环境**：本机融合网关 `http://localhost/taiyi/composer`（业务）+ `http://localhost`（auth-base，D-AUTH-BASE 口径）
- **凭证**：root 账号平台会话令牌经 `POST /xeai/logged/persistent_token`（**form 编码** `device_id`）真实签发验收专用 persistentToken + 专用 deviceId，0600 临时文件注入，验收后删除
- **结论**：**15/15 PASS × 2 轮**；发现并修复 **1 个本次改动自引入的回归**（D-XD302-CANON）；全仓 **1272 tests BUILD SUCCESS** 零失败

## 1. 网关形态重新取证（推翻 XD-B1 第 3 条）

业务端点伪造 Bearer / 无 Authorization：

| # | 请求形态 | XD-B1（12-10） | **本次（12-12）** |
|---|---------|---------------|------------------|
| A | 无 Authorization + Accept `*/*` | 200 text/html 登录页直出 | **302** → `/login/index.html?...&token=<REDACTED>` |
| B | 伪造 Bearer + Accept `application/json` | 401 JSON | 401 JSON（不变） |
| E | 伪造 Bearer + Accept `*/*` | 200 text/html | **302** |
| I | 伪造 Bearer + Accept `text/html` | 200 text/html | **302** |
| G | 伪造 Bearer + 无 Accept 头 | 401 JSON | 401 JSON（不变） |
| 新 | **空 Bearer** + Accept `*/*` | — | **302** |
| 新 | 有效 Bearer + Accept `*/*` / `text/html` | — | 200（协商只影响未认证分支） |
| 新 | POST / DELETE 任意 Accept | — | 恒 401 JSON（写方法不参与 HTML 协商） |
| 新 | 换牌通道 `/xeai/sso/token/refresh` | 401 JSON | 401 JSON（不变） |

关键事实：

1. **302 的 Location 携带 `token=` 查询参数**——脱敏必须覆盖 Location 回显，不能只防 Bearer。
2. SDK 所有请求固定 `Accept: application/json`（`RestClient.send`），**主链路仍走 401 JSON**，既有换牌天然覆盖；302 是防御面与形态漂移面。
3. **合法 307 存在**：后端对**有效凭证**也发 307 斜杠规范化重定向（`/client/principals/` → `/client/principals`；`/download/x.txt` → `/download/x.txt/`）。这是本次最重要的取证发现，直接推翻了「任何 3xx 都是登录跳转」的粗判。

## 2. 缺陷与修复

### D-XD302-CANON（本次改动自引入回归，已修复）

- **症状**：口径补强初版 `isLoginRedirect(status)` 把 301/302/303/307/308 **一律**判为凭证失效。真实网关上，带斜杠的合法 API 路径与下载路径在**有效凭证**下返回 307 规范化重定向 → 被改写成 401 → 触发无谓换牌，正常调用被打断。
- **取证**：harness R302-13 首轮 FAIL（换牌与重试均正确，但重试态被误报 401）；curl 直证有效 Bearer 下 `/download/...` 与 `/client/principals/` 均 307，Location 仍在 API 面内。
- **根因**：丢弃了原 XD-D6 设计中的 Location 判别（「跳出 API 前缀才算」），把状态码当唯一依据。
- **修复**：`isLoginRedirect(status, location, baseUrl)` 三参判别——仅当重定向目标**解析后路径指向登录面**（含 `/login`、`/sso/login`、`/login.html`）才判凭证失效；API 面内重定向、无 Location、畸形 Location 一律保持原状态码。四处调用点（`sendJson`/`getUnauthenticated`/`delete`/`sendBytes`）统一传 Location + baseUrl。
- **回归锁定**：`legitimateApiRedirectIsNotRewrittenToCredentialError`（get/delete/getBytes 三面 307 保持）+ 判定矩阵反证 + 真实 R302-14。
- **后续（2026-12-12，本报告收口后同日）**：上述登录面片段当时为硬编码，仅反映本机网关形态；生产网关登录页若不含 `/login`（如 `/sso/auth`、`/portal/signin`）会漏判致 N-2 复发。已改为可配置 `login-path-patterns`（声明即替换默认、缺省回落内置默认），Location 判别与脱敏口径不变，详见 XD 计划 §7.7.2。本报告 15 项断言均在默认片段下取得，结论不受影响（默认行为逐字等价，既有测试零修改通过）。

### 补齐的既有缺口（N-2 另一半）

`delete()` 与 `sendBytes()` 此前**完全没有** 302 判定，而两者都经 `WorkerRestClient` 的 `executeWithRetry`。网关 302 在这两条路径上以裸 `RestException(302)` 逃逸，`executeWithRetry` 只认 401 → persistentToken 不换牌。本次一并补齐。

## 3. 验收矩阵（15 项 × 2 轮全 PASS）

| # | 项 | 断言 | 结果 |
|---|-----|------|------|
| R302-1 | 网关确实发 302 | Accept `*/*` → 302 且 Location 指向 `/login/index.html` | PASS × 2 |
| R302-2 | Accept json 主链路不变 | 401 JSON | PASS × 2 |
| R302-3 | SDK 主链路（固定 Accept json） | `get()` → 401，不命中 302 | PASS × 2 |
| R302-4 | 无认证探针 | `getUnauthenticated` → 401（非裸 302） | PASS × 2 |
| R302-5 | 字节下载路径（新补） | `getBytes` → 401 | PASS × 2 |
| R302-6 | delete 路径（新补） | `delete` → 401 | PASS × 2 |
| R302-7 | 脱敏 | 错误不含 Bearer / Location / **Location 内 token 参数** | PASS × 2 |
| R302-8a/b | persistentToken 真实换牌 | authenticate 成功 + 认证业务调用 200 | PASS × 2 |
| R302-9 | 真实 302 → 换牌（探针路径） | attempts=2、generation +1、重试成功 | PASS × 2 |
| R302-10 | apiKey fail-fast | 401、attempts=1、零换牌（2–4ms） | PASS × 2 |
| **R302-11** | **认证客户端命中真实 302**（主证） | 令牌丢失 → 真实 302 → 401 → **恰好一次换牌** + 重试成功；attempts=2、generation +1 | PASS × 2 |
| R302-12 | 反证：apiKey 同形态 | 401、attempts=1、零换牌零重试 | PASS × 2 |
| R302-13 | 下载路径真实 302 → 换牌 | attempts=2、generation +1，重试态 **307 保持**不被改写 | PASS × 2 |
| **R302-14** | **反证：合法 307 不换牌** | 有效凭证 307 → 保持 307、attempts=1、generation 不变 | PASS × 2 |

R302-11 是 N-2 的**真实端到端主证**：此前单测用本地 stub，本次在真实网关上以「令牌丢失 → 网关 302」驱动完整换牌链路。

## 4. 回归与卫生

- 全仓 `./mvnw test`：**1272 tests，Failures 0，Errors 0，Skipped 1（原有）**，BUILD SUCCESS
  （plugins 90 / core 710 / collaboration 173 / browser 21 / worker 226 / starter 38 / examples 14）
- `RestClientTest` 11→16 项、`WorkerAuthTest` 16→17 项
- 4 份运行日志凭证模式扫描（tyac- / Bearer / forged / persistentToken 前缀 / deviceId）**0 命中**
- 验收专用 persistentToken 与 deviceId 文件已删除；harness 为临时件不入库

## 5. 口径更正

- XD 计划 §7.2 第 3 条「302 形态未在本机网关观察到」**已失效**，以本报告 §1 为准。
- XD 计划 §2「任何 3xx 均判凭证异常」**已收窄**：仅登录面重定向判失效，API 面内规范化重定向保持原状态码（D-XD302-CANON）。
- `docs/digital-worker.md` 认证章节同步更正。