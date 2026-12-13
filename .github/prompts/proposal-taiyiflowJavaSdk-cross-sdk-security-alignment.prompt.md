# Proposal: TaiyiFlow Java SDK — 跨 SDK 安全对齐提案（H1 READONLY 白名单化 / M2 高危守卫补盲）

> **文档定位**：本提案由 Python SDK 仓（`../taiyiflow-pythonsdk`）14.3 安全审计（决策 Q13，方案 B，2026-11-29 定案）产出，编号沿用该审计的 **H1 / M2**，与本仓 gap-remediation 计划的 R1–R4/M1–M4 编号无关。两项缺口经三方（Java / Python / Electron）代码复核与离线实测确认为 **Java 与 Python 共有**，按 Python 权威计划 P4 决策「Java 刻意严于 Electron 的加固项全部跟随、偏差不在 Python 单独实施」的镜像原则，提交 Java 仓定案；Java 定案并实施后 Python 按同一语义跟随，避免两侧各自演化出第三套权限语义。
>
> **状态**：**Java/Python 双侧实施完成**（2026-12-01）。D1/D2/D3 经用户确认按推荐 **A/A/A** 定案（见 §四决策记录）；Python 仓已按 P4 模式先行跟随实施完成（全量 892 passed，Ruff/Mypy strict 全绿，闭环记录见其权威计划 §14.3「H1/M2 跟随实施」）；**Java 侧已于 2026-12-01 落地**——M2：`DangerousCommandGuard.indirectExecutionMessage`（find/gfind -exec/-execdir/-ok/-okdir/-delete + git -c/--config-env 注入键 alias.*/core.pager/editor/sshcommand/fsmonitor/diff.external/credential.helper/filter.*.clean|smudge|process）；H1：`PermissionPolicy.READONLY_TOOLS` 白名单 + `isReadOnly`（run_subtask 补入 MUTATING_TOOLS）、`PermissionGate` 白名单 DENY 置于规则匹配后（D3-A 显式 allow 豁免）、`ToolCatalog.visible` READONLY 同步白名单；对照单测 DangerousCommandGuardTest/PermissionGateTest/PermissionPolicyTest 扩充，R5 批次 4 AJ-1/2/3 真实验收 47/47 通过（`acceptance-taiyiflowJavaSdk-r5-boundary.prompt.md`）；docs/hooks.md 已同步（含破坏性收紧迁移指引）。~~Electron M2 同步待桌面团队排期~~ **Electron M2 已落地闭环**（2026-12-11 复核：`security.js:920` `indirectExecutionMessage` 已实现，含嵌套递归；三侧全部闭环，AT-C L-3c 回填）。**M2 后续扩展并同步到五个仓库（2026-12-13）**：Electron 复核时发现原 deny 矩阵之外仍有盲区（包装命令隐藏内层命令、行内变量加载器、`git config` 写入可执行键、分析预算耗尽），已在 Electron 补齐并提交 `574fb275`，随后按同一套拦截/放行矩阵同步到 Java、Python、Node SDK 与 Go CLI（五端均已提交、均未 push，提交号见 §二之 2.6 与 §三步骤 6）。
>
> **基线**：Java `fc769db`（main，2026-11-29 复核，已含缺口整改与授权到期增强，两项缺口在该基线仍存在）；Python `872e73f`（14.3 定向加固完成后）；Electron `src-electron/agent-runtime/security.js`（READONLY 白名单与守卫现状）。
>
> **权威依据**：`../taiyiflow-dev` 后端代码（协议权威，本提案不涉及协议变更）；`../taiyiflow-electron` 桌面智能体（后台适用行为参照）。所有结论附代码证据与可复现探针。

---

## 〇、结论摘要

| 编号 | 缺口 | 严重度 | 现状 | 建议 |
|------|------|--------|------|------|
| H1 | READONLY 策略为写操作黑名单制：名单外工具（MCP `c_*`、自定义注册工具、`run_subtask`）一律放行 | 高（默认策略即 READONLY，fail-open） | Java/Python 同构；Electron 为只读白名单制（fail-closed） | READONLY 分支改白名单制，`isMutating` 黑名单语义保留给 CONFIRM/ask/plan 过滤（D1） |
| M2 | AUTO 高危守卫对 `find -exec`、`find -delete`、`git -c alias.*` 三类间接执行载荷无覆盖 | 中（需 AUTO + 命令在白名单内才可触发） | 原为三端共有缺口，2026-12-01 前后 Java/Python/Electron 已全部补齐；2026-12-13 复核又发现包装命令、行内变量、git 额外入口、预算耗尽四类同类盲区，已在 Electron 及 Java/Python/Node SDK/Go CLI 五端补齐（详见 §2.6） | 已闭环。五端均已提交（均未 push）：Electron `574fb275`、Java `1d31574`、Python `220467c`、Node SDK `a8bb68f`、Go CLI `9013c74` |

