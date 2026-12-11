# Plan: Java SDK 执行面对齐（XD 系列：shell 扫描语义 + 网关 302 换牌）

- 日期：2026-12-10
- 状态：**全部收口（2026-12-11）**——XD-A/XD-B1/XD-B2 SDK 侧实施完成（§7.1–7.3），XD-C 真实验收 PASS（§7.5，报告 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md）。本文是 XD 系列唯一权威实施计划，后续进展只更新本文。
- 立项依据：`.github/prompts/review-taiyiflowJavaSdk-post-r8-drift-gap.prompt.md` §2 N-1/N-2 + §5.1（**D1=A 已于 2026-12-10 经用户确认定案**：新立 XD 小系列，不挂 S/GS 系列）。
- 参照实现：
  - XD-A：Electron `f96ad1e7`（2026-12-08，fix(agent-runtime): shell_exec 前台扫描不再按会话归属过滤文件变更，支持声明目录级目标产物；改动 shell-tools.js / workspace-baseline.js + 3 个测试文件）
  - XD-B：Electron `e240e86c`（2026-12-07，fix(agent-runtime): 工具的服务端请求令牌失效时换取新令牌并重试一次；http-client.js `isAuthExpiredResponse`/`fetchApi`）
- 影响模块：XD-A 仅 `taiyiflow-sdk-plugins`（shell + workspace）；XD-B 为 `taiyiflow-sdk-core`（RestClient 判定信号）+ `taiyiflow-sdk-worker`（WorkerAuth 重试分支）。collaboration/browser/starter/examples 预期零改动。
- 协议面：**零协议改动**——XD-A 是本地工具结果通道（file_operations/workspace_audit）语义，XD-B 是 HTTP 客户端行为；均不触碰 envelope/EventConstants/CloseCodes，无后端配合项。

## 1. 目标

1. **XD-A**：shell_exec 工作区产物追踪三项语义与 Electron f96ad1e7 对齐——
   - 前台命令扫描发现的变更（含 edit）一律补报，归属过滤仅后台任务保留（N-1a）；
   - `fileOperations` 的 create/edit 支持目录级声明（含不存在目录以 `/` 结尾），展开为逐文件操作，上限 1000；后台任务同样消费声明（N-1b）；
   - 基线扫描忽略 `third_party`，避免第三方源码树撑爆条目上限导致扫描整体跳过（N-1c）；
   - 工具 schema 描述同步 Electron 口径（必须声明目标文件 + 内联代码写文件示例 + 构建目录声明示例）。
2. **XD-B**：融合网关「令牌失效返回 302 跳登录页」形态被识别为认证失效——persistentToken 形态换牌重试一次；apiKey/JWT 形态转明确「凭证失效」错误，不再以裸 3xx/解析异常逃逸（N-2）。

## 2. 非目标与不变量

- 不改 `WorkspaceAudit` 的 best-effort 定位：扫描仍是过滤后的元数据 diff，不是完整事务记录；条目上限、降级原因（degradation_reasons）机制不变。
- 不改后台任务的归属过滤语义（外部进程改动不补报 edit）——Electron 同样只对前台放开。
- 不改声明路径的沙盒边界：`safeDeclaredPath` 不跟随末级 symlink、不出审计沙盒；目录展开同样受此约束。
- 不改 `is_artifact=false` 语义（临时文件不出现在变更列表）。
- XD-B 不改 401 既有换牌链路（`refreshAfterUnauthorized` 世代去重原样复用）；不新增第二种换牌通道；不改 `auth-base-url`（D-AUTH-BASE 修复保持）。
- XD-B 判定只认「302 且 Location 跳出 API 前缀」；API 前缀内的正常重定向不算失效（镜像 Electron 注释口径）。**不跟随重定向**（HttpClient 保持默认 NEVER，正是靠此拿到原始 3xx 才能判定）。
  - ~~口径补强（2026-12-11，§7.6）：任何 3xx 重定向均判凭证异常，不再按 Location 前缀区分——API 端点不存在「正常重定向」语义。~~ **该推论已被真实取证推翻（2026-12-12，§7.7 / D-XD302-CANON）**：后端对**有效凭证**也发 307 斜杠规范化重定向（`/client/principals/` → `/client/principals`、`/download/x.txt` → `/download/x.txt/`），API 面内确实存在正常重定向。最终口径回到 Location 判别——**仅重定向目标指向登录面才判凭证失效**，API 面内重定向 / 无 Location / 畸形 Location 一律保持原状态码；304 不在此列。
- 换牌重试仅一次；重试后仍失效按原 HTTP 错误处理，不无限循环。
- 凭证与日志脱敏不变（约束 11）：302 判定与错误文案不得携带令牌或完整 Location URL 中的敏感 query。

## 3. 已核实现状（取证索引，2026-12-10）

### 3.1 XD-A：Java 现状与 Electron 差距逐条

| # | Electron f96ad1e7 后 | Java 现状（证据） | 差距 |
|---|---------------------|------------------|------|
| N-1a | 前台扫描变更（含 edit）一律补报；归属过滤仅后台保留 | `ShellPlugin.appendArtifacts`（:353-358）：`"edit".equals(change.type()) && !workspaceAudit.hasSnapshot(sessionId, path)` → continue，**前台后台共用同一过滤**。后台路径 `appendBackgroundAudit`（:398-400）另有一份相同过滤（这份是对的，保留） | 前台 edit 漏报：脚本修改本会话从未写过的已有文件时变更被丢弃 |
| N-1b | `prepareFileOperations` 判定目录（路径以 `/` 结尾或 stat isDirectory）→ `expandDirectoryOps` 逐文件展开（快照存在→edit 否则→create，上限 `DIRECTORY_OPS_MAX_FILES=1000`，超限 warn 截断）；后台分支同样调用 prepareFileOperations | `parseDeclaredOperations`（:446-467）只认单文件；目录路径经 `safeDeclaredPath` 后当作单文件声明，`addMetadata` 对目录取不到文件元数据；后台 `backgroundProcesses.start(...)` 不接收 declared，`onExit` 的 `diffAndRefresh(..., Set.of())` 声明集为空，`appendBackgroundAudit` 硬编码 `declared_operations: 0`（:421） | 构建/批量输出目录（dist/ 等被扫描忽略目录）无法经声明追踪；后台声明整体丢失 |
| N-1c | workspace-baseline.js:61 忽略列表含 `third_party` | `WorkspaceAudit` 忽略集（workspace/WorkspaceAudit.java:43-48）：.git/node_modules/dist/build/out/target/__pycache__/.venv/…/secrets，**无 third_party** | 第三方源码树撑过条目上限 → 扫描整体降级跳过 |
| 文案 | scan_workspace/fileOperations description 明确「必须声明目标文件（含内联代码写文件、构建目录示例）；扫描不覆盖 dist/build/out/target/third_party/node_modules，需目录声明」 | `ShellPlugin.register`（:605-612）commandSchema 仅 `command/cwd/background` 三字段、描述一句话「Execute a whitelisted command in the sandbox」——**scan_workspace/fileOperations/rawCommand/timeout 等已实现参数全部未在 schema 暴露**（比 Electron 差距更大：模型看不到这些参数） | schema 补齐参数 + 描述对齐 |

