# OpenCode 第五阶段候选验收

生产 18100 继续使用镜像 `sha256:ce44228cfc5da5add0a3057aa54e37aa869e56a63fcfa5f1e8e12756dcaa4bc7`，生产通用 Shell 保持现有策略。验收目录为 `/mnt/disk01/opencode-p0-candidate.SmolVNRR`。

## 代码和构建

- 本地候选引用 `candidate/opencode-phase5` 指向 `ebde7d893edc4e22da64794f8978b5a46c1e725f`。源码包 SHA-256 为 `1f68e116d0856e4f63abc34722556a159daa22647b8dc18b2f9300cf6a2fb6a2`。原工作树的分支和索引保持原状。
- 资产检索在模型提供了能与原问题唯一对应的实例名前缀时，保留完整的带数字后缀名称。权限、模板资格和参数校验沿用原流程。测试覆盖 `LiveData`、`LiveData测试库_223`、孤立账号数字和虚构关键词。
- 普通流式对话在原生任务已持久化提交后，将 SSE 断开作为展示连接结束处理，任务继续等待原生回执并走会话持久化。提交前的同步任务保留原有断线取消行为。显式任务取消沿用现有授权接口。
- 资产检索定向单元测试 2 项通过。SSE 断开和 OpenCode 对话定向单元测试 4 项通过。
- OpenCode Worker 镜像为 `sha256:42689a8b29aa65cca041fbcd5d50e8128b733cbc13eb981aff1cb9186be20526`，控制面镜像为 `sha256:fcbdeeb8a36170bbc8678e91a4ad34ef80f0775cdeb8b8679e531f0318cb7d91`。两者均关联固定候选提交与源码包。OpenCode Binary 为 2.5.1。
- 固定提交的 API 镜像为 `sha256:4e033c8039412a68ef3ea4386c9f984d42e416427c563ed4bf24454a9464487d`，JAR SHA-256 为 `d207659693226a7268e12546f3f459aca26e169c46a2bc5999e8ea697e97b285`。独立 Web 构建的逐文件清单 SHA-256 为 `857268eb67b72b5bc0e25509f7d66c209786172a88b4382a2483b6b5519e15f1`。候选 API、Broker、Executor 和 Worker 均从该版本部署。

## PostgreSQL 持久化

在独立候选 PostgreSQL 18.6 使用实际迁移 DDL、独立测试数据库和每测试一个 schema，四项定向集成测试全部通过。证据包含 66 个历史对话任务、顺序读回 8,202 个事件、67,500,000 字节累计回执、重复回执幂等、同一账本并发、分片写入中断后原子回滚、新服务实例分页读取，以及跨用户和跨租户拒绝。日志 `phase5-postgres-tests.log` 的 SHA-256 为 `34ccd5e9cb45b19152de33dc55748e4259758bdde7916dcbd788982edb7bc4fa`。完成后由测试回收其独立 schema。

固定提交解包后，在同一个 PostgreSQL 18.6 测试路径重跑这四项，耗时 1,105 秒，四项通过。正式日志 `phase5-fixed-postgres-tests.log` 的 SHA-256 为 `98fc37ab078ff5547671f7ac02f611ca5c9e8bb165688ab8aac33ec0f2bb70e3`。

## 候选基线真实模型

从生产只读模型发布中复用 `qwen3.8-27b` 的连接配置，将该模型的凭据重新加密到候选密钥域。候选可信 Broker 通过固定目标 TLS 转发连接模型，OpenCode Worker 保持无网络。此前候选记录的 DeepSeek 缺凭据、Qwen 3.7 限流，以及候选首次请求的上游 DNS 失败均保留。

同一会话的两个 Java 任务 `native-c1e01147e64c519a6a5bc3f145d3a9f76a9e689601c59e05671676ad9e686041` 和 `native-dc8bc31fb22cda3ca4c612a7647f58293e670ee7a927fa925a4a521d451f6d89` 续接原生 Session `ses_17dd8401c4e1ae144306fa613095d057`。两轮分别发出 1 次真实模型请求，收到 HTTP 200，提供方回执分别记录 1,153 和 1,743 Token。原生 SQLite 中第一轮用户消息 ID 和内容 SHA-256 相同，第二轮只新增一条用户消息，新消息没有重复第一轮测试校验码。SSE 两轮均正常完成。受控汇总 `phase5-native-turns.json` SHA-256 为 `8e1d813b2459644fd33199265fd91d1ee788b05b4121358b768d133607064e98`。本节为固定提交部署前的候选基线记录。

