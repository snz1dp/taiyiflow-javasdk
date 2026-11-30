# R4 真实平台验收报告：默认 Flow / Flow Metadata / 媒体理解 / 浏览器 / SKILL 供应 / 安全边界

> 日期：2026-11-29。环境：本地 taiyiflow-dev（http://localhost:7860，uvicorn/HTTP1.1），JDK 25，Playwright Chromium headless shell 1255（mac-arm64）。
> 方法：独立验收 Harness（`/tmp/tyf_r4/R4Verify.java`，非仓库产物），全部经 SDK 公开 API（TaiyiAgent/PluginManager/BuiltinPlugins/BrowserToolProvider/SkillSupplier/FileClient 等）调用真实平台；媒体样本为真实生成的 PNG/MP3/MP4/PDF（PDF 内嵌验收口令 R4-20261129 / StarBridge / Changsha）。
> 结论：**41/41 项全部通过**。验收过程发现并修复 4 个 SDK 真实缺陷（见 §二），修复后全仓 `./mvnw install`（含全部单测）通过，六组用例在最终构建上回归全绿。

## 一、验收矩阵（最终构建回归结果）

| 组 | 用例 | 结果 | 关键证据 |
| --- | --- | --- | --- |
| 配置 CFG-1..3 | 默认 Flow 回退、四个媒体 Flow ID、上传限额（100MB/15 个） | 3/3 PASS | `/config` 真实解析；`agent.getFlowId()` 未显式指定时等于 default_flow_id |
| 元数据 META-1..3 | 默认 Flow features 四理解能力、无特性 Flow 空 features、ToolCatalog 首帧门控 | 3/3 PASS | 默认 Flow 可见 4 个媒体工具；无特性 Flow 可见列表为空 |
| 媒体 MEDIA-1..6 | 图片/音频/视频/PDF 真实上传+真实 Flow 运行；图片走 document 拒绝；越界路径拒绝 | 6/6 PASS | 图片描述与样本一致；视频元数据 4s/10fps/320x240/has_audio；PDF 提取含全部三个口令；负例分别报 `Image input must use image_understanding` 与 `Path escapes the configured workspace` |
| 浏览器 BR-1..9 | tabs_create/wait_for/read_text/screenshot 落盘/截图理解（真实 image flow）/公网放行/私网拦截/Chromium-only 显式拒绝/execute_js 默认关闭 | 9/9 PASS | 真实打开平台首页并读回正文；截图 551KB 落盘 `.snz1dp/browser/`；截图理解返回正确页面摘要；未加白私网 `Navigation to a private or local address is blocked`；`set_browser_type` 返回 not supported（Chromium-only） |
| SKILL SK-1..6 | 本地+平台供应（19 个平台技能）、fetch 全文、平台技能全文、真实会话首帧供应、模型按技能回复口令 | 6/6 PASS | 会话 supplied 含 verify-helper+19 平台技能；模型回复 `VERIFY-OK-R4`（附平台水印零宽字符，属 enable_watermark 正常行为） |
| 安全 SEC-1..10 | 符号链接/空文件上传拒绝、技能绝对路径/`..` 拒绝、ZIP 穿越/隐藏 .env 拒绝、隐藏技能目录不采集、READONLY 拦写放读、ASK 拒绝不执行、plan 模式禁写 | 10/10 PASS | 全部在真实 FileClient/Validator/SkillManager/ToolDispatcher 上验证 |

注：BR-6 语义按实现修正为"公网默认放行"——`allowedHosts` 是私网白名单而非公网限制（与 Electron 网络策略一致）；私网拦截由 BR-7 覆盖。

## 二、验收发现并修复的 SDK 缺陷（均已补对照单测）

