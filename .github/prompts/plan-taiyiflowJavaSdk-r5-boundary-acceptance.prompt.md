# R5 遗留边界验收计划：远程 CDP、容器形态与 AH–AL 真实验收

> 状态：**执行中**（2026-11-29 起）——批次 2（AG 容器形态）已完成：`acceptance-taiyiflowJavaSdk-r5-container-real-platform.prompt.md`；批次 1（AD 远程 CDP）已完成：`acceptance-taiyiflowJavaSdk-r5-remote-cdp.prompt.md`；**批次 3（AH/AI）已全部通过**（AH-1~3、AI-1、AI-2、AI-3、AI-4；AI-2 于 2026-12-01 完成 attach→resume 全链路 + resume 对照各 13/13，修复 D-AI2-SNAPSHOT，原 D-AI2-ATTACH 定性撤销、提案维持观察项；AI-3 notification.v1 于 2026-12-01 通过 16/16（online/backlog/read），AI-4 取消契约同日通过 7/7 + 幂等/pending 对照，修复 SDK 缺陷 D-AI4-CANCEL（cancelled 确认改走协同 WS task.status，REST PATCH 被后端 schema 拒绝），全仓 841 项回归通过；进度与缺陷修复记录见 `acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md`）；**批次 4（AJ/AK）已全部通过**（2026-12-01：AJ-1/2/3 47/47、AJ-4 10/10、AK-1 16/16、AK-2 7/7、AK-3 12/12，修复 SDK 缺陷 D-AK3-RECONCILE（findCreated 对账只读 items，后端分页字段是 data）并补回归单测）；**批次 5（AL）全部完成**（AL-1/2/3/5 20/20，D4 授权临时配额验证收紧语义后已恢复 0；AL-4 文档审查通过；**AL-4 真实网关 401 矩阵已于 2026-12-02 本机融合网关真实验收通过 15/15，夹具已清理，R5 待环境项清零**）。决策点 D1–D4 已定案（见 §十一）。
> 上游：`plan-taiyiflowJavaSdk-capability-alignment.prompt.md` §五真实环境验收 1–9 项；R4 报告 `acceptance-taiyiflowJavaSdk-r4-real-platform.prompt.md`（AA/AB/AC/AF 已通过，41 项）。
> 本计划覆盖 R4 明确遗留的边界：**Phase AD（远程 CDP）、Phase AG（Docker/worker 容器形态）、Phase AH–AL（差距闭环真实验收）**。
> 原则不变：本地 mock/单测不能替代真实验收；未通过前相关阶段维持"真实验收待执行"；状态未知不重放副作用。

## 一、环境核查结论（2026-11-29 实测）

| 项 | 结论 |
|---|---|
| 容器运行时 | 本机无 Docker CLI/daemon；**Podman 5.6.0 已安装且 `podman-machine-default`（libkrun，8C/30G）正在运行**，可执行 OCI 镜像构建与容器运行。Dockerfile 为标准 OCI 多阶段构建，无 Docker 专有指令，Podman 兼容 |
| 基础镜像 | Dockerfile 默认 `docker.m.daocloud.io/library/eclipse-temurin:21-jdk/jre`（国内镜像源）；构建在 Podman VM（linux/arm64）内进行，Maven 依赖需 VM 内网络可达（首次构建需拉取依赖，耗时较长） |
| 远程 CDP | 本机 Playwright `chromium-1255`（mac-arm64）可执行文件可直接以 `--remote-debugging-port` 启动为"外部 Chromium"，无需额外安装 |
| 平台 | `http://localhost:7860/api/v1` 可用（R4 同源）；SSO 令牌经 `get_sso_token` 获取；验收 Flow `cc0d4d2f-…`（client_type 需 desktop，R4 已证实 device 被拒） |
| 派单入口 | 后端 `POST /api/v1/agents/client/collaborations`（创建协同任务并分发，需 principal_id + target_client_id/device_id）；`POST /client/primary-dispatch`（primary_cli 直达）；worker 侧经协同 WS `/api/v1/agents/client/websocket` 收 `task.dispatch`，重启后 `tasks.fetch_recent` 对账 |
| worker 必填 SPI | `extensions.identity-validator` 为必填且不得空实现（`DigitalWorkerMain.instantiateRequired`）；容器验收需构建最小验收适配器 jar 挂 `/app/lib`（非产品代码，放 /tmp 验收目录） |
| 网关（Dashserv） | ~~本机无 Dashserv 网关环境~~ 2026-12-02 起本机融合网关（Dashserv 同源 consumer 管理面）可用；AL-4 真实 401 矩阵已真实验收通过（15/15），不得伪造通过的约束继续有效 |