两项均**不改变协议、事件、REST 契约**，只收紧客户端权限判定；对既有黑名单内的写工具行为完全不变。

---

## 一、H1 — READONLY 策略白名单化

### 1.1 现状与证据

**Java**（`taiyiflow-sdk-core`）：

- `hooks/PermissionPolicy.java:13-19`：`MUTATING_TOOLS` 固定 20 项写工具名单；`isMutating()`（:31-41）对浏览器/桌面工具按前缀 + 只读后缀白名单判定，**其余工具仅查黑名单**，名单外返回 `false`。
- `core/security/PermissionGate.java:68-70`：`effective == READONLY && mutating` 才 DENY；非 mutating（含全部未分类工具）落到 :110-112 `if (!mutating) return allow()`。
- `core/security/PermissionGate.java:16-24` 类注释已如实登记该偏差：*"Java has no 'unclassified → confirm' bucket; classification reuses PermissionPolicy#isMutating (non-mutating → allow)"*。
- `core/plugin/ToolCatalog.java:58-60`：READONLY 下工具目录可见性同样只按 `!isMutating` 过滤——未分类写工具不仅可执行，还会**出现在首帧工具清单里供模型选用**。
- 默认值放大影响：`TaiyiAgent.Builder`（TaiyiAgent.java:622）与 `PermissionSettings.Builder`（PermissionSettings.java:60）默认 `READONLY`；starter `TaiyiFlowProperties.java:76` 默认 `READONLY`。即**开箱默认配置下 fail-open**。

**Python**（同构，`src/taiyiagent/hooks.py:111-132` `MUTATING_TOOLS` + `security/gate.py`，类注释同样登记四条偏差）——本提案定案后跟随，不单独实施。

**Electron**（仲裁参照，`src-electron/agent-runtime/security.js`）：

- :195-200 `READONLY_TOOL_NAMES` 只读白名单（17 项）；:228-233 `readOnlyClientTool()`。
- :1040-1042 `mode === 'readonly' && !isReadOnly` → **DENY**，名单外一律拒绝（fail-closed）。
- :1073-1077 非 readonly 模式下未分类工具 → **confirm**（"尚未配置只读/写操作分类"），Java/Python 无此桶（本提案不要求移植该 confirm 桶，见 D1 方案边界）。
- :188-193 `MUTATING_TOOL_NAMES` 含 `run_subtask`；Java `SubtaskOrchestrator.java:67` 注册了 `run_subtask` 但 `MUTATING_TOOLS` 未含——**READONLY 下可派生子任务**，子任务能力快照虽受 `allowedTools` 约束，但子任务内部工具执行不再受父会话 READONLY 策略逐工具约束，构成策略旁路。

### 1.2 离线实测（2026-11-29，Java fc769db，JDK 25 `java -cp taiyiflow-sdk-core/target/classes` 直跑探针）

```text
READONLY read_file          -> isMutating=false (ALLOW)   ← 预期行为
READONLY shell              -> isMutating=true  (DENY)    ← 预期行为
READONLY run_subtask        -> isMutating=false (ALLOW)   ← 缺口
READONLY c_myserver_any_tool-> isMutating=false (ALLOW)   ← 缺口（MCP 工具，命名见 McpToolClient.java:67）
READONLY custom_write_tool  -> isMutating=false (ALLOW)   ← 缺口（使用方 register 的任意写工具）
```

Python 侧同载荷结论一致（14.3 审计记录，plans/001 §14.3）。

### 1.3 影响面

- 任何以默认 READONLY 装配、同时注册 MCP 服务器或自定义工具的 TaiyiAgent/DigitalWorker：模型可调用未分类写工具（写文件、发请求、改外部系统），READONLY 承诺失效。
- `run_subtask` 在 READONLY 下可执行，与 Electron 行为不一致。
- 该缺口是 **Java 原生设计边界**（类注释已声明），非 Python 移植偏差；因此修复必须在 Java 定案，Python 跟随。