补充核实：`shouldScan`（:497-501）已支持 `scan_workspace`/`scanWorkspace` 双写法；`parseDeclaredOperations` 已支持 `fileOperations`/`file_operations` 双写法与 `newPath`/`new_path`、`is_artifact`——解析层无需重写，只加目录分支。

### 3.2 XD-B：Java 现状与 Electron 判定口径

- Electron（http-client.js:110-134）：
  ```
  isAuthExpiredResponse(resp):
    status === 401 → true
    !resp.redirected → false
    最终 URL pathname 不以 API 前缀开头 → true（302 跳登录页）
  fetchApi: 失效 → 持久令牌换牌（并发去重）→ 带新令牌重试一次；
    换牌失败抛「登录已过期」；重试后仍失效原样返回按 HTTP 错误处理
  ```
- Java 现状：
  - `RestClient` HttpClient（RestClient.java:54-57）未设 followRedirects → 默认 **NEVER**：网关 302 会以 `RestException(302, body)` 抛出（sendJson :205-206 对非 2xx 一律抛）。
  - `WorkerAuth.executeWithRetry`（auth/WorkerAuth.java:191-202）：`exception.getStatusCode() != 401 || !refreshAfterUnauthorized(...)` → 原样抛。**302 不触发换牌**。
  - `refreshAfterUnauthorized`（:155-）已有世代去重 + `supportsRefresh()` 门控（persistentToken 子类 true，apiKey/JWT 子类 false）——**换牌协调机制可直接复用，无需新写**。
  - `RestException`（RestClient.java:332-）已持有 statusCode/detail/errorCode，构造器已接收 headers map（:343-348）但**未保留 Location 头**——302 判定需要新增读取。
- 后果：融合网关下 persistentToken 过期时，worker 全部 REST 面（任务回报/schedule/principals/记忆）以 302 直接失败且不换牌；与 R4 h2c 同类的网关形态缺陷。

### 3.3 明确不需要改的（防过度实施）

- `WorkspaceAudit.diffAndRefresh` 的指纹去重、bucket 锁、declaredPaths 排除机制：零改动。
- `FilePlugin` 共用的 markSnapshot/审计实例：零改动（XD-A 只动 shell 消费侧与忽略集）。
- 后台进程生命周期（start/stop/evict/output ring）：零改动，只在 Entry 增声明携带。
- StreamClient/SseStreamClient 的流式通道：XD-B 只覆盖 RestClient REST 面；流式 401/冻结已有 GS 系列处理，302 形态若出现在 SSE 握手由既有 RestException 路径抛出（SseStreamClient 非 2xx 包 RestException），worker 建连失败走既有 fail-fast，不在本期扩大。
- `getUnauthenticated` 探针路径：无认证语义，302 不判失效，零改动。

## 4. 设计定案（推荐，实施前可复议）

- **XD-D1（前台过滤去除方式）= A（推荐）**：`appendArtifacts` 增加 `boolean background` 参数（或拆前台专用路径），前台跳过 hasSnapshot 过滤；`appendBackgroundAudit` 保持过滤不动。备选 B：给 diffAndRefresh 加过滤开关——否决，审计层不应感知前后台语义，消费侧分支最小。
- **XD-D2（目录展开时机）= A（推荐）**：命令执行**后**、合并声明前展开（`appendArtifacts` 内）：目录声明 → 遍历目录文件（上限 1000，超限记 degradation reason `DIRECTORY_OPS_TRUNCATED` + warn 日志）→ 每文件按 `hasSnapshot` 判 edit/create → 并入 operations 与 declaredPaths 排除集。备选 B：执行前展开（Electron 时点）——差异：执行前展开会把「命令将新建的目录」漏掉（目录尚不存在只能靠 `/` 后缀标记），执行后展开天然覆盖新建目录且实现更简；**语义偏差登记**：执行前已存在但被命令删除的文件，执行后展开看不到 → 由扫描 delete 变更兜底（前台 delete 本就补报）。若验收发现偏差不可接受再改 B。
  - 不存在目录以 `/` 结尾的声明：执行后目录存在 → 正常展开；执行后仍不存在 → 保留原声明条目（现状行为，read/delete 声明容错分支 :440-443 已有）。
  - 目录判定：路径以 `/` 结尾 **或** `Files.isDirectory(realPath)`（镜像 Electron :167-168）。
  - 展开继承目录声明的 `is_artifact`；`rename/delete/read` 类型不展开（目录 rename/delete 保持单条目声明）。
- **XD-D3（后台声明携带）= A（推荐）**：`BackgroundProcessRegistry.start(...)` 签名追加 `List<DeclaredOperation> declared`，Entry 持有；`onExit` 的 `diffAndRefresh` 传入声明路径集；`appendBackgroundAudit` 合并声明条目（复用前台合并逻辑抽公共方法）并如实报告 `declared_operations`。后台归属过滤保留（N-1a 口径）。
- **XD-D4（third_party）= A**：忽略集加 `"third_party"`；对照单测锁定（新增目录不进基线）。顺带核对 Electron 列表其余项是否还有缺失——取证时 Electron 列表首行为 `node_modules, dist, build, out, target, third_party`，Java 仅缺 third_party，其余已覆盖，不扩大。
- **XD-D5（schema 补齐范围）= A（推荐）**：commandSchema 补 `rawCommand/args/scan_workspace/fileOperations/timeout/background/env/stdin/taskName` 等**已实现参数**的完整定义与中文描述（镜像 Electron 文案，含三个示例）；四个别名（shell/bash/execute_command/shell_exec）共用。备选 B：只补 scan_workspace/fileOperations 两个——否决，schema 与实现不符是同一缺陷面，一次补齐；但**只暴露已实现参数**，不新增未实现参数（stdin_prompt 等 Electron 独有交互参数不搬）。
- **XD-D6（302 判定载体）= A（推荐）**：`RestException` 构造时从 headers 提取 `Location`（大小写不敏感，复用既有 header() 工具），新增 `getLocation()` 与 `isLoginRedirect(String apiPathPrefix)` 判定方法（statusCode∈{301,302,303,307,308} 且 Location 解析后 pathname 不在 baseUrl path 前缀内；Location 为相对路径时按 baseUrl 解析）。判定放 RestException 而非 WorkerAuth：core 持有 baseUrl 上下文，worker 只消费布尔。备选 B：WorkerAuth 拿原始 headers 自行判——否决，headers 未保留在异常上，且判定逻辑应随异常可单测。
  - **口径注意**：Electron 用「最终 URL 是否跳出 API 前缀」（fetch 已跟随）；Java 不跟随重定向，等价判定是「Location 目标是否跳出 API 前缀」。网关登录页 Location 通常是绝对 URL（另一 host/path）或根相对路径 `/login`；两者都跳出业务前缀 → 判失效。Location 仍在 `{baseUrl.path}/` 内 → 正常重定向，不判失效、按原 3xx 错误抛。