## 二、批次划分与依赖

```mermaid
graph LR
    P0["批次0 准备<br/>令牌/适配器jar/外部Chromium"] --> B1["批次1 AD 远程CDP<br/>9项 本机即可"]
    P0 --> B2["批次2 AG 容器形态<br/>Podman构建+运行 10项"]
    B2 --> B3["批次3 AH/AI 真实验收<br/>容器worker派单/对账/通知"]
    B1 --> B4["批次4 AJ/AK 真实验收<br/>权限矩阵/detached子任务"]
    B3 --> B5["批次5 AL 配置矩阵<br/>配额/新键/文档审查"]
    B4 --> B5
    B5 --> R["R5报告+计划状态回填"]
```

- 批次 1 与批次 2 无相互依赖，可并行；批次 2 的镜像构建是长耗时项（VM 内首次拉取 Maven 依赖），先启动后台构建再做批次 1。
- 批次 3–5 依赖容器 worker 在线（真实派单通道），故排在批次 2 之后。
- 每批完成后先验证再推进；任何一项失败即停下定位（区分 SDK 缺陷 / 环境限制 / 用例预期错误），SDK 缺陷修复须补对照单测并全量回归。

## 三、批次 0：准备（预计 15 分钟）

| # | 动作 | 产出 |
|---|---|---|
| 0.1 | `get_sso_token` 获取令牌写入 `/tmp/tyf_r5/token`（不入仓库、不入日志） | 认证就绪 |
| 0.2 | 编写最小验收适配器：`AcceptanceIdentityValidator`（校验 workerId 前缀 `r5-acceptance-`，非空实现）+ `EchoTaskHandler`（回报固定结果，无副作用）+ 记录型 `WorkerHook`；javac 编译为 `/tmp/tyf_r5/adapters/acceptance-adapters.jar` | 容器 `/app/lib` 挂载物 |
| 0.3 | 生成验收专用 `worker-r5.yml`：base-url 指向宿主机平台（Podman VM 内经 `host.containers.internal:7860`）、worker-id `r5-acceptance-worker-1`、role COLLABORATION_WORKER、abilities 与 EchoTaskHandler 匹配、browser 默认 DISABLED、skills 默认关闭、permission CONFIRM | 配置基线（默认关闭矩阵的载体） |
| 0.4 | 启动外部 Chromium：`chromium-1255 … --remote-debugging-port=9333 --user-data-dir=/tmp/tyf_r5/external-profile`，预置 2 个外部标签（平台首页 + example.com） | AD 用外部浏览器 |
| 0.5 | 后台启动 `podman build -t taiyiflow-worker:r5 .`（默认 INSTALL_CHROMIUM=false） | 镜像构建任务句柄 |

## 四、批次 1：AD 远程 CDP（9 项，验收重点 §五.6）

Harness 沿用 R4 模式（独立 Java 程序走 SDK 公开 API，`BrowserSettings.mode=REMOTE_CDP` + endpoint secret），classpath 复用 `/tmp/tyf_r4_cp.txt` 思路重建。

| 用例 | 内容 | 通过标准 |
|---|---|---|
| CDP-1 | connectOverCDP 连接外部实例，tabs_context 只列 SDK 自建页 | 预置的 2 个外部标签**不可见** |
| CDP-2 | 尝试按外部标签 id/selector 操作（read_text/click） | 显式拒绝，不触碰外部页 |
| CDP-3 | SDK 新建标签→导航→读取→截图 | 正常完成，截图落 SDK 会话工作区 |
| CDP-4 | SDK stop/close 后检查外部 Chromium 进程与预置标签 | 外部 Browser 与 2 个标签**仍存活**（CDP `/json/list` 复核） |
| CDP-5 | 凭证脱敏：endpoint 含 token query / Authorization header 场景，检查日志与异常文本 | 不出现明文凭证 |
| CDP-6 | 断连恢复：kill SDK 侧连接（或短暂断网）后重连，核对已执行动作 | 不重复导航/点击等副作用；页面状态对账 |
| CDP-7 | 非 Chromium endpoint（如指向普通 HTTP 服务） | 显式报错，不静默降级 |
| CDP-8 | REMOTE_CDP 与 HEADLESS 互斥配置 | 构建期/启动期显式拒绝 |
| CDP-9 | 远程模式下私网 allowlist / execute_js 默认关闭仍生效 | 与 R4 BR 组同口径拒绝 |