### 1.4 建议方案（D1 待决策）

**方案 A（推荐）：READONLY 分支白名单化，黑名单语义保留**

1. `PermissionPolicy` 新增 `READONLY_TOOLS` 白名单与 `public static boolean isReadOnly(String toolName)`：
   - 浏览器/桌面工具沿用现有前缀 + 只读后缀判定（已是白名单制，不变）；
   - 内置只读名单按 Java 实际注册工具收编：`read_file`、`glob_files`、`search_files`、`list_files`、`search`、`grep`、`task_list`、`task_output`、`process_list`、`process_output`、`ask_user`、`skill_list`、`skill_fetch`、`image_understanding`、`audio_understanding`、`video_understanding`、`schedule_list`、`schedule_runs`、`session_context`（Electron 17 项中 `terminal_capture/terminal_read/get_sso_token` 为桌面专有，Java 未注册，不引入；`list_files/search/grep/process_list/process_output` 为 Java/Python 已注册的只读工具，Electron 名单未列但语义只读，纳入白名单）。
2. `PermissionGate.decide()` READONLY 判定改为 `effective == READONLY && !PermissionPolicy.isReadOnly(name)` → DENY（规则 DENY/ASK 优先级保持在前，显式 `allow` 规则是否可豁免见 D3）。
3. `ToolCatalog.visible()` READONLY 过滤同步改 `isReadOnly`，保证目录与执行判定一致（否则模型仍会看到不可执行的工具）。
4. `MUTATING_TOOLS` 补 `run_subtask`（与 Electron 对齐；影响 CONFIRM 下 ASK、ask/plan 模式禁用、目录过滤——均为收紧）。
5. **`isMutating` 语义与名单其余部分不动**：CONFIRM 的 ASK 范围、ask/plan 请求模式过滤、非 READONLY 的未分类放行行为全部维持现状，控制爆炸半径。Electron 的"未分类 → confirm"桶**不在本提案范围**（会显著改变 CONFIRM 交互频率，如需对齐另立提案）。

**方案 B（最小修补）**：仅把 `run_subtask` 加入 `MUTATING_TOOLS`，MCP/自定义工具维持放行并在文档声明。不推荐：默认 READONLY 的 fail-open 主缺口仍在。

**兼容性**：方案 A 属**破坏性收紧**——现依赖"READONLY + MCP/自定义工具放行"的使用方会被 DENY。缓解：
- 逃生通道已存在：`PermissionSettings.rules` 显式 `allow` 规则（`PermissionGate.matchRules`）或自定义 `PermissionHook`；提案要求 READONLY 白名单 DENY 判定**放在规则匹配之后**，使 `allow` 规则可显式豁免单个工具（D3）。
- CHANGELOG 显著标注 + 迁移说明（`docs/hooks.md` 权限段）；建议随下一个 minor 发布。

### 1.5 测试与验收

- `PermissionGateTest` 新增：READONLY 下 `c_srv_tool`/自定义名/`run_subtask` → DENY；白名单 19 项逐一 ALLOW；显式 `allow` 规则豁免路径 ALLOW；CONFIRM/ask/plan 行为回归不变。
- `ToolCatalog` 测试：READONLY 目录不含未分类工具、含全部白名单工具。
- `./mvnw test` 全绿；`PermissionGate` 类注释偏差清单同步改写（删除"non-mutating → allow"条目，登记新边界）。
- Python 跟随项（Java 定案后）：`hooks.py` 增 `READONLY_TOOLS`/`is_read_only`，`security/gate.py` 同步，SECURITY.md 边界声明第 1 条撤销，跨 SDK 提案标记闭环。

---

## 二、M2 — 高危守卫补间接执行盲区（find -exec / find -delete / git -c alias）

### 2.1 现状与证据