- **XD-D7（重试分支）= A（推荐）**：`executeWithRetry` catch 分支改为：
  ```
  if (401 || exception.isLoginRedirect(apiPrefix)) {
      if (refreshAfterUnauthorized(observedGeneration)) return operation.call();  // 重试一次
      if (是 302 登录页形态 && !supportsRefresh())
          throw new RestException(401, "{\"detail\":\"凭证已失效（网关登录页重定向），apiKey/JWT 形态无持久令牌可换牌，请更新凭证\"}");
      throw exception;
  }
  ```
  apiKey/JWT 形态转 401 语义（携带明确 detail），使上层 `isNonRecoverable`（401 在列）正确终止而非把 302 当可重试错误空转。**persistentToken 换牌失败**（refreshAfterUnauthorized 返回 false）同样转明确凭证失效错误。备选 B：302 原样抛——否决，上层重试策略会把 3xx 当瞬时错误反复空转。
- **XD-D8（apiPrefix 来源）= A**：RestClient 构造时从 baseUrl 提取 path 前缀并暴露 `apiPathPrefix()`；WorkerAuth 经 restClient 引用读取。`auth-base-url` 覆盖形态（D-AUTH-BASE）下换牌请求走 exchangeBase，但**业务请求失效判定仍用业务 baseUrl 前缀**——两者分离，取证时须覆盖该组合。

## 5. 实施批次

### 批次 XD-A：shell 扫描语义对齐（无前置，可直接实施）

改动面（全部在 taiyiflow-sdk-plugins）：

| 文件 | 改动 |
|------|------|
| `shell/ShellPlugin.java` | ①appendArtifacts 前台去归属过滤（XD-D1）；②目录声明展开 + 上限 1000 + 截断降级原因（XD-D2）；③后台 start 传 declared（XD-D3）；④commandSchema 补齐参数与描述（XD-D5）；⑤声明合并逻辑抽公共方法供前后台复用 |
| `shell/BackgroundProcessRegistry.java` | start 签名 + Entry 携带 declared；onExit diffAndRefresh 传声明集（XD-D3） |
| `workspace/WorkspaceAudit.java` | 忽略集 + third_party（XD-D4） |
| `docs/plugins.md` | scan_workspace/fileOperations 参数表补目录声明语义、上限、third_party 忽略说明 |

测试（`ShellPluginTest` 增补 + 新增 `WorkspaceAudit` 对照用例，@TempDir）：

1. 前台脚本修改「本会话从未写过」的已有文件 + scan_workspace=true → file_operations 含该 edit（**N-1a 主证**）；
2. 反证：后台任务同样场景 → 该 edit 仍被过滤（后台语义不变）；
3. 目录声明 `dist/`（执行前不存在）+ 命令创建 3 文件 → 展开 3 条 create；
4. 目录声明（执行前已存在含 2 文件，其一有会话快照）+ 命令改写 → 有快照 edit / 无快照 create（展开判定按 hasSnapshot）；
5. 目录超 1000 文件 → 截断 1000 + degradation_reasons 含 DIRECTORY_OPS_TRUNCATED；
6. 目录声明 is_artifact=false → 展开条目全部不进变更列表；
7. rename/delete 目录声明不展开（单条目保留）；
8. 后台任务 + fileOperations 声明 → task_output 的 file_operations 含声明条目、declared_operations 如实计数（**N-1b 后台主证**）；
9. 后台扫描排除声明路径（declaredPaths 生效，不重复补报）；
10. third_party 目录下文件变更不进基线扫描（**N-1c 主证**）+ 反证：普通目录照常；
11. 目录声明越界（沙盒外/symlink 逃逸）→ 拒绝，沿用 safeDeclaredPath 边界；
12. schema 断言：shell_exec 定义含 scan_workspace/fileOperations 字段与描述关键词（防回退）。

### 批次 XD-B1：网关 302 取证（前置：本机融合网关环境）

**只取证不改码**，产出取证记录回填本文 §7：

1. 本机融合网关 + 过期/伪造 persistentToken 换发的 accessToken 调业务 REST（如 GET /agents/client/tasks）→ 记录实际响应：状态码（预期 302）、Location 形态（绝对 URL / 根相对 / 含 query）、body；
2. 确认 JDK HttpClient（NEVER）下 RestClient 抛出的异常形态（预期 RestException(302)）与 WorkerAuth.executeWithRetry 不换牌直接失败（**N-2 复现主证**）；
3. 对照组：有效令牌正常 200；API 前缀内正常重定向（若网关存在该形态）不判失效；
4. `auth-base-url` 覆盖组合（D-AUTH-BASE 形态：网关 /xeai 挂根路径）下业务前缀与换牌前缀分离的实际值；
5. 若实测网关返回的不是 302 而是其他形态（如 200 HTML 直出、401 JSON），**停下修订 XD-D6 判定口径再进 B2**——判定必须以取证为准，不照抄 Electron。

### 批次 XD-B2：换牌修复（前置：XD-B1 取证定案）

| 文件 | 改动 |
|------|------|
| `core/transport/rest/RestClient.java` | RestException 保留 Location + `isLoginRedirect(prefix)` 判定（XD-D6）；RestClient 暴露 `apiPathPrefix()`（XD-D8）。**协议模型无改动**（RestException 是传输层异常非 envelope），但按开发约定补对照单测 |
| `worker/auth/WorkerAuth.java` | executeWithRetry 分支扩展（XD-D7）：302 登录页 → 复用 refreshAfterUnauthorized 换牌重试一次；无牌可换/换牌失败 → 转 401 语义明确错误 |
| `docs/digital-worker.md` 或 deployment.md | 认证章节补「网关 302 登录页形态识别与换牌」一段 |

测试（`WorkerAuthTest` + RestClient 对照，Java 25 下 Mockito 受限用手写 stub，参考 SchedulePluginTest）：

