# 221 OpenCode 原生能力与集成等价性审计

2026-12-27，源码参照 dev 7255f9b92，运行对象为 221 Linux OpenCode v2.6.7。审计期间没有切换 18100、改写产品配置或更新产品代码。上轮试验遗留的执行器仍是 reuseB，健康检查 HTTP 200。未将工作区上一阶段尚未发布的进度投影用于对照。

## 核心判断

**不完全等价。** 官方引擎仍在执行，平台改变了模型入口、权限、系统上下文、工具面、后台摘要及交付生命周期。原生直连已经反复发出相同搜索请求。独立 SDK 加载业务资料后已经出现重复 SQL。不能把所有循环都归因于网关或 Java，也不能据此确认 Qwen 本身存在缺陷。

**没有获得五组严格等价的因果对照。** 独立进程没有 Java 运行任务签发的同范围在线业务 MCP 凭证。独立组仅能访问真实授权快照，不能等价访问行情与搜索。E 使用本轮切换前基线样本，模型发布配置走直连。各组一次，任务完整率按本样本实际结果列示，不外推稳定成功率。

## 运行方式和非等价项

- 以原始 91 字问题独立发起。三份输入通过 Java 监控归档下载并核对 SHA-256。文件前缀按原顺序为 75a8a15a02、51e1e940a0、5daee834c3，分别 2、37、20 行。隔离组按实际文件重建 inventory，未修改 JSONL。未复刻平台预处理、所有业务注释和用户会话。
- 官方 [v2.6.7](https://github.com/anomalyco/opencode/releases/tag/v2.6.7) 二进制 SHA-256 为 e92f7128630d206bd32ae5a8e9adfed106b1c97082ffdc591e742ae6a396d34f。隔离组复用基线 Worker 镜像 30d59d075df9，分别使用全新工作区、HOME、Session。原生命令为 opencode run --standalone --format json --auto。模型 Qwen3.8-27B，实际目标是同一 MaaS qwen3.8-27b，非本地部署。配置窗口 1,000,000，普通输出 4096，关闭思考，3600 秒，沿用原生自动压缩。平台预算包含编排，独立 CLI 无独立 Java 任务预算计费，不能称为逐项相同。未设置人为请求上限。
- A 的本机转发进程只做凭据绑定、模型名称映射、同一思考和输出配置及计量，直送已配置的上游，未经过兼容网关的协议映射。B/C/D 通过 8443 兼容网关，未用 LiteLLM Framework 代替该别名。各组均用 SSE，独立容器无业务网络出口，模型走专用本机转发。webfetch 的传输失败受该网络条件影响。websearch 则在选择服务的表单阶段取消。
- C 在 B 上启用真实 runtime_python MCP，确认 15 个 SDK 工具连接。D 另从 Java 授权资料目录按助手绑定读取四份已发布技能，四个 ID 摘要与基线发现记录一致。按基线清单装载 22 个镜像技能和助手说明，原生按需加载，实调 data-acquisition 与一项业务技能。D 用 AGENTS.md 和技能目录，平台按实时授权通过 skillRpc 读取，注入位置与重验方式有差异。
- NativeRuntimeMcpController.java:59–84 检查活动任务、身份、绑定和授权有效期。普通授权工具目录未提供同一 market_get_history。没有借用其他任务 capability 或伪造业务服务。因此 C、D 仅为部分对照。若要严密比较，需同一 Java 任务签发机制支持独立客户端、同一行情访问和模型路由。
- E 为同一任务在本阶段前段刚完成的 natReuseA，非审计开始后重发。平台内保留真实行情、授权搜索、模板、Skills、SDK、Java 和 Node，发布模型直接访问 MaaS。正在运行的上轮 reuseB 不混入 E。保持 18100 在审计开始时的状态。

## 五组实测

|样本|请求 / 有计量|工具调用|重复|输入 / 输出|缓存读|合计|峰值输入|秒|结果|
|---|---:|---:|---|---:|---:|---:|---:|---:|---|
|A 原生直连|71/71|70|搜索 44|2,097,312 / 14,559|1,861,760|2,111,871|44,283|278.3|Markdown 与答复，CLI 1|
|B 兼容网关|59/59|57|搜索 38、抓取 1|1,254,221 / 10,606|1,113,216|1,264,827|37,538|155.4|Markdown 与答复，CLI 1|
|C SDK 部分对照|180/179|178|抓取 158|7,977,148 / 10,547|7,771,648|7,987,695|56,832|259.3|人工止损，退出 143|
|D Skills 部分对照|51/51|50|SQL 10|2,671,676 / 11,993|2,523,008|2,683,669|83,084|184.3|两个 HTML 与答复，CLI 1|
|E 平台基线|113/113|102|SQL 文本 59|16,711,637 / 29,319|15,704,064|16,740,956|318,008|819|人工止损，未交付|

- 独立组按工具名与规范化输入全等统计，含原生辅助模型请求。E 的工具为主分析 Session，模型计入整个运行。E 的 69 次 SQL 完整参数重复为 0，SQL 文本重复为 59，67 次计算、2 次报错。末段观察到多次只换目标路径。文本相同不能证明所有业务条件相同。
- 首次参数重复出现在 A 第 16 个工具、B 第 11 个、C 第 21 个、D 第 35 个。A/B 分别 49/41 次 websearch 被取消，另各有 5 次 webfetch 失败。C 有 165 次 webfetch 失败，最后连续 50 次都是失败抓取，人工停止，已计用量为下限。D 的 20 次 SQL 中 9 次计算、10 次复用、1 次失败，复用中 9 次已标明 UNCHANGED_RESULT。报告生成 3 次，1 次失败后 2 次成功。复用确实阻止部分重复计算，但模型仍在生成重复请求。
- A/B/D 最后有正文，流式模型返回 stop，CLI 最终都记录无法回答 Web Search 输入请求并退出 1。三者不是没有生成答复。C/E 未自然结束。五组均未达到完整业务验收，原生 CLI 正常退出为 0/4，不能把人工停止等同于引擎故障。
- 原始委托仅覆盖一个交易日，37 条中 27 条成交量为正、10 条撤单量为正。持仓为 20 条记录、三类代码，不能全部认定为普通股票。A 将部分清仓信息当作推断；B 正确呈现持仓总市值，但用 20 条作为选股胜率分母缺乏依据。D 已明确同期基准缺失，仍作结构性判断。没有任何一组拿到足以完成同期个股、市场、行业对照的可核验证据。无法给出业务准确率百分比，完整交付为 0/5。
- D 的 HTML 摘要前缀 15eb3a4955、931f85151c。隔离 Chromium 在 1600×1000 下各有 3 张表、25 个控件、抽测 7 个控件可观察到文本变化，无 pageerror。未检测到宽度大于 100 的 SVG 或 canvas。该检查不证明图表、数据或业务结论正确。

### 失败及额外样本

初次 A/B 在隔离 Docker 内挂载路径不对应，两个进程均零请求退出。初次 C/D 沿用旧脚本，使用 mcp.runtime_python 而非 mcp.servers.runtime_python。原生日志报告 skipped malformed recognized value，均仅 12 个工具，D 的技能父目录另有不可读问题。两组人工终止后重开，原 C 22 请求、21 有计量、329,359 Token、51.4 秒，原 D 22 请求、21 有计量、310,835 Token、51.9 秒。不得把它们算作 SDK 已启用。上轮在途 reuseB 收到取消，97 请求、96 有计量、8,505,791 Token、1053 秒，未交付。未在本轮触发下一版本切换。

## 上轮 D 的 1,492 万 Token

历史 natParamD 与本次 D 是不同实验。131 次供应商派发中 130 次有用量。4 次规划 13,095 Token，9 次无阶段标签 57,137，118 次主分析 14,849,799。总计 14,920,031，其中输入 14,897,596、输出 22,435。缓存读 12,293,888 是输入子集，剩余输入 2,603,708，不可再次相加或直接折算费用。

|按日志顺序编号|输入 Token|该次工具历史字符|
|---:|---:|---:|
|14|21,216|0|
|33|74,879|155,009|
|65|124,463|324,936|
|96|162,006|443,821|
|130|227,438|562,208|

主分析只有一次 Session 创建、一个 turnMessageId、118 个不同请求摘要，117 个结束标记为 tool_calls，末次缺失。120 个工具启动 ID 均有终态。33 条 RECOVERY_RECONCILED 是恢复对账记录，未发现它们触发 33 次额外用户续问。主分析的 userChars 固定为 5,443，工具声明每次 58,595 字符，系统提示 14,821–15,268 字符。消息数从 2 增到 240。累计工具结果 38,307,765 字符、工具声明 7,015,200 字符。能按调用 ID 归到行情历史的累计至少 12,992,932 字符，按同一 ID 仅取首次为 413,167；SQL 对应 919,660 和 99,533。观测窗口有限，字符不折算成 Token，调用 ID 去重也不等于内容去重。

**证据支持的主要原因是多轮工具探索反复携带增长的旧上下文。** 97 次历史行情工具调用，对应 56 次 Java 派发、40 次复用事件、1 次失败。还记录 41 次进度事件、12 次实际 SQL 计算及 10 个无新增证据标记。未见重复注入整条用户问题、请求原样重发或高额模型正文输出。缓存命中减少了未缓存输入，但没有消除总上下文。历史 D 有 HTML 文件，任务仍被取消，不能按完整交付统计。

## 能力差异与源码依据

|环节|核查结果|
|---|---|
|原生引擎与权限|保留官方程序、Session 和工具选择。平台通过 coding-agent-node/src/opencode-native-process.js:71–77 校验版本并启动 serve --hostname 127.0.0.1 --port 0，使用 Session API。独立组用 CLI。cline-agent-server/src/opencode-worker.mjs:273–327 先默认拒绝，再按授权开放原生工具、代理和 MCP，按条件禁止原生 webfetch。Editor 对输入、配置有保护。原生 write 另有条件策略，不能推断每个任务都禁用。|
|原生循环与错误|[官方旧配置兼容层](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/v1/config/permission.ts#L27)识别 doom_loop。检查该版本 core/cli/schema 源码，仅查到旧配置处理，未找到可保证同参工具自动终止的运行分支。[执行步骤](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/session/runner/step.ts#L307)中的重复工具 ID 异常与新 ID 同参数是两件事。A 的行为已反证本环境会自动阻断所有重复调用的假设。|
|表单与退出|[Web Search 服务选择](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/tool/plugin/websearch.ts#L77)需要表单。[非交互入口](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/cli/src/run/noninteractive.ts#L103-L146)的 auto 处理权限，非 question 表单取消会记录运行失败。与 A/B/D 的事件顺序一致。不能把该 CLI 退出码直接套到平台 serve。|
|模型与网关|llm-compatibility-gateway/server/proxy.ts:26–54、111–116 处理能力检查、模型名、规则及流式归一化。该别名自定义规则列表为空。runtime-model.mjs:124–159 按阶段处理输出预算与思考开关。B 的 59 次响应均为 HTTP 200，57 次 tool_calls、2 次 stop，A 对应 69 和 2。官方 [step 重试分支](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/session/runner/step.ts#L327-L405)与成功结束后模型再次选择工具不同。没有取得网关两侧逐字节配对流，不能排除参数分片、内部重试或推理字段差异。|
|系统提示与 Skills|[官方 model-request](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/session/model-request.ts#L141-L154)优先取 agent.system，否则按工具生成原生提示。opencode-worker.mjs:302、373–389 未见对主分析角色配置完整 system 覆盖。opencode-discovery.mjs:117–150 按摘要映射授权技能。governance-server.mjs:648–660 和 analysis-diagnosis.mjs:55–67 能在单次请求加入额外 system 建议，parameter-gateway.mjs 会修改工具描述。存在增量提示，不足以证明出现冲突。独立主请求系统字符 A/B/C 为 11,823，D 为 20,001。|
|上下文管理|[官方 compaction](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/session/compaction.ts#L1239-L1263)及同文件第 126、132、275、477 行默认自动与后台摘要开启，未配置 buffer 时预留 15% 与最低值中的较大者。按本次 100 万窗口且无更小 input 限额估算为 85 万。opencode-compaction/index.mjs 对分析及附件关闭后台摘要，保留自动压缩并标注摘要请求。独立组未见压缩事件，E 与历史 D 无 COMPACTION 请求，最高实测输入远低于估算阈值。压缩效果不可评估。|
|工具、SDK 与回执|[原生 MCP schema](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/schema/src/config/mcp.ts#L19-L22)与平台 opencode-worker.mjs:389 一致。第 236–240 行可对同一资源提供 Code Mode 与直调别名。A/B 主请求可见 12 工具，C/D 为 27。E 发现 26 份技能，未留完整工具清单，不能以已调用数量充当可见数量。analysis-diagnosis.mjs:10–53 的短窗匹配要求单工具、相邻调用和参数签名，变化的路径或并行结构可能导致不命中。E 未见 progress，不能只凭这一点判定原因。|
|Node、Java 和收尾|opencode-worker.mjs:106–206、481–536 负责绑定用户消息、订阅事件、等待空闲并读取终态；NativeS3CodingAdapter.java:193–208、989 有恢复与续轮路径。E 只有一次 Session 创建、一个主回合、100 个请求摘要、102 个启动和终态调用 ID，22 条恢复对账。无证据表明重新注入用户问题。ID 完整不证明每个字节或并行事件顺序都正确。|

### 镜像一致性

以 Git 对象读取基线，去除 CR 后比较 SHA-256。实际 Broker 的 governance-server.mjs、analysis-diagnosis.mjs、runtime-model.mjs 与 Git 一致。Worker 的 opencode-worker、runtime-model、opencode-discovery、parameter-gateway、opencode-compaction、opencode-analysis、isolated-worker 一致。**Worker 的 analysis-progress.mjs 为 522dd242d4，Git 为 da522f7f98；opencode-python.mjs 为 49e9775363，Git 为 1da132e83b。** 差异涉及查询族分组及历史脚本输出复用。不能以 Git 的行为替代实测，也没有证明这两处差异造成所有循环。Broker 以其实际运行容器为准，不按 Worker 中的同名副本判断。

## 最小建议与边界

1. 已确认的实验问题是 CLI 表单无法回答、独立网络和授权条件不全、旧脚本漏载 MCP。下一次先逐项核验正式搜索服务、输入形式和工具清单，再比较同一入口和鉴权方式。保留权限边界。
2. 已确认的部署偏差应先用同一源码生成可复核的执行器清单。单独验证输出路径变更时是否共享已核验的计算，区分复用命中和重复决策。
3. 可能的成本放大点为长期携带大回执、工具目录和技能。先对同一请求做离线字节归因，再决定是否改变投影。当前证据不支持直接调低压缩阈值、关闭 Code Mode 或缩减权限。
4. 尚待验证的有网关逐片等价性、独立业务 MCP 在相同授权下的表现、原生后台压缩的净收益及模型差异。本轮未实现任何新干预。

[脱敏逐轮与工具事件](221-opencode-equivalence.json)中 A/B/C/D 对应有效装载样本，invalid-C、invalid-D、initial-mount、prior-inflight 单列。历史 D 与 E 的 turns 按账本出现顺序。空值表示缺测。统计保留计数与状态，不提供原始输入、响应正文、客户标识、凭据或模型推理。221 的隔离运行日志保留在受限目录 /opt/runtime-os/p18-d736e9f/audit267，平台用量与运行摘要位于 /opt/biz221/reuse 和 /opt/biz221/natural。