- Java `core/security/DangerousCommandGuard.java`（759 行）：`guard()`（:111-145）串行检查 dangerous/forkBomb/reverseShell/sensitiveFile/networkDownload/destructive/scriptDestructive/windowsDestructive/dynamicExecution/deepNestedScript，**无任何 `find`/`git` 间接执行分支**（全文无 `"find"`/`"git"`/`-exec`/`-delete`/`alias` 规则）。
- `ShellCommandAnalysis` 只提取 `argv[0]` 为候选（`Candidate.executableBase`），`find … -exec rm …` 的候选是 `find`，`rm` 载荷不进入任何候选；`git -c alias.x='!rm -rf /' x` 的候选是 `git`，alias 定义体不被解析。
- Shell 白名单（`plugins/shell/ShellPlugin.java:46`）同样只比对 `argv[0]`：`find`/`git` 是常见白名单成员，一旦放行即整条命令放行。
- Electron `security.js` 守卫（:608-947）与 `shell-command-analysis.js` 同样无覆盖（grep 无 find/-exec/alias 规则）——**三方共有缺口**，不是 Java/Python 移植遗漏。
- Python `security/command_guard.py` 同构（14.3 审计已实测）。

### 2.2 离线实测（2026-11-29，Java fc769db 直跑 `DangerousCommandGuard.guard`；Python 侧 14.3 审计同载荷结论一致）

```text
PASS(漏拦) | opaque=false | find . -name '*.py' -exec rm -rf / {} +
PASS(漏拦) | opaque=false | find / -delete
PASS(漏拦) | opaque=false | git -c alias.x='!rm -rf /' x
DENY: 检测到脚本语言调用删除命令，已拦截。 | python -c "import os; os.system('rm -rf /')"
DENY: 检测到脚本语言递归删除目录，已拦截。 | python -c 'import shutil; shutil.rmtree("/")'
```

注意 `opaque=false`：三类载荷被解析器"成功"解析，不触发 CONFIRM 档的 opaque 兜底确认，AUTO 档直接放行。

### 2.3 触发条件与严重度

需同时满足：策略 AUTO（或规则显式 allow）+ `find`/`git` 在 Shell 白名单内 + 模型生成/被注入恶意命令。默认 READONLY/CONFIRM 下 shell 本身被 DENY/ASK，故定级**中**；但 AUTO 是无人值守数字员工的推荐档位，且 prompt-injection 场景下载荷可由外部内容诱导生成。

### 2.4 建议方案（D2 待决策）

在 `DangerousCommandGuard` 新增一个检查函数（建议名 `indirectExecutionMessage(Result analysis)`），插入 `guard()` 链 `destructiveActionMessage` 之后，规则**只收紧不放宽**：

1. **find 执行类**：候选 base 为 `find`（含 `gfind`）且 args 含 `-exec`/`-execdir`/`-ok`/`-okdir` → 提取其后到 `;`/`+` 之前的子命令首个 token：
   - 子命令 base ∈ 现有高危集合（`rm`/`sh`/`bash`/`zsh`/`dd`/`mkfs*`/`chmod`/`chown`/`mv` 等，复用 `HIGH_RISK_EXECUTABLES` 与 destructive 判定）→ DENY；
   - **保守选项（推荐）**：`-exec`/`-execdir` 一律 DENY（`find -exec` 在数字员工场景极少合法必需，误杀成本低于漏拦成本；`-ok`/`-okdir` 交互式可同样处理）。二选一由 D2 定案。
2. **find 删除类**：base `find` 且 args 含 `-delete` → 检查路径操作数是否命中现有 `SYSTEM_CRITICAL_PATHS`/`SYSTEM_DIRECTORIES`/家目录片段；**保守选项（推荐）**：`-delete` 一律 DENY（删除范围由谓词决定，静态判定不可靠）。
3. **git 配置注入类**：base `git` 且存在 `-c`/`--config-env` 参数，其值匹配 `alias.*`、`core.pager`、`core.editor`、`core.sshCommand`、`core.fsmonitor`、`diff.external`、`filter.*.clean/smudge`、`credential.helper` 等可执行注入键 → DENY；其中值以 `!` 开头的 alias 定义体再递归过一次现有守卫（复用 `dynamicExecutionMessage` 的嵌套预算，防绕过）。
4. **不扩解析器**：不改 `ShellCommandAnalysis` 候选提取（改动面大、影响 opaque 语义与规则前缀匹配），全部在守卫层按 args 模式判定，与现有 `windowsDestructiveMessage` 等风格一致。

**同步义务**：Java 定案实施后，Python `command_guard.py` 与 Electron `security.js` 按同一 deny 矩阵移植（Electron 侧由桌面团队按本提案跟进）；三仓测试用例载荷保持一致（含上文五条实测载荷 + 良性反例 `find . -name '*.py'`、`git -c color.ui=always status`、`git log` 不得误杀）。