1. RestException(302, Location=跳出前缀) → isLoginRedirect=true；Location 在前缀内 → false；无 Location → false；301/307 同判；相对 Location 解析正确（**判定矩阵**）；
2. persistentToken stub + 首次 302 登录页 → 换牌一次 + 重试成功（**N-2 主证**）；
3. 反证：重试后仍 302 → 原样抛不再换牌（只重试一次）；
4. 反证：API 前缀内 302 → 不换牌原样抛；
5. apiKey/JWT stub + 302 登录页 → 转 401 明确凭证失效错误、零换牌调用（**无牌可换边界主证**）；
6. persistentToken 换牌失败（doRefresh=false）→ 明确凭证失效错误；
7. 并发两请求同世代 302 → 换牌只发生一次（复用既有世代去重，回归锁定）；
8. 401 既有链路回归：原 401 换牌重试行为不变；
9. 错误文案/日志脱敏：不含令牌与 Location 敏感 query。

### 批次 XD-C：真实验收（前置：XD-A + XD-B2 完成）

本机融合网关，harness 沿用既有验收模式（环境变量凭证、临时产物清理、日志零凭证泄漏检查）：

| # | 项 | 断言 |
|---|-----|------|
| XD-1 | worker 真实执行「脚本修改已有文件」任务（scan_workspace=true） | 平台 file_written/产物通道含该 edit（N-1a 真实链路） |
| XD-2 | worker 真实执行构建类任务（fileOperations 声明输出目录） | 目录展开产物逐文件上报 |
| XD-3 | 后台任务 + 声明 | task_output 真实消费含声明条目 |
| XD-4 | 过期 accessToken（persistentToken 形态）+ 网关失效形态（**口径修订 §7.2**：本机为 401 JSON，Accept json 主链路；302 形态本机不存在） | worker 自动换牌恢复，任务回报成功（N-2 真实链路，按取证形态执行） |
| XD-5 | apiKey 形态 + 人为失效 + 网关失效形态（同上口径修订） | fail-fast 明确凭证失效错误，零无限重试 |
| XD-6 | 全仓回归 | `./mvnw test` BUILD SUCCESS 零失败 |

验收报告落 `acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md`，本文 §7 回填。

## 6. 完成定义

- [x] XD-A：12 项测试全过，plugins 模块 + 全仓回归零失败；docs/plugins.md 同步（**已完成**，见 §7.1：38/38 + plugins 161 tests + 全仓 BUILD SUCCESS + docs 已同步）
- [x] XD-B1：取证记录回填 §7（**已完成**，见 §7.2：本机网关无 302 形态，命中第 5 条停下条件；方向 A 用户定案）
- [x] XD-B2：测试全过，core/worker 模块 + 全仓回归零失败；文档同步（**已完成**，见 §7.3：方向 A 收敛为 7 项，RestClientTest 7/7 + WorkerAuthTest 15/15 + 全仓 BUILD SUCCESS；XD-D6/D7/D8 不实施，WorkerAuth 零改动）
- [x] XD-C：XD-1~6 真实验收 PASS，报告在库（**已收口**，2026-12-11：chat 驱动 7/7 × 2 轮 + worker 驱动 8/8 × 2 轮 + 全仓 1195 tests BUILD SUCCESS，见 §7.5 与 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md；XD-4/XD-5 口径按 §7.2 取证修订执行，XW-5 进一步按「REST fail-fast + worker 有界失败」两面拆分取证）
- [x] 本文更新实施状态，AGENTS.md 登记，审查报告 N-1/N-2 标注闭环（**已完成**，2026-12-11）

## 7. 实施记录

### 7.1 XD-A：已实施（2026-12-10）

- 改动面：`ShellPlugin.java`（前台去归属过滤、目录声明执行后展开上限 1000 + `DIRECTORY_OPS_TRUNCATED`、后台 Entry 声明携带与 task_output 合并、忽略集补 `third_party`、commandSchema 补齐已实现参数与描述）+ `WorkspaceAudit.java` 忽略集；解析层零重写（既有双写法兼容已核实）。
- 测试：`ShellPluginTest` 26→38 项（新增 12 项覆盖 §5 XD-A 清单 1–12，含反证），38/38 通过；plugins 全模块 `-am` 回归 161 tests BUILD SUCCESS 零失败。
- 实施中修正 1 处测试自身缺陷：warmup 命令误用非白名单 `echo`（`sh -c 'echo warmup'` 修正），非产品缺陷。

### 7.2 XD-B1：取证完成（2026-12-10，本机融合网关 appgateway/2.8.4-3 + Kong）

**结论：本机融合网关不存在 302 跳登录页形态；令牌失效形态由 `Accept` 头协商决定，命中 §5 XD-B1 第 5 条「停下修订 XD-D6」条件。**

取证矩阵（业务端点 `GET /taiyi/composer/api/v1/agents/client/principals` 与 `/tasks`，伪造 Bearer）：

| # | 请求形态 | 实测响应 |
|---|---------|---------|
| A | 无 Authorization 头（curl 默认 Accept `*/*`） | **200 text/html**「系统登录」页直出（`<head base="/xeai">`），无 Location、无 3xx |
| B | 伪造 Bearer + `Accept: application/json` | **401 application/json** `{"message":"未登录或会话令牌已失效","code":401}`（Kong 层直拒，X-Kong-Response-Latency: 0） |
| C | 伪造 Bearer + `X-Requested-With: XMLHttpRequest`（Accept `*/*`） | 200 text/html 登录页——XHR 头不参与协商 |
| E | 伪造 Bearer + `Accept: */*` | 200 text/html 登录页 |
| F | 伪造 Bearer + `Accept: application/json, text/plain, */*` | 401 JSON |
| G | 伪造 Bearer + 无 Accept 头 | 401 JSON |
| I | 伪造 Bearer + `Accept: text/html` | 200 text/html 登录页 |
| 对照 | 有效令牌 + Accept json（principals） | **200 application/json** 正常业务响应 |
| 对照 | 有效令牌 + Accept text/html | 仍按业务语义响应（Accept 协商只影响未认证分支） |
| H | POST `/xeai/api/v1/sso/token/refresh` + Accept json（伪造 persistent_token） | 401 JSON `{"message":"请使用JWT请求令牌访问接口","code":401}`——换牌通道要求网关 JWT，与 D-AUTH-BASE 口径一致 |

关键定性：

