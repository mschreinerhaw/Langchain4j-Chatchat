# OpenCode 2.7.0 源码与平台边界

基于 Runtime OS dev 229ca7a78。获取[官方标签](https://github.com/anomalyco/opencode/compare/v2.6.7...v2.7.0)后直接比较两棵 Git 树。旧树提交 e78283a2217c8c7501c5b45a4687ab1781f8e8c2，新树提交 0bca64a044e2313bc4120aabb9b7eef995dcee1c。全量差异涉及 2,479 文件，新增 111,450 行、删除 47,019 行。其中 core、ai、server、protocol 四个包的 src 目录合计 427 文件。下表按集成路径审查，未对桌面等非运行路径逐行评审。

```sh
git diff --binary v2.6.7 v2.7.0 > opencode-267-270.diff
git diff --numstat v2.6.7 v2.7.0 > opencode-267-270.tsv
git diff --stat v2.6.7 v2.7.0 -- packages/core/src packages/ai/src packages/server/src packages/protocol/src
```

下表上游路径相对于 packages。平台未引入第二个调度器，保留任务内原生进程、Java 签名能力、预算与资产授权。

|范围|源码变化及影响|平台决策和验证边界|
|---|---|---|
|OC01 API / SDK|protocol/src/groups/session.ts 增加实验性 side 创建、列表等路由。client/src/promise/generated/client.ts 随协议生成。|coding-agent-node/src/opencode-session-api.js 使用 HTTP，保留创建、prompt、wait、分页与事件绑定。验证原生 Session、SSE 与重启。未开放任意 side 路由。|
|OC02 Symphony|ai/src/protocols/shared.ts 的 canFinalizeTools 只接受 stop 与 tool-calls。openai-chat.ts 完成流时检查，ai/src/loop.ts 派发前再检查。|保留网关语义解析和原始终态。probe-opencode-length.mjs 的 --complete-length 以完整 JSON 和 length 尝试写独立文件，断言文件不存在，再检查正常写入与重复读取。--parallel 核对复用 index 的两个 ID。|
|OC03 Code Mode|core/src/codemode/api.ts 定义原生路径集合。fetch.ts 清除敏感转发头、检查目录与方法加路径，不允许通过 Session 写入设置权限。|仅在已有 Code Mode 和 Java skills 授权交集内允许 GET /api/skill。此路由会返回 Skill 内容，依赖任务内隔离的 Skill 暂存。未授权创建、变更 Session 或访问其他任务。|
|OC04 权限|core/src/codemode/tool.ts 在普通模式也注入 FileAccess。fetch.ts 识别 location[directory]、目录头和 body。|opencode-worker.mjs 保留默认拒绝，明确外部目录限制。子角色单独构造权限。probe-opencode-api.mjs 实测目录、网络、Session 列表拒绝与技能目录成功。未据此推论多租户全覆盖。|
|OC05 子任务|core/src/tool/plugin/subagent.ts 返回后台 Session ID，子任务 idle 后回传。session/subagent-job.ts 关联取消，关闭的 Code Mode 子任务不能续写。|保留 runOpenCodeTurn 与 waitForCollaboration 的原生子树等待、生命周期信号和任务内 Shell。CLI 子任务回执与 Runtime 协作授权分别验证。|
|OC06 压缩|core/src/session/compaction.ts 收集子任务、后台作业，按预算保留用户输入并约束摘要输出。检查点不应代替最新 AGENTS.md。|保留 opencode-compaction 插件和原生压缩。外部 Python 作业仍以 Sandbox 回执与 Java 账本为准，原生摘要不能证明外部作业完成。|
|OC07 网络|删除 core/src/tool/plugin/webfetch.ts，codemode/fetch.ts 仍检查 webfetch。tool/plugin/websearch.ts 的搜索服务选择另走 forms.ask。|不删除 webfetch 权限规则。联网通过已有 Java web_fetch、web_search 和行情能力。非交互 CLI 缺搜索服务会取消表单，见 cli/src/run/noninteractive.ts。|
|OC08 历史|core/src/session/history.ts 增加 recent text 缓存复用。core/src/project.ts 涉及旧目录 ID、Session、权限与快照迁移。|仍按 Session 和游标读历史，验证三轮、两次重启及分页。新建会话重启无法证明跨版本旧项目迁移安全，回退保留旧状态副本。|
|OC09 Skills|core/src/session/instructions.ts 按词法路径和规范化锚点约束向上查找。config/plugin/instruction.ts 调整家目录展开。|沿用 workspace-guide、analysis-command、analysis-core 与原生发现机制，保留 /analyze 参数校验。Skill 激活测试不能代替运行中改写 AGENTS.md 的全部场景。|
|OC10 配置|schema/src/config/flag.ts 移除 opencode_api、compaction_jobs、subagent_join、codemode_shell_timeout 等开关。core/src/tool/plugin/shell.ts 的 Code Mode 超时默认 600000 ms，0 表示无该工具超时。|不透传废弃开关。保留显式 Todo、Java 截止时间及 OCI Shell。更新 Java 任务标识、Node 严格版本检查、Worker、离线清单和 smoke。许可证与上游 Git blob 一致，强制 LF。|

## 复验入口

使用 [Linux x64 官方包](https://github.com/anomalyco/opencode/releases/tag/v2.7.0)，SHA-256 为 `da3079ad0a80fa2c4c751ac5a14e1d6f7877f2529cbc417a039fe563e7171c60`。构建脚本可通过 OPENCODE_RELEASE_PROXY 下载，或用 OPENCODE_RELEASE_ARCHIVE 提供预先下载的本地归档。两条路径都要通过脚本与 Dockerfile 校验。

在隔离 Linux Worker 中保留仓库两个同级模块路径，挂载测试目录，在 cline-agent-server 下执行以下命令。这里的环回模型只用于协议断言。

```sh
node test/probe-opencode-api.mjs /opt/runtime-os/opencode/opencode
node test/probe-opencode-length.mjs
node test/probe-opencode-length.mjs --complete-length
node test/probe-opencode-length.mjs --parallel
```

迁移复验使用 `sh scripts/verify-opencode-migration.sh <旧镜像> <新镜像>`。两个镜像分别加载自身的版本检查代码。临时卷中的目录先无 Git 标记，然后新增 Git 仓库与离线 remote。旧会话按 ID 读取时可暂时返回旧项目 ID，新位置解析后重新读取，旧会话已绑定到新项目，重启后原 Shell 记录仍只有一条。禁止缓存首次读到的项目 ID 作为跨任务授权依据。

真实中断复验使用 coding-agent-node/scripts/verify-opencode-resume.mjs。仅限临时工作区，在 Worker 内提供已授权的 /io/model Unix 转发和 /io/provider.json 配置。上游响应后调用 interrupt，核实 interrupted，再重启、恢复原会话并核对消息唯一性。旧指引仍在 system 历史中，新修订随本轮 user 内容传递，模型应返回新修订。脚本会写入临时工作区 AGENTS.md。
