# R5 批次 1 验收报告：Phase AD 远程 CDP — TaiyiFlow Java Agent SDK

- 验收日期：2026-11-29
- 上游计划：`plan-taiyiflowJavaSdk-r5-boundary-acceptance.prompt.md` §四（CDP-1 ~ CDP-9）
- 验收形态：真实外部 Chromium（Playwright chromium-1255，Chrome/159.0.8154.6，mac-arm64）以 `--remote-debugging-port=9333` 启动，预置 2 个外部标签（example.com + 平台首页）；SDK 经 `BrowserSettings.mode=REMOTE_CDP` + `connectOverCDP` 连接
- Harness：`/tmp/tyf_r5/R5CdpVerify.java`（独立 Java 程序，走 SDK 公开 API：TaiyiAgent/PluginManager/BrowserToolProvider），classpath 复用 R4 模式
- 结论：**CDP-1 ~ CDP-9 全部通过（11 项断言）；1 处安全加固 + 1 处死代码清理；全仓 286 项单测 + 3 项真实 Chromium/CDP IT 全过**

---

## 一、验收项结果

| 编号 | 验收项 | 结果 | 证据（cdp-run4.log） |
|------|--------|------|------|
| CDP-1 | connectOverCDP 后 tabs_context 只列 SDK 自建页 | ✅ | 初始 `{"tabs":[],"mode":"REMOTE_CDP"}`；建页后仅 1 个 SDK 标签（CDP-1b），2 个预置外部标签不可见 |
| CDP-2 | 按外部标签真实 CDP target id 操作被拒 | ✅ | `read_text(tab_id=A3D03741…)` → `Tab is not owned by this session or is no longer valid` |
| CDP-3 | SDK 新建标签→导航→读取→截图 | ✅ | tab `a5b8a4f1` 导航 example.com，read_text 命中正文，截图落会话工作区 `.snz1dp/browser/*.png` |
| CDP-4 | runtime.close() 后外部 Browser 与预置标签存活 | ✅ | close 前后 `/json/list` 均含 2 个预置 page id；外部 Chromium 进程存活 |
| CDP-5 | endpoint 含 token query / Authorization header 场景凭证脱敏 | ✅ | 连接失败错误 `Unable to connect to remote Chromium at [redacted-endpoint]`；token/header/端口 0 泄漏 |
| CDP-6 | 断连恢复不重放副作用 | ✅ | 新 runtime 重连后旧 tab id 显式失效（`No browser tab exists; call tabs_create first`），不自动重放导航；外部标签不受影响 |
| CDP-7 | 非 Chromium endpoint（平台 REST HTTP）显式报错 | ✅ | `Unable to connect to remote Chromium at [redacted-endpoint]`，不静默降级 |
| CDP-8 | REMOTE_CDP 与 HEADLESS 互斥 | ✅ | `HEADLESS + remoteEndpoint` 构建期抛 `Remote CDP settings require REMOTE_CDP mode` |
| CDP-9a | execute_js 默认关闭 | ✅ | `execute_js requires BrowserSettings.executeJsEnabled(true)` |
| CDP-9b | 私网地址未加白名单被拦截 | ✅ | 无 CIDR 白名单时导航 `http://127.0.0.1:7860/` → `Navigation to a private or local address is blocked` |

补充口径：
- CDP-6 的"断连"以 runtime 重建（新连接）模拟；`onDisconnected` 回调将全部 session 置 invalid 并进入 30s backoff，backoff 内显式报 `Browser connection backoff is active`（新增对照单测覆盖），不静默重试。
- 外部标签存活复核同时用 CDP `/json/list`（page id 集合比对）与进程检查双通道。

## 二、本轮代码变更（加固，非阻断缺陷）

### H-AD1：safeError 补 origin 规范化脱敏 + 连接失败 cause 链脱敏
- 位置：`taiyiflow-sdk-browser/.../BrowserRuntime.java`
- 动机：原 `safeError` 仅按 endpoint 完整字符串替换；Playwright 错误可能以规范化 origin（去 query / 改写 scheme）内嵌 endpoint，存在 token query 之外的 host:port 泄漏面；原 `ensureBrowser` 失败 cause 置 null 丢失诊断信息。
- 变更：
  1. `safeError` 追加按 `redactedRemoteHost()`（scheme://host:port）替换为 `[redacted-endpoint]`；
  2. `ensureBrowser` 失败改为携带**已脱敏**的 cause（`new IllegalStateException(safeError(exception))`），顶层消息固定 `[redacted-endpoint]`，保留诊断能力且 cause 链无凭证。
- 对照单测：`BrowserRuntimeTest.remoteConnectionFailureRedactsEndpointOriginAndHeaderInErrorAndCause`（真实 connectOverCDP 失败，断言 token/header/host:port 均不出现）。

### H-AD2：清理死字段 remoteDisconnected
- 该字段只写不读（3 处赋值、0 处消费），删除；断连语义由 `session.valid=false` + `browser.isConnected()` + backoff 承担，行为不变。
- 对照单测：`BrowserRuntimeTest.remoteConnectionFailureEntersBackoffAndDoesNotSilentlyRetry`（失败后 30s 内二次调用显式报 backoff）。

## 三、回归验证

| 范围 | 结果 |
|------|------|
| `./mvnw test`（全仓 8 模块） | **286 项全过，BUILD SUCCESS**（full-tests-ad.log） |
| `BrowserRuntimeTest`（含 2 项新增对照） | 11 项全过 |
| 真实 IT：`BrowserRemoteCdpIT` + `BrowserRealChromiumIT`（TAIYIFLOW_TEST_CHROMIUM_EXECUTABLE=chromium-1255） | 3 项全过（外部 Chrome 自管生命周期 + SDK 归属隔离） |
| 真实外部 Chromium harness 重跑（加固后） | 11 项断言全 PASS（cdp-run4.log） |

## 四、关键行为事实（验收确认）

1. **归属隔离**：REMOTE_CDP 下 SDK 只管理自建 BrowserContext/Page；外部实例既有标签在 tabs_context 不可见、按真实 CDP target id 操作被拒。
2. **资源语义**：`runtime.close()` 对 REMOTE_CDP 只断开 SDK 连接与自建 context，不调用 `browser.close()`（仅 HEADLESS 关闭浏览器本体）。
3. **断连语义**：`onDisconnected` → 全 session invalid + 30s backoff；恢复须显式新建会话/标签，旧 tab id 失效即拒绝，无自动重放。
4. **凭证边界**：endpoint 校验拒绝 userinfo；header 值拒绝 CRLF 注入；错误文本（含 cause）双通道脱敏（完整 endpoint + origin）。
5. **安全默认与 HEADLESS 同口径**：execute_js 独立开关默认 false；私网/本地地址默认拦截，须显式 allowedHosts/allowedCidrs。

## 五、遗留与后续

- 批次 1（AD）至此真实验收通过；capability-alignment §七 Phase AD 状态回填为"真实验收通过（2026-11-29）"。
- 批次 2（AG 容器形态）已于同日先行完成（见 `acceptance-taiyiflowJavaSdk-r5-container-real-platform.prompt.md`）。
- 下一步：批次 3–5（AH/AI/AJ/AK/AL 真实验收），依赖容器 worker 在线与平台侧配置配合（D4 已授权）。
- 验收资产保留于 `/tmp/tyf_r5/`（harness、日志、外部 Chromium profile）；外部 Chromium（端口 9333）暂保留供后续批次复用，全部验收结束后统一清理。