1. **N-2 在本机网关形态下不可复现**：`RestClient.send`（RestClient.java:246）对**所有请求（含认证请求）固定携带 `Accept: application/json`** → 网关走 B/F/G 分支返回 401 JSON → `WorkerAuth.executeWithRetry` 既有 401 换牌路径**已经正确覆盖** persistentToken 失效场景。原 N-2「302 不识别」的前提（网关返回 302）在本机环境不成立。
2. **真实存在的边界形态是「200 HTML 登录页直出」**（A/C/E/I）：仅当客户端 Accept 协商为 HTML/`*/*` 时出现。SDK 主链路固定 Accept json 不会命中；但 `getUnauthenticated` 探针与任何未来去掉 Accept 头的改动会命中——200 HTML 会被 `sendJson` 当 JSON 解析抛 Jackson 异常，以「解析错误」而非「凭证失效」逃逸。
3. ~~**302 + Location 形态未在本机网关观察到**（`redirect_url` 恒空）。Electron 的 302 判定对应的是生产网关/其他部署形态，本机无法取证证实或证伪。~~ **已失效（2026-12-12）**：网关形态变更后 302 真实存在（Accept `*/*`/`text/html`/空 Bearer → 302 `/login/index.html`，Location 携带 `token=` 参数），重新取证与真实验收见 §7.7 与 acceptance-taiyiflowJavaSdk-xd302-real-platform.prompt.md。
4. `auth-base-url` 分离组合（取证项 4）：换牌走 `/xeai` 根路径（H 项证实要求 JWT），业务走 `/taiyi/composer` 前缀，与 D-AUTH-BASE 定案一致；业务失效判定前缀应取业务 baseUrl。

**待决策（XD-B1 → XD-B2 门槛）**：按第 5 条停下，XD-D6/D7 需修订后再实施。候选方向：

- **方向 A（推荐，最小改动）**：放弃「302 + Location」主判定（本机不可取证），改为①保留既有 401 换牌不动；②新增「200 + Content-Type text/html + 认证请求」防御判定（`RestException` 或 sendJson 入口识别登录页直出，转 401 语义），覆盖探针与未来 Accept 变化；③302 + Location 判定按 Electron 口径实现但标注「生产网关形态，本机未取证，单测覆盖」——或不实现，待生产环境取证再立项。
- **方向 B（按原计划实现 302 判定）**：XD-D6/D7 原样落地，单测覆盖判定矩阵，真实验收 XD-4/XD-5 在本机以 401 形态替代执行并登记「302 形态待生产环境验收」。风险：为未证实的形态写代码，违背「判定以取证为准」原则。
- **方向 C（N-2 撤销）**：取证证明 SDK 主链路（固定 Accept json）下 N-2 不成立，撤销 N-2 缺陷定性，XD-B 仅保留「200 HTML 防御」小修或整体不做，审查报告 N-2 更正归因。

### 7.3 XD-B2：已实施（2026-12-10，方向 A 用户定案）

**定案**：方向 A（最小改动）——保留既有 401 换牌不动；新增「2xx + text/html 登录页直出」防御判定转 401 语义；**302+Location 判定不实现**（本机不可取证，待生产网关取证再立项）。原 XD-D6（RestException Location/isLoginRedirect）、XD-D7（executeWithRetry 302 分支）、XD-D8（apiPathPrefix）**全部不实施**——WorkerAuth 零改动，既有 401 世代去重换牌天然覆盖转换后的 401 语义。

改动面（仅 core 1 文件 + 测试 + 文档）：

| 文件 | 改动 |
|------|------|
| `core/transport/rest/RestClient.java` | `sendJson` 与 `getUnauthenticated` 在 2xx 分支后新增 `isLoginHtml(status, contentType)` 判定（2xx 且 Content-Type 含 text/html，大小写不敏感）→ 抛 `loginPageException()`（401 + 脱敏 detail「凭证已失效（网关返回登录页）」，不携带令牌/页面内容/Location）；非 2xx 原状态码路径零改动；`getRaw/postRaw`（SSE/下载字节流）零改动 |
| `worker/auth/WorkerAuth.java` | **零改动**（401 语义复用既有 executeWithRetry） |
| `docs/digital-worker.md` | 认证章节补「网关登录页形态识别（XD-B2，方向 A）」段（Accept 协商口径 + 防御边界 + 302 未实现声明） |
| `docs/plugins.md` | XD-A 同步：shell 参数表补齐（rawCommand/args/env/stdin/timeout/taskName + 目录声明语义）、忽略集补 third_party、DIRECTORY_OPS_TRUNCATED、前台去过滤/后台保留、目录展开执行后时点、后台声明携带 |

测试（原 9 项矩阵按方向 A 收敛为 7 项，302 判定矩阵项随 XD-D6 不实施而移除）：

- `RestClientTest` 2→7 项：①认证 GET 200 HTML → 401 + 脱敏断言（主证）；②POST 同判；③getUnauthenticated 探针同判；④反证：200 JSON 正常 + 503 HTML 保持 503 不改写；⑤isLoginHtml 判定矩阵（大小写/null/302/401/503）+ loginPageException 脱敏。7/7 通过。
- `WorkerAuthTest` 13→15 项：⑥persistentToken 端到端——业务 server 首次 200 HTML 登录页 → RestClient 转 401 → executeWithRetry 换牌恰好一次 + 重试成功（businessCalls=2、ssoCalls=2）；⑦反证：apiKey 形态同形态 → 401 原样抛、businessCalls=1、ssoCalls=0、文案零凭证。15/15 通过。
- 全仓 `./mvnw test` BUILD SUCCESS（core 683 + plugins 161 + worker 207 + collaboration 81 + browser 13 + starter 36 + examples 14，零失败）。

**遗留（非阻塞）**：N-2 原「302 不识别」定性以 §7.2 取证更正为准（主链路 Accept json 下不成立，真实边界是 200 HTML 直出，已闭环）。~~302+Location 形态若在生产网关出现，须先取证再按原 XD-D6/D7 设计立项~~ **已于 2026-12-11 按用户口径补强实施，见 §7.7**。

### 7.7 XD-B2 口径补强：2xx 非 JSON 与 302 均判异常（2026-12-11，用户口径定案；2026-12-12 真实验收收窄）

**用户口径**：「2xx 返回非 JSON 与 302 都算不正常。」据此推翻 §7.3 的两处保守收敛——①判定不再限于 `text/html`；②302 不再「不实现」。

**取证补充**：JDK `HttpClient` 默认重定向策略为 `NEVER`，302 原样返回并落入 `>=300` 分支抛 `RestException(302)`，而 `WorkerAuth.executeWithRetry` **只认 401** → persistentToken 形态不换牌、worker 卡死。这正是 N-2 的原始症状，§7.3 只堵了 200 HTML 那一半，302 半边仍敞口。本机未观察到该形态不等于生产不存在，按用户口径一并覆盖。

改动面（仅 core 1 文件 + 测试）：