1. **JDK HttpClient 默认 h2c 升级被 uvicorn 拒绝（阻断级）**
   现象：所有经 JDK HttpClient 的 HTTP 请求（REST 上传、SSE 对话）返回 400 "Invalid HTTP request received."。
   根因：JDK HttpClient 对 http:// 默认发起 HTTP/2 cleartext 升级，uvicorn 仅支持 HTTP/1.1。
   修复：`RestClient` / `SseStreamClient` / `StreamClient` / `McpToolClient` / `CollaborationPlugin` 全部固定 `HttpClient.Version.HTTP_1_1`。
   测试：`RestClientTest.requestsUseHttp11WithoutH2cUpgrade`（裸 socket 断言请求行 HTTP/1.1 且无 `Upgrade: h2c`/`HTTP2-Settings` 头）。
2. **上传契约错位（阻断级）**
   根因 A：后端 `POST /api/v1/agents/upload/{flow}` 的 `session_id` 是 **query 参数**（FastAPI 裸 str），SDK 原放 multipart 表单 → 422/400。
   根因 B：后端 `UploadFileResponse` 序列化 **camelCase `flowId`**（Pydantic alias），SDK 原读 `flow_id` → 解析失败。
   修复：`FileClient.upload` 把 session_id 移入 query；响应兼容 `flowId`/`flow_id` 双读。
   测试：`FileClientTest`（query 断言 + camelCase 桩）、`MediaUnderstandingPluginTest`、`DigitalWorkerPlatformClientTest`、`BrowserRuntimeTest` 桩同步真实契约。
3. **全新会话工作区首次写入被误判越界（高）**
   现象：首次截图落盘失败 "Unable to persist screenshot in the session workspace"。
   根因：`WorkspacePaths.resolveForWrite` 的"最近已存在祖先"在全新工作区（`.snz1dp/` 未创建）时等于工作区根，而 `requireContained` 禁止候选等于根。
   修复：祖先检查只拒绝逃逸（`!startsWith(realRoot)`），允许等于根；后续 parent/resolved 检查维持严格包含。
   测试：`WorkspacePathsTest.firstWriteIntoFreshWorkspaceWithMissingSubdirectoriesIsAllowed`（含根不可作为文件目标负例；符号链接逃逸负例维持）。
4. **新执行伪造 message_id（阻断级，desktop/cli 等校验路径触发）**
   现象：`client_type=desktop` 真实会话 500 "message_id 对应的消息不存在或无权访问"。
   根因：后端 `message_id` 语义是**已存在的上游消息 ID**（`resolve_origin_input_message` 查库校验；Electron 新对话从不发送），SDK 在 chat()/retry/repeat/自动重启为新执行生成随机 UUID。
   修复：`AgentSessionImpl` 新执行不再补造 message_id；retry/repeat/自动重启显式清空（快照可能携带旧值）；调用方显式传入的合法上游 ID 保留。
   测试：`AgentSessionRetryRepeatTest` / `AgentSessionRecoveryTest` 断言新执行首帧**不含** message_id；`AgentSessionMultiTurnTest`（flowAdapter 显式设置）维持透传。

## 三、验收环境注意事项（非缺陷）

- **client_type 与 Flow 支持范围**：SDK 默认 `device`（决策点 13），验收 Flow 仅支持 web/cli/desktop 等；`cli` 另有 User-Agent 守卫（必须 `taiyiflow-cli` 前缀，SDK 不伪装 CLI UA）。后台接入按目标 Flow 配置 `Builder.clientType(...)`（本次用 `desktop`）。
- **平台水印**：`enable_watermark` 开启时模型回复附零宽字符水印，字符串断言需 contains 而非 equals。
- **媒体 Flow 为结构化输出**：音频/视频理解返回 JSON（segments/video_metadata/keyframes），非自然语言摘要；图片/PDF 按各自 Flow 输出。

## 四、覆盖边界（本次未覆盖，维持"待执行"）

远程 CDP（AD）、Docker/worker 容器形态、真实平台通知投递与跨实例 resume（AI/AJ）、长时长（29/59min/1h）工具、配额/积分预检与 Dashserv 网关 401 矩阵（AL）、detached 子任务平台续跑（AK）。本报告仅闭环 AA/AB/AC（本地 Chromium）/AF 及通用安全边界的真实验收。