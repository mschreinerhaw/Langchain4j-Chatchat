# OpenCode v2.4.5 原生能力审计

本次审计以生产 API 提交 `c8152ee975b27f2eee6a8c4956b5881a0224e391` 和生产 Executor 配置中的 OpenCode Worker 为基线。Worker 镜像为 `sha256:e6391e6007a58fadb171e125a5976d5c6345a3108e2c9cb30b46a521a656ec3e`。在独立容器中运行该镜像的程序，版本回执为 `opencode v2.4.5`。上游标签对应提交 `891bb1ba27226896e237752663fa4d9e5067ed1d`。镜像标签记录 Linux x64 发布包 SHA-256 `51a439e5522d4dd05c2ac8e97cf3cfddeffdc3d4116f644acb901741d940fdff`，镜像构建时校验发布包。上游 SDK 包 `@opencode/sdk` 在该标签为 v2.4.5。Runtime OS 通过 Worker 内部的原生 Server HTTP API 通信，未引入该 SDK 作为依赖。本文以锁定标签为准。 [上游发布](https://github.com/anomalyco/opencode/releases/tag/v2.4.5) · [锁定版本 SDK](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/sdk/package.json)

Java 负责授权和调度，生产 OpenCode Worker 通过受控模型代理连接供应商。OpenCode 保留自己的 Session、工具循环及模型上下文。普通问答的直接模型路径仍由 Java 路由。业务 MCP 继续由 Java 授权取数，再交付冻结数据。通用 MCP 是单独的接入缺口。

## 能力矩阵

状态反映平台当前接入情况。源码命中与原生 API 探针用于定位差异，完整接入需要对应 Web、运行结果和安全证据。权限表中的拒绝属于现行策略，单独记录审批状态。

| 编号 | v2.4.5 原生入口 | Runtime OS 现状和证据 | 下一项验收或整改 |
| --- | --- | --- | --- |
| OC01 基础模型交互 | Session prompt、turn events | 部分接入。直接问答已有生产回执。OpenCode 只把文本结束事件投影到监控 | 分开验证直接问答与原生流式回合 |
| OC02 文件操作 | read、edit、write、patch | 部分接入。Worker 权限映射包含 read 和 edit，输入快照有只读存储约束。历史已交付程序与产物 | 核对 write、patch 和目录遍历的实际权限动作与 Web 文件变更 |
| OC03 代码检索 | glob、grep、read | 已配置。按平台授权启用 glob 和 grep | 用同一多文件项目复测定位、搜索结果及调用记录 |
| OC04 终端 | shell、shell events、PTY | Worker 未开放原生 Shell。用户命名空间方案在现有策略下实测失败。独立探针已确认原生 Shell 入口接受指定的可执行文件 | 验证独立命令执行环境、凭证隔离、依赖网络和实时输出 |
| OC05 代码开发 | 编辑工具、shell、测试及修复由 Agent 循环执行 | 部分接入。有 Python 交付历史证据。通用应用构建及依赖安装未验收 | 在同一受限环境比较独立 Python 工程与 Web 工程 |
| OC06 Agent | agent 配置、Session agent API | 候选按签名任务类型选择受治理的 Agent 配置。原生协议已验证切换，浏览器已启动候选任务 | 用有效模型验证各配置的输出和继承权限 |
| OC07 Subagent | subagent tool、子 Session | 候选支持观测已核验的后代 Session，并在原生服务重启后恢复归属。模型调度权限尚未启用 | 验证模型主动调度、子任务预算、取消和工作区写入边界 |
| OC08 Skills | skill 发现及激活、原生 Skill 目录 | 部分接入。有原生发现、激活和 Worker 转发事件的证据 | 复测系统、用户、项目三层优先级及引用资源 |
| OC09 Commands | Session command API、命令配置 | 平台没有对应入口 | 用受治理的原生命令运行并确认参数和会话归属 |
| OC10 Plugins | 原生插件、事件和工具扩展 | 未验收第三方插件接入，平台 Worker 配置未提供托管的插件清单 | 建立来源校验、隔离执行和插件生命周期测试 |
| OC11 MCP | MCP Server 配置、工具注册 | 部分接入。已有受控本地 Python MCP；业务 MCP 走 Java；通用授权 MCP 缺少平台配置链路 | 验证单独的通用服务授权，网络范围和业务数据边界分别测 |
| OC12 Session | create、message、prompt、interrupt、fork | 部分接入。探针验证同 ID 重启、原生游标跨页。本次修复回合结果读取。原生分支没有 Web 接入 | 回归跨 Worker 执行中断、旧 Worker 停止确认和原生分支 |
| OC13 上下文 | compaction、原生上下文 | 原生循环保留。平台配置模型上下文和输出上限，压缩、恢复和指标缺少证据 | 对照长会话压缩前后上下文及实际供应商用量 |
| OC14 权限 | 原生 permissions、审批 API | 部分接入。Worker 由拒绝默认规则和明确授权动作组成；未桥接原生审批 | 用户身份、Session、请求 ID 三重校验后投递审批并记录回执 |
| OC15 用户交互 | question、form | 已有平台交互机制，OpenCode 原生表单尚未桥接 | 用一次真实原生提问和回复验证原 Session 继续执行 |
| OC16 任务控制 | interrupt、wait、Session 持久化 | 部分接入。有取消和中断恢复历史证据。探针确认原生 idle 中断回执 | 同权限对照取消进程、超时以及交付的部分产物 |
| OC17 模型 | provider、model、Session model API | 部分接入。配置为 Runtime 模型代理，校验模型 ID、上下文及输出预算 | 逐模型验证参数、缓存统计及供应商回执 |
| OC18 多任务 | 多 Session、每 Session 生命周期 | 生产 OpenCode 有独立 Worker 受限存储。单 Worker 是既有部署安排 | 在开放并发前测试独立磁盘限额、并发释放及队列 |
| OC19 Git | Shell、项目 VCS、worktree | 未验收平台 Git 工作流，通用 Shell 尚未开放 | 使用隔离的本地仓库验证状态、差异及分支操作 |
| OC20 撤销恢复 | 原生 revert、snapshot | 未接入平台 Web 交互 | 核对回滚前后文件哈希、会话历史及归档版本 |
| OC21 项目配置 | 原生配置、项目指令 | 部分接入。平台生成受保护配置，并分发原生 Skill 目录 | 验证项目配置的正常优先级和权限覆写拒绝 |
| OC22 事件 | /api/event、文本、工具、压缩与表单事件 | 已订阅主 Session SSE，文本目前只投影结束事件 | 支持可见文本增量，按事件类型区分实时与可回放证据 |
| OC23 附件 | Prompt 文件及相关输入、附件协议 | 部分接入。平台通过授权工作区交付文件；Worker prompt 提交 text | 对照文件和支持模型的原生图片附件，验证授权一致 |
| OC24 语言工具 | 对应版本的语言服务及项目工具 | 待验证。当前平台未提供可确认的 LSP 配置和诊断证据 | 核对实际工具注册、语言依赖及诊断 |
| OC25 其他扩展 | 原生 Server 外的桌面、TUI、实验功能 | 待逐项识别。桌面权限和表单的用户交互不能用 API 存在代替验收 | 分别标记客户端专属、实验性和稳定能力 |

入口依据。 [Server API](https://opencode.ai/docs/build/api) · [Tools](https://opencode.ai/docs/tools/) · [Agents](https://opencode.ai/docs/agents/) · [配置](https://opencode.ai/docs/config/) · [权限](https://opencode.ai/docs/permissions/) · [锁定版本 Session API](https://github.com/anomalyco/opencode/tree/v2.4.5/packages/core/src/plugin/skill/opencode/api/session)

## 已修复的集成缺陷

原生消息 API 有分页，指定首屏排序后，后续请求使用不透明游标。Worker 此前只取第一页，按消息数组位置查找绑定请求。长回合或长历史下，绑定请求可能不在该页，Worker 会报任务消息缺失。Worker 也优先返回临时订阅收到的文本片段，订阅缺片时可能交付不完整。

候选代码从最新记录倒序按游标读取，读到当前绑定的用户消息即停止，再按原顺序交付该回合的文本。遇到更新的用户回合会报错，避免错误关联。回合文本优先使用原生持久化内容。恢复时用原生类型过滤检查已持久化的用户消息。原生 Session 继续负责历史、工具回执和上下文。 [锁定版本消息分页契约](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/core/src/plugin/skill/opencode/api/session/message.md)

## 测试证据与发布门禁

| 分组 | 本轮证据 | 可得结论 |
| --- | --- | --- |
| A 原生 CLI | 以生产 Worker 原镜像运行 `opencode --version` | 版本身份已验证。模型驱动 CLI 场景待测 |
| B 原生 Server | 同一 Worker 镜像派生只读、无网络测试容器，实际执行原生 Session、幂等提交、Skill 激活、Agent 切换、每页一条的消息翻页和 Server 重启 | 原生协议检查通过。测试未调用模型 |
| C 平台 Worker | 46 项 Linux 回归无跳过，覆盖跨页取回绑定回合、文本顺序、权限边界、Skill 分发及恢复控制 | 候选 Worker 定向回归通过 |
| D Web 普通问答 | 生产基线任务 `f0dadee1-ce6c-4623-a17f-12d6e9525818`，模型 `qwen3.8-omni-flash`，模型网关请求 1 次、220 Token、首 Token 714 ms | 验证普通问答及监控入口。该任务走直接模型路径 |
| D Web OpenCode | 18100 真实任务 `native-20d2e2e79b0245e5082c7a8d54deb031914b1b823bd392005dea74442f2a45a6`，Session `ses_2a4ea02d42dc9d9b2cf1f97fe3d36566` | 同一模型真实调用 8 次、32,683 Token，Python 执行 1 次。Python、JSON、PNG 下载 SHA-256 与归档一致，样例总和独立核验通过 |
| D Web OpenCode 续问 | 18100 候选 Worker 续问 `native-aaf0ba6e99d3db986b976aedd5b8df50d66908bb618d1f226ad6ccd09a419a7e` | 新 Worker `e58098c2-ccb7-46ad-a43f-7d3c19a7b530` 从同一原生 Session 接续，执行代次变更。模型调用 5 次、40,602 Token，Python 复核脚本 `recheck.py` 退出码为 0，Markdown 报告已下载并核对 SHA-256 |

复测命令 `node --test cline-agent-server/test/opencode-transcript.test.mjs coding-agent-node/test/engine-adapter.test.js`。原生 Linux 检查使用 `node coding-agent-node/scripts/verify-opencode-native.mjs /opt/runtime-os/opencode/opencode`。检查程序要求固定版本的原生二进制。服务器证据位于 `/mnt/disk01/ros-opencode-v245-audit-20261209`。

T01 已有直接问答基线。T03 已验证单个 Python 程序的生产执行和交付。该任务未选择附件，也未读取业务数据。登记了一个 48 字节的授权范围文件 `authorized-input-scope.json`。T08 和 T09 有原生协议证据。完成态跨 Worker 续问已在生产复验。T16 的运行中断恢复、T23 对既有源文件的修改与文件哈希校验，以及其余场景的四组同条件对照尚未完成。首次执行与续问的任务内容和历史不同，两轮 Token 总数只是观测值。平台附加开销与原生差值尚无对照数据。

发布时固定上游版本、Worker 镜像、模型、授权、预算及初始工作区。相同任务在原生 CLI、Server 和 Runtime OS 执行，记录供应商回执，使用真实 Web 验证用户交互。高随机性任务各执行三轮。按通过的适用稳定能力数除以适用稳定能力总数统计覆盖率。待验证项留在总数内。分别记录四项指标，包括原生能力覆盖率、同条件原生到平台的已证实退化、平台附加模型调用与耗时、安全与权限回归。Cline 可用相同证据结构，对照其自身稳定版本。

按本轮确认，真实 Web 测试使用 18100。会话分页修复使用生产原 Worker 镜像构建，仅替换平台的两个适配器脚本，候选镜像为 `sha256:82a4d38b7334868da5248fd2fb3f687d29360edc4483937638208107bf7c7abf`。切换前确认没有存活的 OpenCode Worker。仅切换 OpenCode 镜像引用并重启对应 Executor，健康检查确认资源限制仍有效。全能力发布继续以逐项对照及安全验收为门槛。

旧镜像仍保留，回滚使用服务器审核目录中的 `rollout-transcript.py rollback`，恢复原 Executor 配置和受限 Worker 镜像。备份包含受保护引用，存放在服务器私有目录。

## 第二阶段第一批候选

候选以 `16f0c142b` 为基线。Worker 按签名任务选择通用 Coding、授权附件、冻结数据分析或结构化计划的原生 Agent 配置。历史 Session 继续使用自身绑定的 Agent。普通问答仍走直接模型路径。附件标记来自 Java 提交时已经确认的文件引用，标记没有附带新增工具权限。

OC01 和 OC22 增加了基于原生 `session.text.delta` 的限速文本预览。预览按原生 Session、消息及段序号替换，最终以原生 `session.text.ended` 覆盖。候选保留现有事件证据链，预览记录的归档开销尚未量化。OC07 增加了对已由原生事件证明父子关系的后代 Session 的观察，原生独立分支按下方复测结果处理。独立 Session 事件被过滤。子 Session 输出不会作为主回合最终答案。测试通过实际 OpenCode v2.4.5 Server 创建关联子 Session 和独立 Session，确认原生 SSE 识别及过滤；该探针没有调用模型。 [锁定版本 Session 建立和权限继承](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/core/src/plugin/skill/opencode/api/session/index.md) · [锁定版本原生事件 Schema](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/schema/src/session-event.ts)

原生 Shell 和 Subagent 调度权限尚未开放。当前容器的 `network=none` 可隔离外部网络，但原生服务和进程共用 Worker 内部权限域。依赖安装还没有受管的包源路径。开放通用命令前，需要验证子进程的控制面访问、工作区保护、资源回收和构建依赖来源。企业业务 MCP 仍受 Java 授权、参数验证和冻结交付约束。本批候选没有改动这条链路。

在无网络、只读容器中，锁定版 OpenCode 的原生 Shell API 已真实执行 `printf`，输出可从原生 Shell 消息读取。这证明该版本提供可用的 Shell 执行入口。V02 的平台模型调用、实时终端显示和安全专项回归仍未通过。

18100 实际执行用于基线验证。普通问答任务 `2d515277-fb49-47bf-8d36-7fed8f4a2039` 已完成，网关收到 1 次模型请求，供应商回执为 152 Token，首 Token 415 ms，供数文件数为 0。候选需要单独验证 Web 在原生任务结束前显示正文、重连时替换预览，以及会话等待和恢复；当前生产基线的真实模型任务不能作为候选通过证明。

生产 18100 的 OpenCode 项目任务 `native-924d2efd2e990a8004281d030b46d51d70906aae5d4fd0851db16466e1e19f98` 使用原生 Session `ses_67e2829216317e2eee1ed289ac1043f1`。审批范围内使用 `qwen3.8-omni-flash`，供应商回执记录 13 次请求和 107,105 Token。Python 有 3 条成功退出回执。任务在测试等待窗口结束后由本次验收发起取消，Executor 确认已停止。已部分归档，10 份源码、JSON 或 PNG 文件的下载与登记 SHA-256 相符。生成的测试摘要报告 23 项通过，这是模型产物中的记录；本轮未在独立进程重跑测试。V03 尚未以正常完成验收。V19 留有生产取消和部分归档基线。


### 第二阶段独立复核

指定生产任务的 13 次供应商请求均成功，最长两次分别为 69.699 秒和 36.430 秒。两次 Python 工具失败，其中一次发生于验证脚本创建前。写入脚本后重试成功。最后一次 Python 成功退出后，模型继续读取报告、测试摘要和图表。取消前的账本没有原生回合完成或正常交付回执。已记录的读取未出现相同事件重复，供应商回执中的重复源读取字符数为零。现有证据不足以判定语义重复、Shell 对总耗时的影响，或假定平台丢失了已完成回执。

从留存工作区独立取回原始项目及测试源码，在无网络、只读容器中执行 `python3 -B -m unittest discover -v -s tests`，23 项全部通过，耗时 2.903 秒。测试原始输出与源码哈希保存在服务器 `/mnt/disk01/ros-opencode-v245-phase2-audit/replay-924d2efd`。历史任务仍为取消。原归档按 `TEST` 分类排除了测试源码。候选代码在请求 `SOURCE` 时同时交付符合完整性条件的测试源码，保留独立的文件类型和实现源码要求。

当前 Worker 的用户命名空间探针在原有无网络、只读和无特权设置下返回 `Operation not permitted`。宿主机内核 4.18 未提供 Landlock。候选代码已要求 OpenCode 模型回环代理使用每个 Worker 独立的凭证。这一控制仍需与子进程身份、进程可见性、凭证继承隔离和依赖源策略组合，才能启用原生 Shell。原生 Subagent 调度、审批和提问恢复，以及同条件四组对照仍待真模型端到端验收。


### 第二阶段候选浏览器执行

独立候选环境为 `/mnt/disk01/ros5`。服务端构建的 API SHA-256 为 `a1d98c9ad83df9a0b0b80ddc55a41515351e4b84e2c538b22cd72c0960a3ca56`，候选 Worker 镜像为 `sha256:6beb40c285bab7414c41a43c067213469de465435cb7e1bc5988af0a400759cf`，Linux Worker 定向测试 9 项通过。实际分配的容器使用 `network=none`、2 CPU、3 GiB 内存及 256 PID 上限。

首个候选浏览器任务因配置仍指向已停用的旧 Broker 和恢复服务而未分配到 Worker。候选已改用本环境 Broker 和独立恢复服务，并保留候选配置与应用包备份。通过 Chromium 在工作台重新提交后，`native-595d26d2d1ff41830fc4747ff88c96fef75bba5ca356950b469871282794709e` 获得原生 Session `ses_e02a5678dc9bbf33250df96d45ecba95`。候选网关 12 次请求全部返回 HTTP 429，无确认 Token，无 Python 执行回执和归档，任务以 `FAILED` 结束。浏览器截图、工作台记录和相关标识位于 `/mnt/disk01/ros5/opencode-phase2-candidate/browser-20261209132006`。

OC01、OC06、OC22 已取得候选浏览器经 Java、Broker 和 Executor 启动锁定版本 Worker 的回执。真实文本增量、重连回放与最终交付仍待有效模型流。OC04 和 OC07 的通用 Shell 安全执行与原生子任务调度未验收。OC12、OC14、OC15 的运行中断、审批和表单场景仍待验收。同条件四组对照尚未完成。生产阶段未切换。


### 候选复测与 Shell 入口验证

真实浏览器复测任务 `native-bdea6f6fc987bfa99021cca82b4cb5aa12d44e6b98f5c2594db4d35516a9090e` 获得原生 Session `ses_95e245568f547598a9c905b7ca6bb2f7`，供应商账本 12 项均为 HTTP 429。无确认 Token、Python 回执或归档。证据保存在 `/mnt/disk01/ros5/opencode-phase2-candidate/browser-20261209132515`。通用 Coding、附件和业务分析的真模型输出验收仍依赖候选网关恢复。

候选 OpenCode 的归属过滤在 Worker 存活期保留，并在续问或恢复时重建。服务重启后，仅从原生 API 接收父 ID 已核验的后代 Session。锁定版本在无网络、只读容器中通过了同一 Session 重启、已知子 Session 保留和无关 Session 拒绝的协议测试。该证据覆盖 OC07 和 OC12 的归属恢复；真实模型主动调度及运行中恢复仍待验收。候选 Worker 镜像为 `sha256:9cb4d5449f7ef3c37aec7bc4c3bd61d0a9d21b17175dfd90413d9e6ffcccc4dc`，探针记录在候选目录 `scope-regression/protocol-evidence.txt`。

候选 Docker 使用 cgroup v1、默认 seccomp 和 `no-new-privileges`。Worker 根文件系统只读、网络为 none，保留 Worker 控制所需的 SETUID、SETGID、CHOWN、KILL 和 DAC_OVERRIDE，OpenCode 以 UID/GID 10001 启动。工作区位于独立的容量受限 ext4。宿主机为 4.18，LSM 为 capability、yama、SELinux 和 BPF，用户命名空间方案在现行 Worker 策略下实测失败。

在专用只读探针镜像中，锁定版原生 Shell API 确实调用了由 `SHELL` 指定的可执行文件，并把它输出的标记返回原生消息。探针输出位于候选目录 `scope-regression/shell-entry-evidence.txt`。这验证了保留原生 Shell 入口的接入点。独立执行面、凭证分离、取消收敛和依赖安装仍需验收。候选和生产 Agent 的 Shell 权限均未开启。 [锁定版 Shell 选择机制](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/core/src/shell/select.ts)

独立候选工作台提交的普通问答任务 `cf2359aa-ca15-4e63-9ffe-1d6eb20ef587` 在 Java 日志中以 `llm_chat` 启动。浏览器未提交 Coding Worker 任务。该问答在模型阶段以 `FAILED` 结束，未得到有效答案。截图及脱敏任务事件保存在候选目录 `chat-browser-20261209133304`。


### 已发布替代模型复测

候选目录中已启用且配置了候选凭证的三个条目都指向 `qwen3.7-plus`。另一条已配置的候选中继接受单次工具调用探测后也返回 429。两条中继均有自己的请求上限，拒绝发生于中继侧。此问题单独归入候选模型服务。候选 DeepSeek 条目未配置有效模型凭证。未迁移生产模型凭证，未调整中继预算。

按用户确认，在运行中的 18100 版本使用已授权的 `qwen3.8-omni-flash` 进行真实任务验证。浏览器提交任务 `native-1fee06b70a9a1f6c5ebefb703991856f0c0a0788811770af9ba61463d9c1f97e`，原生 Session `ses_ff4470fff83810a65b99af2469732f53`。6 次模型请求全部成功，供应商确认 21,295 Token，一次受控 Python 执行退出码为 0。任务 `COMPLETED/ARCHIVED`。下载的 `compute_sum.py`、`sum.json` 和 `sum_bar.png` 均验证 SHA-256，JSON 总和为 10，PNG 尺寸为 720 × 480。

随后通过正式续问接口提交 `native-31df7849167d72c43afddee7a787f0ac9b8105009e638424273fc2b9d604ef87`，保留同一原生 Session，4 次模型请求和一次受控 Python 成功。已下载并校验 `verification.json`，其记录的原脚本执行前后 SHA-256 与首次下载的脚本一致，复核总和为 10。证据位于本地 `target/opencode-v245-current-model-validation`。此组验证覆盖 18100 当前正式入口的交付与完成态续问。未部署候选代码到 18100。

锁定版本的原生 fork 实测发现，分支来源记录在 `fork.sessionID`，而 `parentID` 只用于受父任务管理的子会话。已修复实时订阅把独立分支误归入原任务的问题。真实 Server 测试确认分支继承既有历史、分支内的追加记录不进入来源会话，并且服务重启后旧子会话仍归入相应父任务，原生独立分支仍被过滤。测试 Worker 镜像 `sha256:2deaf90631481edf00afaa5fe62c08940adfff39aeef9c89c4aeec8afc43ab5b` 已固定到隔离候选 Executor。此项验证覆盖原生分支和会话事件边界。Web 分支与撤销操作仍待接入。 [OpenCode v2.4.5 Session schema](https://github.com/anomalyco/opencode/blob/v2.4.5/packages/schema/src/session.ts)

完成态跨 Worker 接续已独立核对。原 Worker `49aeb816-1c95-43ca-9845-ae2b328b8244` 和续问 Worker `6b014fb9-6d63-4234-9d1e-5f9202b26fcb` 都已停止。两份留存工作区中 `compute_sum.py` 的实际 SHA-256 均为 `8052ea995be00d5c02e1cc3e08eeeeb14f0fcf72792a1c83d14bbb65f83b0320`，与下载档案一致。

18100 浏览器上传并选择合成 JSON 附件后，新任务 `native-4e72501c17d5c95f9187541e3cc1925c046ff915df7be99bf905081015ff0ced` 完成并归档。授权交付副本与个人上传文件 SHA-256 一致。源码、JSON、PNG 下载哈希核对通过，Python 执行一次，8 次模型请求共 40,634 Token。独立确认记录的合计及重算结果均为 10。

18100 普通知识问答任务 `c855b1b1-351a-42a0-916a-08d7207b4f40` 成功。浏览器呈现答案，账本记录 `ANSWER_DELTA`，前端未提交 Coding Worker 任务。该结果覆盖直接模型问答的增量输出。候选 OpenCode 原生文本增量和断线重连仍待候选浏览器验收。

18100 取消场景任务 `native-34df35f44b9fb8fedc816e250a5f29e0a69ec08ef3b5ec51afcac1677612be5a` 未进入预期的受控 Python 等待窗口，浏览器脚本没有发出取消请求。实际终态为 `COMPLETED/ARCHIVED`，该次不计为取消或部分归档通过。

复测任务 `native-9ef0171d1a9519e8b5f44400f1b1f94fcd35862f205214312cd904b9cf6cf9c3` 在 18100 取得原生 Session 后取消，正式终态为 `CANCELLED`。Broker 确认 Worker `0214ed03-7584-42d6-bdc0-1fe55247e0f9` 已停止，停止证明记录 `running=false`、`allocationFenced=true`。取消发生于首个模型请求之前，无业务产物，部分归档仍待带产物的取消场景。