## 发布状态

固定提交的真实 Chromium 验收通过普通问答、同一 Web 会话两轮和刷新后通过历史列表重新打开。Web 任务为 `ca24c9b4-3ff2-4762-872f-1289487cf6c4` 与 `7a995d14-5263-4837-b0cf-f8699490a7ff`，耗时 14.02 秒与 11.77 秒，前端脚本未报错。受控文件 `phase5-browser-fixed-commit.json` 的 SHA-256 为 `8b9ceed697ea7fd5c6e6b0b26f0462a8950f067eeac5bd978f1bf285fe610dc2`。前一次浏览器探针因本机终端对中文测试脚本的编码损坏而产生问号，已用无歧义的测试输入复跑。

这两轮的 Worker SQLite 均保存原生 Session `ses_faa85425dab2200bdfdbaa96681d8219`。原始用户消息的 SHA-256 保持一致，第二轮仅追加一条用户消息。两轮分别完成一次 HTTP 200 模型请求，提供方计量为 737 与 938 Token。Worker 均有停止证明。正式回执 `phase5-browser-native-receipts.json` 的 SHA-256 为 `32e01164e01e69b0852ed8aea21ed4a592bbd70b1381814e674a19d68d991ebb`。

固定提交的真实 SSE 断流探针 `phase5-detach-73bfd8869bac4db1` 在模型请求已经开始后，于 6.04 秒主动关闭客户端连接。21.56 秒后通过会话读取接口查到唯一一份助手正文，正文 SHA-256 为 `c7069af117ce90a9ff614811c8bc3a39662eb73d8866126bc9f04e238415b000`。受控回执 `phase5-sse-detach.json` SHA-256 为 `aa8b92342f5181ed0db6b6af8797bacf9e76cf13561352704d1e24d881844fcb`。

固定提交的显式取消探针 `native-6bc63f0e379bbb9fbcf560097c3484dc2e07cb6df89c7f4ba07c1f7c57f16f59` 在真实模型请求开始后于 6.122 秒调用取消接口。Java 记录 `CANCELLED`，Broker 确认原生停止，容器状态为 `exited` 且 PID 为 0，停止后的模型请求数为 0。该探针覆盖普通 Worker。受控回执 `phase5-explicit-cancel.json` 的 SHA-256 为 `43a4293bb8c2961cc56bac4ed0d6e8709f1f8e553afe82f51faa8ff3964d147d`。

固定提交的附件归档探针通过真实模型生成 Markdown 和 JSON，两个 Silo 文件均可经原任务的授权接口下载并通过 SHA-256 核验。退出原生 Worker 后仍可下载。候选 API 回滚到上一候选镜像时沿用同一 PostgreSQL 和同一 Silo，成功读回两条新增助手消息、执行事件游标 118、两个原始产物，下载字节哈希一致。回滚后已恢复固定提交的 API。回执 `phase5-rollback-without-database-restore.json` SHA-256 为 `6ef21324ee91819ba4da1bd74de5154bceb04cad41544ef6256b6efcbdba1a27`。上一候选镜像已具备分片账本读取能力。生产更旧镜像的发布回滚仍需验证保留新版授权历史读取能力的方案，读取组件不得调度模型、Worker 或 MCP。

候选环境缺少数据库运维 Agent 发布、授权 MCP 工具目录及模板绑定。生产只读对照查到数据库运维 Agent 第 10 版已声明资产查询、MySQL 监控模板查询和 SQL 查询执行三个工具。生成计划也包含三步依赖，实际只执行第一步。资产发现之后的确认回执为 `CLINE_CONFIRMATION_FAILED`，执行计划转入 `DAG_REWRITE_REQUESTED`，随后记录 `NO_EVIDENCE`。因此无模板查询和实际 SQL 回执，也无交付给 OpenCode 的指标快照。生产目标数据源配置为 `confirm_required`，候选验证需要保留审批语义并使用适用的目标账号和授权。

### InnoDB 资产确认复盘

生产任务 `77ba0358-dd89-4685-88ac-06dfe95aad52` 的 MCP 回执确认目录完整，返回 9 个授权资产，包含启用的 `LiveData测试库_223`。原生资产确认子任务 `temporal-native-c2e2e58cd92f81c2949264f7fbe94a89b79fa489b54e2f5ab1459b19ee8b7740` 的 Worker 校验事件 `10809` 于北京时间 10:53:08.432 记录 `INVALID_SELECTION`，取消事件紧随其后。原始提案内容未取得，无法进一步区分字段超出契约和 ID 列表结构错误。