### 2.5 测试与验收

- `DangerousCommandGuardTest` 新增 deny 矩阵：三类载荷各含变体（`-execdir`、`-ok`、`--config-env`、大小写、`gfind`）；良性反例 assertAllowed。
- `PermissionGateTest` AUTO 档端到端：`shell` + 上述载荷 → DENY。
- `./mvnw test` 全绿；守卫类注释与 `docs/hooks.md`/`docs/plugins.md` 高危拦截清单同步。
- Python 跟随项：`command_guard.py` 增 `_indirect_execution_message`，`tests/unit/test_security_hardening.py` 补同载荷用例，SECURITY.md M2 边界声明撤销。

### 2.6 扩展：原矩阵之外的盲区（2026-12-13）

**发现经过**：Electron 侧复核 M2 落地情况时确认原三类载荷已闭环，但同一思路（"外层命令在白名单内，真正要执行的命令藏在参数里"）还有四类载荷能绕过全部守卫，且五端共有。

| 盲区 | 示例载荷（AUTO 档原为放行） | 处理 |
|------------|------|------|
| 取值型包装命令 | `xargs rm -rf ~`、`timeout 5 rm -rf /`、`nice -n 5 sudo reboot`、`doas`、`strace`、`watch` | 解析器解开 `xargs`/`timeout`/`nice`/`doas`/`strace`/`watch`（`watch` 按 `sh -c` 拼接语义），内层命令进入候选；解开不消耗脚本嵌套预算 |
| 多调用二进制 | `busybox rm -rf /`、`busybox -c "…"`、`toybox …` | 按小程序名展开，`busybox -c` 按 `sh -c` 脚本分析 |
| 行内变量加载器 | `FOO=bar rm -rf /`、`GIT_PAGER=evil git log`、`EDITOR=vim git commit`、`export GIT_CONFIG_KEY_0=core.pager; git log` | `VAR=value` 记入环境赋值表而非占用命令位，再按加载器键清单拦截；键清单在原有基础上补 `git_pager`、`pager`、`git_editor`、`git_sequence_editor`、`git_external_diff`、`editor`、`visual` |
| git 额外入口 | `git config alias.x '!rm -rf /'`、`git difftool -x evil.sh`、`git clone 'ext::…'`、`git --exec-path=/tmp/evil`、`git -c submodule.x.update='!…'` | `git config` 写入可执行键（读取、`--unset`、非可执行键放行）、`difftool -x/--extcmd`、`ext::` 传输、带值的 `--exec-path`、`submodule.<名>.update` 键 |
| 分析预算耗尽 | 64 条无害命令占位后接 `rm -rf /` | 候选数或输入长度超预算时放宽预算重分析（16384 候选 / 1 MB），仍耗尽则拒绝 |

**统一约束**：包装命令不得隐藏内层命令——`<包装> X` 的判定必须与 `X` 单独出现时一致；只收紧不放宽；不新增确认弹窗（AUTO 档下高危漏放补守卫，而非恢复确认）。

**各端落点**：

| 仓库 | 守卫 | 解析器 | 状态 |
|------|------|--------|------|
| Electron | `security.js`：`gitConfigWriteMessage`、`gitIndirectExecutionMessage`、`guardLoaderEnv`、`OVERFLOW_ANALYSIS_LIMITS` | `shell-command-analysis.js`：`unwrapValueWrapper`、`unwrapAppletWrapper`、`envAssignments` | 已提交 `574fb275`（2026-12-13，未 push） |
| Java | `DangerousCommandGuard.java`：`indirectExecutionMessage` 扩展、`gitConfigWriteMessage`、`gitIndirectExecutionMessage`、`loaderEnvMessage` | `ShellCommandAnalysis.java`：`Limits.OVERFLOW` | 已提交 `1d31574`（main） |
| Python | `command_guard.py`：`_git_indirect_execution_message`、`_git_config_write_message`、`OVERFLOW_ANALYSIS_LIMITS` | `shell_analysis.py`：`AnalysisLimits`、`env_assignments` | 已提交 `220467c`（main，含 `SECURITY.md`、`CHANGELOG.md`） |
| Node SDK | `src/security/command_guard.ts` | `src/security/shell_analysis.ts`：`OVERFLOW_ANALYSIS_OPTIONS` | 已提交 `a8bb68f`（main） |
| Go CLI | `security_helpers.go`：`guardIndirectExecution`、`gitIndirectExecutionMessage`、`guardLoaderEnvAssignments` | `splitShellSegments` 及包装展开 | 已提交 `9013c74`（feature/background-attention）；Go 原无 M2 守卫，本次首次补齐 |