| 文件 | 改动 |
|------|------|
| `core/transport/rest/RestClient.java` | `isLoginHtml` → `isNonJsonSuccess(status, contentType, body)`：**按正文判定而非 Content-Type**（正文非合法 JSON 文档即异常，覆盖 HTML/text-plain/无类型；空体 2xx 如 204 放行）；新增 `isLoginRedirect(status)`（301/302/303/307/308，304 不算）；`sendJson` 与 `getUnauthenticated` 均在**非 2xx 抛出之前**先判重定向（否则 302 到不了判定）→ `loginPageException("网关重定向至登录页")`；detail 脱敏不变，不回显 Location |
| `worker/auth/WorkerAuth.java` | **仍零改动**（转 401 后既有世代去重换牌天然覆盖） |

**关键设计取舍（回归取证得出）**：初版按 Content-Type 判定导致 `AgentSessionTaskHandlerTest` 26 项失败——该测试共享 `respond()` 把**所有**响应标为 `text/event-stream`，含 JSON REST 端点。这暴露了按头判定的真实脆弱性：标错类型会把合法 JSON 误判为凭证失效。故改为**正文驱动**（`{`/`[` 起头且 Jackson 实际解析成功才算 JSON），既满足用户口径又不误伤 mislabeled JSON。

测试：`RestClientTest` 7→11 项（非 JSON 判定矩阵含 mislabeled JSON 反证 + 形似 JSON 解析失败正证、重定向判定矩阵含 304 反证、认证 GET 302→401 且不泄漏 Location、探针 302→401、text/plain 200→401）；`WorkerAuthTest` 15→16 项（**N-2 端到端主证**：200 HTML 与 302 两形态各验恰好换牌一次 + 重试成功，attempts=2、ssoCalls=2、accessToken=access-2）。全仓 `./mvnw test` **BUILD SUCCESS，1266 项零失败**（1 项原有 skip）。

#### 7.7.1 真实网关验收与 D-XD302-CANON 回归修复（2026-12-12）

用户告知「302 的形态在网关已准备好」，据此补真实验收，报告 **acceptance-taiyiflowJavaSdk-xd302-real-platform.prompt.md**（15/15 PASS × 2 轮）。

**取证推翻 §7.2 第 3 条**：网关现已真实返回 302（Accept `*/*`/`text/html`/空 Bearer → `/login/index.html`），且 **Location 携带 `token=` 查询参数**（脱敏面必须覆盖 Location，不止 Bearer）。Accept json 主链路仍 401 JSON 不变；POST/DELETE 恒 401。

**补齐既有缺口**：`delete()` 与 `sendBytes()` 此前完全无 302 判定，而两者都经 `WorkerRestClient.executeWithRetry` → 裸 302 逃逸、不换牌，是 N-2 的另一半敞口。本次一并补齐（四处调用点统一）。

**D-XD302-CANON（本次改动自引入回归，已修复）**：初版 `isLoginRedirect(status)` 把 301/302/303/307/308 一律判失效。真实取证发现**后端对有效凭证也发 307 斜杠规范化重定向**（`/client/principals/` → `/client/principals`、`/download/x.txt` → `/download/x.txt/`），被误改写成 401 并触发无谓换牌，打断正常调用。根因是丢弃了原 XD-D6 的 Location 判别。**修复**：`isLoginRedirect(status, location, baseUrl)` 三参——仅当解析后目标路径指向登录面（`/login`、`/sso/login`、`/login.html`）才判失效；API 面内重定向、无 Location、畸形 Location 保持原状态码。

**真实主证 R302-11**：认证客户端令牌丢失 → 真实网关 302 → 转 401 → **恰好一次换牌** + 重试成功（attempts=2、generation +1）。此前只有本地 stub，本次为真实链路。**反证 R302-14**：有效凭证 307 保持 307、零换牌、generation 不变。

测试：`RestClientTest` 11→16 项（新增 delete/getBytes 真实形态 302→401、Location token 脱敏、304/503 不改写反证、**合法 307 三面回归锁定**、Location 判别矩阵含相对/绝对/畸形）；`WorkerAuthTest` 16→17 项（delete/getBytes 各验恰好一次换牌）。全仓 `./mvnw test` **BUILD SUCCESS，1272 项零失败**（1 项原有 skip）。凭证经 0600 临时文件注入、验收后删除，4 份日志凭证扫描 0 命中。

#### 7.7.2 登录面路径可配置化（2026-12-12，收口 §7.7.1 遗留风险）

**动机**：§7.7.1 的登录面判定硬编码 `/login` 片段，仅反映本机网关取证形态。生产网关若把登录页放在 `/sso/auth`、`/portal/signin` 等不含 `/login` 的路径，判定漏判 → 裸 3xx 逃逸 → `executeWithRetry` 不换牌 → persistentToken worker 卡死，即 N-2 复发。原报告已把这条列为上线前须人工核对的风险项，本次以配置项消除。

**设计**：沿用 `BrowserSettings.loginPathPatterns`（AT-D7）既有语义——**声明即替换默认值**而非叠加，便于收紧避免误判；缺省或空列表回落内置默认，不静默关闭检测。匹配对象仍是解析后的 pathname（大小写不敏感子串匹配，相对/绝对 Location 均可），**Location 判别与脱敏口径完全不变**，只把「什么算登录面」外置。内置默认收敛为单片段 `/login`——`/sso/login`、`/login.html` 在子串匹配下已被其涵盖，行为与原硬编码逐字等价（既有 16 项测试零修改通过即为反证）。

改动面：

| 文件 | 改动 |
|------|------|
| `core/transport/rest/RestClient.java` | 新增 `DEFAULT_LOGIN_PATH_PATTERNS` + `loginPathPatterns` 字段 + 5 参构造；`isLoginRedirect` 增 4 参重载（3 参静态重载保留，委托默认值，既有调用与测试零改动）；`normalizeLoginPathPatterns` 归一化（trim/小写/去空白/空回落）；四处调用点（sendJson/getUnauthenticated/delete/sendBytes）统一透传实例字段 |
| `worker/WorkerRestClient.java` | 5 参构造透传 |
| `worker/DigitalWorker.java` | `Builder.loginPathPatterns(List<String>)`；两处 RestClient 构造点（WorkerRestClient + PlatformTaskReporter）均接线 |
| `worker/WorkerConfig.java` | 顶层 `loginPathPatterns` 组件 + 兼容构造（既有 18 参调用零改动） |
| `worker/DigitalWorkerMain.java` | `.loginPathPatterns(config.loginPathPatterns())` |
| `starter/TaiyiFlowProperties.java` + `DigitalWorkerAutoConfiguration.java` | `taiyiflow.login-path-patterns` 属性与装配接线 |
| `deploy/worker.yml`、`docs/deployment.md`、`docs/digital-worker.md` | 配置样例与口径说明 |