## 五、批次 2：AG 容器形态（10 项，验收重点 §五.9）

| 用例 | 内容 | 通过标准 |
|---|---|---|
| CT-1 | Podman 构建成功（多阶段、worker -am package、browser-libs 隔离） | 镜像产出，构建日志无错误 |
| CT-2 | 非 root 启动：`podman run … id` 与进程 uid | 运行用户 taiyiflow（非 0） |
| CT-3 | 默认关闭矩阵：默认 worker.yml 启动，browser DISABLED / skills 关闭 / builtin-tools false | 日志与工具供应证实默认关闭；不建浏览器进程 |
| CT-4 | 缺 identity-validator / 缺 secret / 缺 auth.type 的负例启动 | 明确报错退出，非空实现约束生效 |
| CT-5 | 挂载适配器 + 验收配置，连接真实平台协同 WS | 收到 `connection.ready`，presence 在线（online-desktops/平台侧核对） |
| CT-6 | 真实派单：`POST /agents/client/collaborations` 指向该 worker | 收 `task.dispatch`→EchoTaskHandler 执行→`task.result` 回报，平台任务状态终态一致 |
| CT-7 | SIGTERM 停机：`podman stop`（drain-timeout 内） | 优雅停机日志、无残留进程、退出码 0 |
| CT-8 | 重启对账：再次启动同 workerId（同卷），核对 `tasks.fetch_recent` | 已完成任务不重放；仅明确 pending 未取消任务执行 |
| CT-9 | 卷与权限：worker.yml 只读挂载、技能卷只读、credentials 独立卷；workspace 内无凭证文件 | 挂载矩阵与文件检查通过 |
| CT-10 | 资源上限：`--memory 1g --cpus 1` 运行冒烟；INSTALL_CHROMIUM=true 变体构建（可选，耗时大，默认跳过并标注） | 限额下正常运行；Chromium 变体若跳过则明确标注"镜像内浏览器待验收" |

> 注：CT-10 的 INSTALL_CHROMIUM=true 全量变体涉及 VM 内下载 Chromium + 系统依赖，网络与耗时不可控；默认只验收 false 变体 + HEADLESS 配置负例（无浏览器时显式报错），变体构建列为可选项由用户决定。

## 六、批次 3：AH/AI 真实验收（依赖容器 worker 在线）

| 用例 | 内容 | 通过标准 |
|---|---|---|
| AH-1 | 首帧九字段快照：真实会话抓取首帧，与 RequestDefaults/yml 配置逐项对照（input_type/output_type=chat、client_type、auto_loop 默认 false 等） | 字段逐项一致，快照不漂移 |
| AH-2 | client_instructions 目录供应：显式目录加载、不扫 home | 首帧只含批准目录内容 |
| AH-3 | 同会话 attach/resume 首帧不漂移（复用 R4 会话） | available_tools/技能快照一致 |
| AI-1 | 长工具不误判：真实媒体理解（视频 59min 上限口径）或长 shell（配置短 idle 验证推导） | watchdog 按注册工具时长推导，不误杀 |
| AI-2 | tool-calls 对账：制造"已执行未回传"（回报前断连），重启后走 Outbox 补传。**口径修正（2026-12-01）**：网络冻结后 run 不会自行继续，attach 仅回放+冲刷 Outbox，必须再 `execution_mode=resume + checkpoint_id` 才驱动模型继续；正确顺序 attach（回放+Outbox 冲刷）→ resume。原"仅 attach 就能让模型继续"的期望作废 | attach→resume 全链路：不重新执行工具（executions=1）、平台结果一致、run 完成（DONE）、模型回传 marker |
| AI-3 | notification.v1：平台侧产生通知（派单/审批事件），worker 收 deliver→ack；REST recent 兜底 | 事件闭环，capability 与实现一致 |
| AI-4 | 子任务取消契约：派单后平台 cancel，worker 幂等短路、迟到结果不回报为成功 | 取消幂等、终态一致 |

## 七、批次 4：AJ/AK 真实验收