完整修复候选 `candidate/opencode-mcp-closure` 指向 `60607685dbaca5388d5dc98dd65bb549a5d5a49a`。该提交由冻结的第五阶段提交派生，包含资产提案实际文件路径、精确输出结构示例和协议信封测试。Java 定向测试共 20 项，失败、错误和跳过均为 0。与第五阶段相比，Web 和 Worker 源码树无差异。完整 Git 源码包 SHA-256 为 `fca4b25968336f092fbff1fe9ed44772048d3f2f4dc706bd83c80b978beedc80`。

独立候选 API 从该源码包构建部署，镜像摘要为 `sha256:c97daf8cb0c8e2978e24947a6ac65da4619b06b5803b12d287098a0de3f8fb98`，候选首页返回 HTTP 200。复用的 Web 构建产物共 109 个，通过冻结哈希清单核验。部署回执 `mcp-closure-deployment.json` 的 SHA-256 为 `34e9a4fb366c8c7a66fa55828b678cdc58b2175ad09796c48ceef0a92e25a4b8`。前一候选容器保留用于 API 回滚，沿用候选 PostgreSQL 和 Silo。

再次对候选 MCP 库执行只读计数，发现 90 个 SQL 模板、0 个 SQL 数据源及 0 个模板查询绑定。真实 InnoDB 查询验收需要为候选环境配置目标的授权数据源、只读模板及绑定，再核对实际 SQL 回执、非空快照和分析成果。

### 修复候选的真实文件分析

在候选 PostgreSQL 执行只读 SQL 生成三行合成数据，通过认证文件接口上传并交付 OpenCode。源 CSV 与原生工作区 CSV 的 SHA-256 均为 `0b2d1103ffa3d5a06a936af90df069dad13b30194274a86dfcc779b43b57ad0c`。

- 文本任务 `native-91c6c6e9ec076e2ab080ef7bcfd69cb9be453d05464af54654bca8a82aef66fc` 使用 OpenCode 2.5.1、原生 Session `ses_048e2adb9aacc48dd782a0d484ca09f4` 和 `qwen3.8-27b`，18.92 秒终态 `COMPLETED`。5 次模型请求共 10,097 Token，16 条 Worker 事件，无成功退出的 Python 命令回执。授权交付接口返回唯一正文，正确报告 3 行、合计 549。
- 图文任务 `native-b1ce5c29200c8f78936698cc0037a9438814b085f5d13fc5b65925a64f51c03a` 在原生 Session `ses_dd05dce6e7e21e8949b9353dea9ac98f` 成功执行 6 次 Python，生成 Markdown、PNG 和 JSON。180 秒预算到期，任务记录 `BUDGET_EXCEEDED / DEADLINE_EXCEEDED`，原生停止已确认。正式交付和实时成果接口均未返回工作区产物。已独立留存合成文件并核对原始和副本的 SHA-256。正式产物交付门禁仍未通过。

文件回执 `mcp-closure-fixture-file-analysis.json` 的 SHA-256 为 `d3ddee7b06ec4d0542cd157c6ec7b7b54fc78000e39095d7dacb9fb2e4ffb4f9`。授权接口与原生回执对照文件 `mcp-closure-delivery-receipts.json` 的 SHA-256 为 `8434f0a8469e0f3c2221270460cdfbe7b152677fb4d1b1733ac4c1cdbdad6627`。合成数据经文件接口交付，真实 MCP 取数至 Silo 的路径仍待授权验证。

### 待通过的发布门禁

独立 OCI Shell 的正式生命周期与真实模型组合测试、完整 Silo 检查点与跨物理主机恢复、旧版本无损回滚、真实 60 分钟预算任务及 T01–T25 仍未通过。此前的同主机跨容器恢复、人为短预算验证、合成模型与定向回归单独留证。

固定提交的门禁核验退出码为 1，具体缺失项为 T01–T25 逐项通过证据及真实 60 分钟任务回执。核验文件 `phase5-release-gate.json` 的 SHA-256 为 `e8216443fa56ecea9e8127af2a91dfe6e5a74f77430bc16c84ade0748bd22d48`。
