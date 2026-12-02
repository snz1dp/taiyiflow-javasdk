# R4 残留真实验收报告（V2/V4/V8，2026-12-02）

> 承接 `acceptance-taiyiflowJavaSdk-r4-real-platform.prompt.md`（2026-11-29，41 项）与 R5 批次 1–5。
> 本次收口 gap-remediation R4 清单中最后三个"◐ 部分通过"项：V2（双 Flow + metadata 故障负例）、V4（媒体边界/失败/取消/不可达）、V8（跨用户技能隔离 + 审批闭环）。V7 已由 R5 批次 4 AJ-1/2/3（47/47，2026-12-01）闭环，本次仅回填状态。

## 一、结论

- **三组 25/25 PASS**（V2 7 项、V4 6 项、V8 12 项），全部经公共 SDK API 直连真实平台（127.0.0.1:7860）。
- **发现并修复 2 个 SDK 缺陷**：D-MEDIA-VALIDATION（裸异常逃逸工具边界）、D-SKILL-UPLOAD（multipart 字段名与后端契约不符）。
- **全仓回归 881 项通过**（core 577 / plugins 103 / browser 16 / collaboration 42 / worker 97 / starter 32 / examples 14），`BUILD SUCCESS`。
- **R4 V1–V9 全部通过，M4 发布门槛的 R4 清单收口**。是否标记"可发布"由用户最终确认。

## 二、验收环境

- 平台：本机 taiyiflow-dev（7860），root（100000）JWT；第二用户 test（100001）经 `X-Credential-Userid/Username` 头直连模拟（与网关注入语义一致）。
- 双 Flow：默认"太乙智启"（含 image/audio/video/document_understanding 等 15 features）vs `857f0676-ebcd-4372-8c11-12b3b74825f8`"图片内容提取"（features 为空）。
- 驱动：`/tmp/tyf_r5/b4/R4ResidualVerify.java`（临时验收驱动，不入库）；最终日志 `r4r-final-run.log`、summary `r4-residual-summary.txt`。

## 三、分组明细

### V2 — 双 Flow metadata 与故障负例（7/7）

| 项 | 判据 | 结果 |
|----|------|------|
| V2-1 | 双 Flow metadata 对照：A 含 4 媒体特性，B features 为空 | PASS |
| V2-2 | 目录隔离：同注册媒体插件，A 可见 4 工具、B 可见 0 | PASS |
| V2-3 | 缓存稳定（同实例同对象）+ refresh 一致 + 不串用 B | PASS |
| V2-4 | 无特性 Flow 首帧：注册的媒体工具全部被门控（首帧为空） | PASS |
| V2-4b | 默认 Flow 正对照：同注册首帧含 c_local_image/audio/video_understanding | PASS |
| V2-5 | 坏 flowId metadata 拉取显式 404 报错 | PASS |
| V2-6 | metadata 故障时首帧准备 fail-closed 抛错，不全量开放工具 | PASS |

**环境注意（非缺陷）**：无特性 Flow"图片内容提取"为工具型 Flow，其模型绑定不能承载 agent run（后端 500 `"RunnableBinding" object has no field "internal_tool_loop_enabled"`，已用不含任何 SDK 参与的裸 REST 复现）。V2-4 断言以首帧门控本身为准，run 结果不作判据。另 `document_unstructured` 被 PermissionPolicy 归类为写操作，默认 CONFIRM 门控下不进首帧（与 Electron 一致），正对照断言三个只读媒体工具。

### V4 — 媒体边界/失败/取消/不可达（6/6）

| 项 | 判据 | 结果 |
|----|------|------|
| V4-1 | 101MB 超限文件本地拒绝（max_file_size_upload=100MB），不上传 | PASS |
| V4-2 | 空文件本地拒绝 | PASS |
| V4-3 | 不支持扩展名（.xyz）本地拒绝 | PASS |
| V4-4 | 损坏 PNG 真实上传成功→理解 Flow 真实失败→显式 failed_stage=understanding，无本地伪造结果 | PASS |
| V4-5 | 真实异步任务 300ms 后取消，4.3s 内返回 task_cancelled，平台任务已取消 | PASS |
| V4-6 | 不可达端点 16ms 显式失败（failed_stage=validation），无自动重交 | PASS |

### V8 — 跨用户隔离 + 审批闭环（12/12）

| 项 | 判据 | 结果 |
|----|------|------|
| V8-1 | CONFIRM 拒绝 skill_create：零写入 | PASS |
| V8-2 | 批准 create：workspace SKILL.md 落盘 | PASS |
| V8-3 | 批准 skill_upload：真实平台 user 作用域包创建（返回 id） | PASS |
| V8-4 | root 列表可见；test(100001) 列表不可见 | PASS |
| V8-5 | test 删除 root 的包：403 | PASS |
| V8-6 | 同名重传：id 稳定（覆盖更新）+ 新 marker 内容可见 | PASS |
| V8-7 | 安装记录 status=installed | PASS |
| V8-8 | 卸载记录 status=uninstalled + uninstalled_at | PASS |
| V8-9 | 重装 upsert：复用同记录 id、status 回 installed | PASS |
| V8-10 | 批准本地 skill_delete：workspace 目录移除 | PASS |
| V8-11 | 拒绝平台包删除：平台包保留 | PASS |
| V8-12 | 批准平台包删除：owner 列表不再可见 | PASS |

来源优先级/@选择全文/子任务不能增技能/恶意 ZIP 拒绝由 R4 SK-1~6 与 AI-4 已覆盖，本次不重复。

## 四、修复缺陷

1. **D-MEDIA-VALIDATION（高）**
   现象：超限/空文件/坏扩展名输入使 `IllegalArgumentException` 裸逃逸 `image_understanding` 工具边界；平台不可达时 `ConnectException` 裸逃逸（`/config` 拉取在守卫块外）。
   根因：`MediaUnderstandingPlugin.mediaResult` 的本地预检与 config 拉取不在 `MediaOperationException` 守卫内；`FileClient.validateFiles` 在 `upload()` 内但在逐文件 try 之外。
   修复：config 拉取、路径解析、扩展名检查、`validateFiles` 全部纳入守卫（failed_stage=validation）；`document()` 同步收口并保留 paths/uploaded 上下文。
   测试：`MediaUnderstandingPluginTest.preUploadValidationFailuresAreStructuredToolErrors`（3 类输入 + document 路径 + 零上传断言）、`unreachablePlatformReturnsStructuredErrorWithoutResubmit`。
2. **D-SKILL-UPLOAD（阻断级，技能上传链路）**
   现象：`skill_upload` 真实平台 422。
   根因：`SkillClient.uploadArchive` multipart 文件字段名 `file`；后端契约为 `package_file`（`agent_skill.py _resolve_agent_skill_upload_request`）。
   修复：字段名改 `package_file`。
   测试：新增 `SkillClientTest.uploadArchiveUsesBackendPackageFileField`（断言 package_file 存在、file 不存在、name/display_name 表单字段齐全）。

## 五、残留与边界

- AL-4 真实网关 401 矩阵：~~待用户环境~~ **已于 2026-12-02 本机融合网关真实验收通过（15/15，见 R5 边界报告 §一之四）**，不属 R4 清单。TS-9 Dashserv 网关联调已于 2026-12-02 闭环（见工具挂起计划补记）。
- 无特性工具型 Flow 不能承载 agent run 为平台侧行为，已记录于 V2 环境注意；如需该类 Flow 支持对话，属后端排期。