测试新增 5 项：`RestClientTest` 16→19（非 `/login` 网关片段矩阵含「声明替换默认」反证 + 大小写/空白归一化 + 声明后 API 面内 307 仍不误判；null/空/全空白回落默认反证；端到端四调用面在声明后均转 401 且 Location token 仍不泄漏，**未声明时确实逃逸 302** 作为缺口正证）；`WorkerAuthTest` 17→18（`/sso/auth` 形态：未声明零换牌 vs 声明后恰好一次换牌 + 重试成功，attempts=2、ssoCalls=2、access-2）；`WorkerConfigLoaderTest` +1（顶层键缺省 null / 显式列表）；`TaiyiFlowPropertiesTest` 补 2 处断言（缺省 null / 逗号列表绑定）。全仓 `./mvnw test` **BUILD SUCCESS，1277 项零失败零错误**（1 项原有 skip）。

**遗留**：真实网关验收仍待生产形态样本——本机网关登录页含 `/login`，无法真实取证非 `/login` 形态，本次配置项的正确性由单测（含缺口正证与替换语义反证）覆盖。生产上线前仍建议取一次真实 Location 样本核对所声明片段。

### 7.4 冒烟观察项 OBS-XD-1：本地工具派发依赖发起端协同在线（2026-12-10，定性为平台既定语义，非缺陷）

XD-C 前置冒烟中发现：纯 `TaiyiAgent` 形态（仅对话流、未 `enableCollaboration()`）请求模型调用本地工具时，工具记录停在 `pending` + `wait_reason="origin_offline"`（默认 300s `origin_wait_deadline`），SDK 侧只收 heartbeat 直至超时。

**取证**（本机融合网关，默认 Flow cc0d4d2f）：
- 后端 `mcp_tool/service.py` `_is_origin_online()`：会话记录 `origin_client_id`/`origin_device_id` 后，派发 `client_tool` 前经 `client_service.is_target_online` 校验发起端协同 WS 在线；离线走 `defer_tool_call_for_origin` 挂起。
- 对照验证 × 2 轮：无协同 → `origin_offline` 挂起（复现）；`enableCollaboration()`（clientId/deviceId 复用对话身份）→ `connection.ready` 后 `pending → dispatching → client_tool 派发 → waiting_result → success`，`await=true state=DONE`，两轮一致。
- 纯对话链路（ask/agent、SSE 直连与门面）零缺陷。

**处置**：属平台既定语义（工具执行要求发起端在线，与「协同 WS 可选」不冲突——可选的是被动接活，主动驱动本地工具本就需在线）。SDK 零代码改动；docs/plugins.md 注册入口节与 docs/agent-and-session.md `enableCollaboration()` 行补边界说明。探针会话已全部清理（leftover=0）。

### 7.5 XD-C：真实验收收口（2026-12-11，本机融合网关，报告 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md）

**XD-1~6 全部 PASS，SDK 零改动零缺陷**，双证据链：

1. **chat 驱动**（仓内 `XdSmoke` examples harness）：7/7 PASS × 2 轮（XD-1 前台未归属 edit 补报 / XD-2 目录声明执行后展开 / XD-3 后台声明 task_output 携带 + 归属过滤反证 / XD-1c 真实模型驱动平台工具记录 / XD-4 persistentToken 401 一次换牌 / XD-4b 登录页 stub 转 401 一次换牌 / XD-5 apiKey fail-fast 零重试）。
2. **worker 驱动**（临时 harness `XdcWorkerSmoke`，真实 DigitalWorker 接平台 task.dispatch，SSO Bearer + agentbot tyac- 叠加）：8/8 PASS × 2 轮（XW-0 上线主体核对 / XW-1~3 平台任务 success + 平台工具记录 file_operations 双通道断言 / XW-hook 零错误 / XW-4a 伪造 accessToken → 网关 401 → 恰好一次换牌 → 上线 generation 1→2 / XW-4b 换牌后 worker 自身 REST 通道 200 / XW-5 无效 apiKey 两面取证）。
3. **XD-6**：`./mvnw test` 1195 tests BUILD SUCCESS 零失败。

**口径修订与取证（全部为 harness/口径问题，非 SDK 缺陷）**：
- chat run1 三 FAIL 为 harness 路径比较缺陷（macOS `/var`→`/private/var` 符号链接），修正后稳定 PASS；run3/4 XD-1c 超时为旧 harness 未开协同（OBS-XD-1 既定语义），补 `enableCollaboration()` 后通过。
- worker 侧曾误向 desktop 主体派发 todo 被后端 400 拒绝——后端 `dispatch_todo_task` 只接受 assistant/agentbot 目标，平台校验正确；误建主体已停用删除，改用 R-4 留存 agentbot（重置签发新 tyac-）。XW-4b 相应改为 worker 自身 REST 通道真实调用验证换牌生效。
- **XW-5 口径拆分**：无效 apiKey 下 `DigitalWorker.start()` 非立即抛 401——`/config` 401 按既有设计 best-effort（warn + 本地限额），协同 WS 401 退避重连至 connectTimeout 有界失败（IllegalStateException，15s）。XD-5「fail-fast」按两面取证：REST 面（XD-B2 改动面）同凭证直连探针 14/28ms 即 RestException(401) 零换牌，严格 fail-fast；worker 整体有界确定性失败、零无限重试，符合「apiKey 无牌可换」既定边界。
- 新增观察项 **OBS-XD-2**（非阻塞）：无效 apiKey 的 start() 失败文案不含凭证语义（401 细节仅在日志），可选增强为超时异常附凭证失效原因，属体验优化不立项。**【已实施 2026-12-11，见 §7.6】**

日志零凭证泄漏（4 份 PASS 轮日志模式扫描 0 命中）；临时工作区清理、探针任务全部终态、误建主体删除。

### 7.6 OBS-XD-2 增强实施（2026-12-11）

**背景**：XD-C 验收登记的非阻塞观察项 OBS-XD-2——无效 apiKey 的 `start()` 失败文案只提「connection not ready」，401 细节仅在日志，运维排障需翻日志才能定位凭证问题。本次按验收报告建议方向实施（并入 worker 启动诊断增强，不单独立项）。

