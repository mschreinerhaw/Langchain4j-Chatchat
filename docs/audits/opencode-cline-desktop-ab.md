# OpenCode 与 Cline Desktop 对照实验准备及兼容性验证

## 当前结论

正式 T10 G1–G6 因独立测试网关不可用而未启动。按用户最新要求排除 HY（G7–G8）。现有证据可以区分原生工具协议与外部网关问题，尚不能据此排序两个 Agent 的真实业务正确率、速度、Token 消耗或迁移价值。

使用用户提供的 Windows x64 OpenCode，命令报告版本 v2.4.5。官方发布 API 将该版标为正式版，查询时为最新稳定版，公开标签解析到 Git Commit `891bb1ba27226896e237752663fa4d9e5067ed1d`。本地可执行文件 SHA-256 为 `860f7170dc786f96d56538b6983da4fd1c5b52bece8e2ecc302a5fd94760d3c6`。对照工具的 VS Code 扩展版本为 Cline Desktop 4.1.28。两款工具均使用独立工作区。OpenCode 使用 `--standalone run --format json` 和原生 OpenAI-compatible Provider，显式选择固定模型。Cline 使用既有 VS Code Webview 及 OpenAI-compatible 配置。独立 Profile 和本地权限配置仅用于试验，没有提供操作系统沙箱。

从官方发布下载的 Windows x64 ZIP 与发布 API 的 SHA-256 一致。解包读取的 `opencode.exe` 哈希与用户提供的二进制完全一致。校验回执在 `binary-verification.safe.json`。