| 用例 | 内容 | 通过标准 |
|---|---|---|
| AJ-1 | AUTO 档高危 deny 矩阵：真实会话请求 rm/危险命令（含 find/git alias 盲区口径按已定案范围） | deny 清单逐项对照，模型文本不能绕过 |
| AJ-2 | 审批超时≠DENY：CONFIRM 档不回应审批直至超时 | 显式 timeout 结果，非静默 DENY |
| AJ-3 | PermissionRule 细粒度：yml rules（deny rm / ask schedule_delete）生效且技能文本不可反向修改 | 配置优先级 deny>ask>allow |
| AJ-4 | 多会话并行 resume：两个会话同时恢复 | 不互相阻塞，租约锁生效 |
| AK-1 | 浏览器参数别名 + search_files schema 别名：真实工具调用 | 别名映射成功且不放宽安全 |
| AK-2 | 白板技能过滤：供应清单不含白板技能 | 与 Electron 口径一致 |
| AK-3 | run_subtask 远程 detached：真实派单 detached 子任务，幂等对账；本地恒等待 | 取消契约联动（依赖 AI-4 通过） |

## 八、批次 5：AL 配置矩阵与文档审查

| 用例 | 内容 | 通过标准 |
|---|---|---|
| AL-1 | /config 配额消费：max_parallelism_subtask=0 时 run_subtask 不供应（需平台侧临时改配置，**若不可改则用真实值对照 + 标注 0 值待平台配合**） | 合并语义只收紧不放宽 |
| AL-2 | 新键容忍：真实 /config 含 ontology 等新键不报错 | 解析容忍 |
| AL-3 | 三层配置矩阵：Builder/yml/starter 同字段一致性抽查（client_type、shell 超时、subtask 限额） | 全矩阵一致 |
| AL-4 | Dashserv 网关身份文档审查：deploy 文档与后端 gateway_dashserv_* 配置对照 | 文档不伪装支持；**真实网关 401 矩阵已于 2026-12-02 真实验收通过（15/15，本机融合网关，报告 §一之四）** |
| AL-5 | REST 配套冒烟：health_check/version、quotas/credits、online-desktops | 真实响应与封装一致 |

## 九、风险与回退

1. **Podman 替代 Docker 的口径**：OCI 构建/运行语义等价，但 §五.9 原文写"Docker"；验收报告将明确记录"以 Podman 5.6.0 执行，Docker 专有编排（Recreate 策略等）不在本机验收范围"。是否接受由用户确认。
2. **VM 内构建网络**：首次构建需拉取 Maven 依赖与基础镜像；失败时回退方案为宿主机 `./mvnw package` 产物 + 仅 runtime 阶段的简化 Dockerfile（验收报告标注构建路径差异）。
3. **平台配置修改权限**：AL-1 的 0 值配额、AI-3 的通知触发依赖平台侧操作；无权限时降级为"真实值对照 + 待平台配合"，不伪造。
4. **网关项**：~~本机无 Dashserv，只做文档审查~~ 2026-12-02 已在本机融合网关完成真实 401 矩阵验收（15/15，报告 §一之四）。
5. **副作用控制**：EchoTaskHandler 无业务副作用；所有派单使用 `r5-acceptance-` 前缀 workerId 与独立会话，不触碰既有业务任务；验收后清理容器、外部 Chromium 与临时目录。
6. **失败即停**：任何用例失败先定位归类（SDK 缺陷/环境/用例预期），SDK 缺陷修复必须补对照单测 + `./mvnw install` 全量回归后重跑该批。

## 十、完成定义与产出

- 产出 `.github/prompts/acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md`：逐项结果、证据（日志/截图/平台任务 ID）、缺陷修复记录、明确"通过/失败/待环境"三态。
- 回填 capability-alignment 计划 §七状态表：AD/AG/AH–AL 按实际结果更新；未覆盖项（网关矩阵、Docker 编排、Chromium 镜像变体若跳过）保持"待执行"并写明原因。
- 更新 AGENTS.md 计划索引；沉淀长期记忆。
- **不得**以本地单测通过宣称真实验收通过；不得把"待环境"项计入通过数。

## 十一、决策点（2026-11-29 用户逐项定案）

| # | 决策 | 定案 |
|---|---|---|
| D1 | 是否接受 Podman 5.6.0 替代 Docker 执行容器验收（报告明确标注） | **接受 Podman 替代**，报告标注替代口径 |
| D2 | INSTALL_CHROMIUM=true 镜像变体是否本轮构建 | **本轮一并构建验收**（CT-10 变体不跳过） |
| D3 | 执行范围 | **分阶段：先批次 1+2（AD+AG），通过后继续 AH–AL** |
| D4 | 平台侧配置修改（AL-1 配额 0 值、通知触发） | **授权临时修改本地平台配置，验收后恢复** |