**验证**：五端全量测试通过；各端另用同一套独立矩阵探测（31 条应拦截、15 条应放行），结果均无偏差。Go CLI 有一处未覆盖：经 `EnvOverrides` 参数传入的加载器变量未按键清单检查，目前只检查命令行上的赋值。

**已接受的代价**（AUTO 档下以下良性命令会被拒）：`PYTHONUNBUFFERED=1 python x.py`、`LD_LIBRARY_PATH=… ./bin`、`GIT_PAGER=cat git log`（改用 `git --no-pager`）、`git config alias.st status`、`git -c submodule.x.update=none …`、`EDITOR=vim git commit`。

---

## 三、实施顺序与工作量

| 步骤 | 内容 | 预估 |
|------|------|------|
| 1 | D1/D2/D3 定案（本仓维护者） | ✅ 2026-11-29 按推荐 A/A/A 定案（用户确认） |
| 2 | M2 守卫补盲 + 测试（无兼容性破坏，可先行） | ✅ 2026-12-01 Java 落地（indirectExecutionMessage + DangerousCommandGuardTest 扩充；AJ-1 真实 deny 矩阵通过） |
| 3 | H1 白名单化 + ToolCatalog 同步 + run_subtask 入黑名单 + 测试 + 文档/CHANGELOG | ✅ 2026-12-01 Java 落地（READONLY_TOOLS/isReadOnly + PermissionGate D3-A + ToolCatalog.visible 同步 + docs/hooks.md 迁移指引；AJ-3 真实验收通过） |
| 4 | Python 仓跟随实施（P4 模式，独立提交） | ✅ 2026-11-29 完成（先行落地，892 passed 门禁全绿） |
| 5 | Electron 侧 M2 同步（按本提案 deny 矩阵） | ✅ 2026-12-11 复核确认已落地（`security.js` `indirectExecutionMessage`，含嵌套递归） |
| 6 | M2 扩展：补包装命令、行内变量、git 额外入口、预算耗尽四类盲区，并同步到 Java / Python / Node SDK / Go CLI（见 §2.6） | ✅ 2026-12-13 五端代码与测试落地并提交（均未 push）：Electron `574fb275`、Java `1d31574`、Python `220467c`、Node SDK `a8bb68f`、Go CLI `9013c74` |

M2 与 H1 相互独立，可分批合入；H1 属破坏性收紧，建议随 minor 版本并在 CHANGELOG 标注迁移指引。

---

## 四、决策点

| 编号 | 问题 | 选项 | 建议 |
|------|------|------|------|
| D1 | H1 修复范围 | A：READONLY 白名单化（isMutating 保留）；B：仅补 run_subtask | **A**。B 不解决默认 fail-open 主缺口 |
| D2 | M2 find 判定粒度 | A：`-exec`/`-delete` 一律 DENY；B：提取子命令/路径按现有高危集合判定 | **A**（保守）。静态判定 find 谓词作用域不可靠，误杀可由显式 allow 规则豁免 |
| D3 | READONLY 白名单 DENY 与显式 allow 规则的优先级 | A：规则 allow 可豁免（DENY 判定置于规则匹配后）；B：白名单绝对优先 | **A**。保留使用方逃生通道，与现有规则引擎语义一致；规则本身是显式受信配置 |

**决策记录（2026-11-29）**：D1=A、D2=A、D3=A，均按推荐方案定案，决策人为用户（root，经 Python 仓会话确认）。Python 仓同日先行跟随实施（P4 模式）：`hooks.py` 新增 `READONLY_TOOLS`（19 项，按 Python 实际注册只读工具收编）与 `PermissionPolicy.is_read_only()`、`MUTATING_TOOLS` 补 `run_subtask`、gate 白名单 DENY 置于显式 allow 规则之后、工具目录 READONLY 过滤同步；`command_guard.py` 新增 `_indirect_execution_message`（find `-exec/-execdir/-ok/-okdir` 与 `-delete` 一律 DENY；git `-c`/`--config-env` 可执行配置键 DENY，`!` alias 体递归复查；eval/env -S 嵌套联动）。Java 实施时按同一语义落地（白名单按 Java 实际注册工具收编，允许两仓名单存在工具集差异），落地后回填本节与 §六。