**实施内容**：
1. **CollaborationPlugin 新增连接错误观察回调**：`onConnectionError(Consumer<String>)` 注册入口 + `connectionErrorHandler` 字段；握手失败（`connect()` 的 `exceptionally`）与连接期错误（`CollaborationListener.onError`）两处均投递**脱敏摘要**——仅异常类名 + 可选 HTTP 状态码（正则从 cause 链提取 `status code 401` 形态，先解包 `ExecutionException`/`CompletionException`），**绝不携带原始异常消息**（JDK 握手异常消息可能内嵌响应头/凭证材料）；handler 异常被吞（诊断不破坏重连循环）。
2. **DigitalWorker 启动窗口捕获**：新增 `startupConnectionError` 字段，start() 时重置、`onConnectionError` 记录、`stop()` 清理；readyLatch 超时异常文案在观察到连接错误时附加 `(last connection error: <摘要>; check worker credentials)`，未观察到时保持原文案不变（反证保护）。
3. **测试**：CollaborationPluginTest +5（摘要脱敏 ×3 含反证、mock 服务器 401 握手拒绝端到端、handler 异常不破坏插件）；MockCollaborationServer 新增握手拒绝状态码模拟；DigitalWorkerTest +2（凭证语义附加 + 无连接错误反证）；TestHandshakeServers 新增 401 拒绝/静默握手两个内嵌 fixture。collaboration 87 + worker 209（含 DigitalWorkerTest 12）全绿，全仓 `./mvnw test` BUILD SUCCESS 零失败。

**行为边界**：无 handler 注册时插件行为零变化；摘要不含凭证、不含原始消息；超时文案仅在观察到连接错误时增强，其余场景保持原文案。

### 7.7 后台产物整理次数与空声明条目对齐 Electron（2026-12-12）

**背景**：Python SDK 复核 XD-A 时发现 Java 与 Electron `318a9897`（`src-electron/agent-runtime/shell-tools.js`）有两处不一致，Electron 与 Python 行为一致。按用户指示以 Electron 为准，直接在 Java 侧对齐。

**缺陷与修复**：
1. **后台目录声明每次读取都重新展开**：`appendBackgroundAudit` 在每次 `task_output`/`process_stop` 读取时都调用 `expandDirectoryDeclarations`，而展开会给文件登记会话快照，所以第一次读取把文件报成 `create`，第二次读取同一个文件变成 `edit`。Electron 在任务结束后只整理一次并写入 `task.fileOperations`，之后的读取复用。修复：进程结束后的首次读取展开一次并缓存在 `BackgroundProcessRegistry.Entry`（`settledDeclarations`，同步块内只展开一次），之后的读取复用；进程运行期间的读取不再附带产物清单（与 Electron、Python 一致）。
2. **空 `type`/`path` 的声明条目被放行**：`parseDeclaredOperations` 只判断字段非 null，`"path": ""` 被解析成审计根目录，配合 create/edit 类型会把整个工作区的文件都报成该命令的产物。Electron 对 `type` 或 `path` 为空的条目直接跳过。修复：两个字段都必须是非空白字符串，否则整条忽略。

**测试**：`ShellPluginTest` 38 → 41，新增 3 项——后台目录声明多次读取结果一致且保持 `create`、后台产物只在进程结束后上报、空 `type`/`path`（含纯空白与非字符串）条目被忽略且不影响合法条目。全仓 `./mvnw test` BUILD SUCCESS，1280 项测试 0 失败 0 错误 1 项跳过（跳过项不在 `ShellPluginTest`）。改动未提交。

**行为变更**：后台任务运行期间的 `task_output` 不再附带 `file_operations`；同一后台任务多次读取的产物清单保持一致。

## 8. 变更记录

- 2026-12-12：**后台产物整理次数与空声明条目对齐 Electron（§7.7）**——源自 Python SDK 对 XD-A 的复核；修复后台目录声明每次读取重新展开导致 `create` 翻成 `edit`、空 `path` 解析为审计根并上报整个工作区两个缺陷；`ShellPluginTest` 38 → 41，全仓 1280 tests BUILD SUCCESS；`docs/plugins.md` 同步。未提交，未做真实平台验收。
- 2026-12-10：立项。依据 post-r8-drift-gap 审查报告 D1=A 定案；完成 Java/Electron 双侧逐行取证（§3）；设计定案 XD-D1~D8（§4，其中 XD-D2 目录展开时机与 Electron 存在有意偏差并登记兜底口径）；批次 XD-A / XD-B1 / XD-B2 / XD-C 与完成定义。未改动任何代码。
- 2026-12-10（同日）：XD-A 实施收口（§7.1，ShellPluginTest 38/38 + plugins 161 tests）；XD-B1 取证完成（§7.2）——本机融合网关无 302 形态、失效形态由 Accept 协商决定（json→401 / html→200 登录页直出）、SDK 固定 Accept json 使既有 401 换牌已覆盖主链路，命中 XD-B1 第 5 条停下条件；XD-B2 暂停待方向 A/B/C 定案。
- 2026-12-10（同日）：XD-B2 方向 A 用户定案并实施收口（§7.3）——RestClient 登录页防御判定（sendJson/getUnauthenticated 2xx HTML→401 脱敏语义），WorkerAuth 零改动，XD-D6/D7/D8 不实施；RestClientTest 7/7 + WorkerAuthTest 15/15 + 全仓 BUILD SUCCESS；docs/plugins.md（XD-A）与 docs/digital-worker.md（XD-B2）同步；XD-4/XD-5 验收口径按取证修订。剩 XD-C 真实验收与 AGENTS.md/审查报告闭环标注。
- 2026-12-10（同日）：XD-C 前置冒烟登记 OBS-XD-1（§7.4）——本地工具派发依赖发起端协同在线为平台既定语义（后端 `_is_origin_online` 取证 + enableCollaboration 对照 × 2 轮确证），非缺陷、SDK 零代码改动；docs/plugins.md 与 docs/agent-and-session.md 补边界说明；探针会话清理完毕。
- 2026-12-11：**XD-C 真实验收收口（§7.5），XD 系列全部完成**——chat 驱动 7/7 × 2 轮 + worker 驱动 8/8 × 2 轮 + 全仓 1195 tests BUILD SUCCESS，SDK 零改动零缺陷；XW-5 口径按「REST fail-fast + worker 有界失败」两面拆分取证；新增非阻塞观察项 OBS-XD-2（start() 失败文案不含凭证语义）；报告 acceptance-taiyiflowJavaSdk-xd-real-platform.prompt.md 在库；§6 完成定义全勾选，AGENTS.md 登记、审查报告 N-1/N-2 闭环标注同步。
- 2026-12-11（同日）：**OBS-XD-2 增强实施收口（§7.6）**——CollaborationPlugin 新增 `onConnectionError` 脱敏摘要回调（握手失败/连接错误两处投递，仅类名+HTTP 状态码，不含原始消息），DigitalWorker 启动窗口捕获并在 readyLatch 超时文案附加凭证语义（无连接错误时保持原文案）；新增单测 7 项（collaboration 5 + worker 2，含反证）+ MockCollaborationServer 握手拒绝模拟 + TestHandshakeServers fixture；全仓 `./mvnw test` BUILD SUCCESS 零失败。