- [OpenCode v2.4.5 官方发布](https://github.com/anomalyco/opencode/releases/tag/v2.4.5)
- [OpenCode 自定义 Provider](https://opencode.ai/docs/providers/#custom)
- [OpenCode 模型适配及上限配置](https://opencode.ai/docs/models/)

## 真实网关探针

| 拟对照组 | 精确模型 ID | 真实探针结果 | T10 |
| --- | --- | --- | --- |
| G1/G2 | qwen3.6-35b-a3b | Cline 和 OpenCode 请求均收到 HTTP 400 `Arrearage`，无数据复核探针重复确认 | 未启动 |
| G3/G4 | qwen3.8-27b | 同上 | 未启动 |
| G5/G6 | deepseek-v4-pro | 同上 | 未启动 |
| G7/G8 | — | 按用户最新要求排除 | 不适用 |

仅使用不含真实业务数据的兼容性任务发起请求。三个模型均在同一个既有独立测试网关中可检索。两款 Agent 合计九个真实请求均被上游拒绝，无可用于业务统计的模型用量。OpenCode 每组实际出站两个请求，其中一个没有工具定义，主请求有九个工具定义。Cline 每组主请求有六个。该次 Cline Webview 的空闲结束判定出现于上游报错后，因此不能用 UI 结束代替真实模型或业务成功。OpenCode 进程退出码为 1。

OpenCode 主请求实际送出 `max_completion_tokens=8192`。Cline 主请求未出站声明同等输出上限。真实对照开始前还需验证同一上游支持的输出限制，并通过正式配置统一两端实际出站设置。不会将当前不同的请求参数用于正式结果比较。

## 确定性工具协议测试

两端使用相同的两行合成数据、同一个故障脚本和独立工作区。可控 SSE 逐步发出读文件、运行错误脚本、修改文件、创建验证脚本及运行验证脚本的工具调用。两个执行引擎均实际执行了工具，并留下正确 JSON。五条回执通过同一 Tool Call ID 进入后续实际请求。首次错误的 KeyError、修复后的成功标识和合成 `reasoning_content` 标记都可复核。Cline 观察到原生结束，OpenCode 的主进程以 0 退出。此处工具决策来自脚本，测试覆盖协议及工具行为，不评价真实模型能否自主修复。该测试没有观察上下文压缩。

## 输入准备及保留证据

G1–G6 的成对工作区已生成。段内逐文件比较公共项目、冻结输入、Catalog 和分析指导的内容哈希一致。未复制前序业务代码或结果。预算参数为每轮 1,500 秒，采样点为 60、180、300、540、900、1,200、1,500 秒。未开跑的业务指标、模型成本、PNG 和趋势为空。未以模拟 Token 填补，也未代跑原 T10 判分。

审计根目录为 `.codex-tmp/opencode-ab/`，其中 `live-smoke-wire.safe.json`、`provider-recheck.safe.json`、`mock-results.safe.json`、`mock-audit/` 和 `formal-state.safe.json` 对应实发协议、上游错误、合成执行和正式矩阵状态。原始真实探针保存在服务器受控测试目录 `/mnt/disk01/opencode-ab.zx1e9f72`，保存请求体与响应，省略 Authorization 请求头。18100 和 Java 授权取数链路没有发生变更。

## 后续 OpenCode 单独运行

用户随后要求只执行 OpenCode，沿用既往 Cline 实测作为历史参照。本轮没有新增 Cline 任务。OpenCode 使用相同 4.1.28 对照试验所准备的 T10 业务输入、九份冻结快照、公开结果契约、Python 公共工程及 1,500 秒单轮预算，保持 V2.4.5 原生单 Session。Qwen3.6 与 Qwen3.8 通过新的无业务数据预检后启动。DeepSeek 初次预检收到 `Arrearage`，单次重试通过后启动。

首个完成终态的 G2（Qwen3.6）在 206.875 秒因上游 HTTP 429 `insufficient_quota` 退出，不能归为任务自然结束。保存一份 JSON 和三张可解码 PNG，四个图表点与结构化结果一致。原 T10 判分器记录版本、当前事务可用状态、死锁值及缺失状态和任务终态错误。实际捕获 49 个出站请求，其中 48 个确认用量，共 2,477,980 Token。九份数据和上下文文件哈希复核一致。

G6（`deepseek-v4-pro`）在 542.993 秒自然结束，原判分器确认执行了 `main.py`。保存了九份成功状态的模块检查点、一份正式 JSON 和九张可解码 PNG，独立图表检查核对了 17 个绘图数据点。五项核心指标都未通过原判分器的证据引用要求，另有实例版本、当前事务数量及死锁值与缺失状态错误。31 次实际请求中 30 次有用量，合计 1,351,890 Token。输入文件哈希与原冻结记录一致。模块成功状态、程序执行、图表数据一致性与业务通过分别登记。

G4（Qwen3.8）在 1,452.279 秒自然结束。原判分器确认执行了 `main.py` 与 `supplementary_charts.py`，五项核心指标中四项通过，剩余失败是死锁指标来源不匹配。实例版本检查也单独失败。保存九份成功状态的模块检查点、一份 JSON 和八张可解码 PNG。标准图表清单覆盖的四个数据点与 JSON 一致，附加图表没有逐点独立核对记录。69 次实际请求中 68 次有用量，确认合计 4,315,863 Token。最大单轮确认输入为 108,195 Token，冻结输入哈希匹配。

三轮均未通过原 T10 全项判分，其中两轮自然结束，Qwen3.6 因真实额度限制提前退出。历史 Cline Qwen3.8 运行五项核心指标均通过且版本正确，最终超时；本次 OpenCode Qwen3.8 正常结束，业务判分仍有两类失败。两次分属不同批次和工具配置，不能用作严格同条件因果比较。当前证据支持 OpenCode 可完成代码执行及产物交付，尚不足以证明真实业务验收优势。

本轮证据在 `.codex-tmp/opencode-only/`，包括 `experiment-results.safe.json`、`progress.png`、原判分回执、原生事件、正式产物及各检查点。原 T10 判分器保持相同 SHA-256。未修改 18100、Java 授权取数或任一 Agent 核心源码。