---

## 五、风险与回退

| 风险 | 影响 | 缓解/回退 |
|------|------|-----------|
| H1 收紧破坏存量 READONLY + MCP/自定义工具部署 | 工具调用被 DENY | 显式 allow 规则/自定义 PermissionHook 豁免；CHANGELOG 迁移指引；必要时按 D1-B 降级 |
| M2 误杀合法 `find -exec`/`git -c` 用法 | 少量良性命令被拒 | D2-B 细粒度判定；或 allow 规则豁免；deny 消息给出明确原因便于使用方配置 |
| 五端不同步落地产生语义漂移 | 同一载荷在不同端判定不一致 | 本提案作为唯一 deny 矩阵权威（原矩阵见 §2.4，扩展矩阵见 §2.6）；Python 跟随项已登记其权威计划 §14.3；Electron 已闭环，Node SDK 与 Go CLI 随 2026-12-13 扩展首次纳入，提交状态见 §三步骤 6 |
| 与既有 Phase AH–AL / R1–R4 测试回归 | 权限相关断言失败 | 改动只收紧名单外分支，黑名单内行为不变；`PermissionGateTest`/`DangerousCommandGuardTest` 全量回归 |

---

## 六、完成定义

1. ✅ D1/D2/D3 定案记录回填本文档（2026-11-29，用户确认，A/A/A，见 §四决策记录）。
2. ✅ Java 代码 + 测试落地（2026-12-01），`./mvnw test` 全绿，`PermissionGate` 偏差注释与 docs/hooks.md 同步；R5 批次 4 AJ-1/2/3 真实验收 47/47 通过。
3. ✅ Python 跟随实施完成并在其权威计划 §14.3 回填闭环（2026-11-29，「H1/M2 跟随实施」小节）；SECURITY.md 对应边界声明已撤销并移入保护清单。
4. ✅ Electron M2 同步已落地并复核（2026-12-11）。
5. ✅ 本提案状态已更新为"Java/Python 双侧实施完成"（2026-12-01）；真实验收以 R5 批次 4 AJ-1/2/3 为准，非仅本地测试。
6. ✅ M2 扩展已在 Java / Python / Node SDK / Go CLI 四仓提交（提交号见 §三步骤 6）。
7. ⬜ 遗留：五端提交均未 push；Go CLI 经 `EnvOverrides` 传入的加载器变量尚未检查。

---

## 附：证据索引

| 事实 | 位置 |
|------|------|
| Java 黑名单 20 项 | `taiyiflow-sdk-core/.../hooks/PermissionPolicy.java:13-19` |
| Java READONLY 判定 | `taiyiflow-sdk-core/.../core/security/PermissionGate.java:68-70,110-112` |
| Java 偏差自认注释 | `PermissionGate.java:16-24` |
| Java 目录过滤同源 | `taiyiflow-sdk-core/.../core/plugin/ToolCatalog.java:58-60` |
| Java 默认 READONLY | `TaiyiAgent.java:622`、`PermissionSettings.java:60`、starter `TaiyiFlowProperties.java:76` |
| run_subtask 注册但不在黑名单 | `taiyiflow-sdk-core/.../core/subtask/SubtaskOrchestrator.java:67` |
| MCP 工具命名 `c_<server>_<tool>` | `taiyiflow-sdk-core/.../transport/mcp/McpToolClient.java:67`、`StdioMcpManager.java:43` |
| Electron 只读白名单 + fail-closed | `taiyiflow-electron/src-electron/agent-runtime/security.js:195-200,228-233,1040-1042` |
| Electron 未分类 confirm 桶 | `security.js:1073-1077` |
| Electron MUTATING 含 run_subtask | `security.js:188-193` |
| Java 守卫无 find/git 分支 | `DangerousCommandGuard.java:111-145`（guard 链全量） |
| Shell 白名单只比对 argv[0] | `taiyiflow-sdk-plugins/.../plugins/shell/ShellPlugin.java:46` |
| Python 同构与审计定案 | `../taiyiflow-pythonsdk/plans/001-python-sdk-implementation.md` §14.3、决策 Q13；`SECURITY.md` 边界声明 |
| 离线探针实测（Java fc769db / Python 872e73f） | 本文 §1.2、§2.2（2026-11-29） |