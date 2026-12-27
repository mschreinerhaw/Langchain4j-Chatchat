# 221 原生 Todo 与分析方法验证

2026-12-27，OpenCode Linux 2.6.7，Java 任务接口，模型回执 qwen3.8-27b。按原证券账户选股问题复测，包含历史交易、当前持仓、清仓、外部行情及同期市场与行业比较。账户、交易、查询原文、上游凭据均不随日志提交。

## 权限与加载核查

- [原生 flag](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/schema/src/config/flag.ts) 将 todo 设为显式启用。[插件](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/tool/plugin/todo.ts) 另行检查 todowrite 权限。原 Worker 没有开启开关，deny(*) 后也没有对应授权。仅在 Skill 文字中要求模型用清单不能解决这个问题。
- cline-agent-server/src/opencode-worker.mjs 的 openCodeWorkerPermissions 继续从签名能力映射 read、glob/grep、skill、shell、question、受限子代理和 edit。[原生 write](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/file-write.ts) 和 [patch](https://github.com/anomalyco/opencode/blob/v2.6.7/packages/core/src/tool/plugin/patch.ts) 都检查 edit。工作区的输入、配置、Skill 仍受写保护。保留受控 Java 检索及行情入口，未开放通用外网、外部目录、任意子代理或未授权 MCP。Code Mode、直接工具、诊断、预算和原生压缩配置未改。
- 221 活跃试验 Worker 的许可中有 read、glob、grep、skill、shell、question、execute、subagent、edit，进度与交付组还有 todowrite。profile.json 为独立最小分析配置首个带工具的真实模型请求，核心正文出现一次，含 write、edit、read 和 todowrite。该配置仅挂 Python MCP，不能用来判定业务工具是否存在。也可见 opencode_worktree_remove，官方 opencode.ts 将其归在 edit 下，未执行删除测试。未证明所有原生功能均等价。
- native-check.json 是显式要求更新清单的独立 Qwen 冒烟，创建、读取、更新成功，不能计入主动采用率。额外采集首次忽略了无 tools 的后台请求并触发采集器 KeyError，修正为仅采首个带工具请求后重新取得 profile.json。两次采集均不属于证券实验。
- 参考 [Data Formulator 核心注册](https://github.com/microsoft/data-formulator/blob/5477f0e236426dc8f74a498ec400414fba7fbc0f/py-src/data_formulator/analyst/skills/core/skill.py)，在 da9427cae 通过原生 instructions 加载 coding-agent-node/skills/analysis-core/SKILL.md。仅 runtime-analysis、非 Studio 且具备 skills/read_files/python_execute 时默认开启。沿用现有专业 Skill 目录，未新增同义工具或复制业务规则。RUNTIME_ANALYSIS_REVIEW=off 可在启动 Worker 前关闭本轮增量。未更改共享服务的默认镜像。
- 回归测试见 cline-agent-server/test/opencode-native-boundaries.test.mjs。Windows 本地 opencode-*.test.mjs 111 通过、7 跳过，打包校验覆盖 28 个包。另在 scripts/analysis-221/Dockerfile 补齐核心文件复制。

## 实验与指标

A 沿用 a806e02b7 同题同授权实测。B/C/D 使用 98c0a64bf，分别为 plan、progress、delivery。B 增加需求、数据和计划，C 增加原生清单与过程审查，D 再增加缺口与交付审查。C 首次多带 1 份摘要，C2 为重跑。Dcore 独立验证精简后的默认版。各任务通过原 Java 入口创建，单独会话、按运行 ID 绑定隔离镜像，预算 3600 秒。比较原始三份快照哈希，实时网络响应可能变化。所有样本包括停止和失败均保留。

|组|快照与 A 相同|原生状态|清单写入|SQL 调用/重复|直连行情重复|行情复用事件|模型请求|总 Token|秒|HTML 文件数|
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
|A|是|CANCELLED (所有者停止)|0|22/11|0|0|58|3,720,399|576|0|
|B|是|CANCELLED (所有者停止)|0|0/0|13|13|67|4,077,470|431|0|
|C|否|CANCELLED (所有者停止)|0|13/2|0|0|66|4,353,304|412|0|
|C2|是|FAILED|0|25/20|13|11|93|8,172,459|562|0|
|D|是|FAILED|1|20/18|0|0|65|4,267,617|416|0|
|Dcore|是|FAILED|1|0/0|37|0|69|2,715,272|292|0|

重复按同一主分析任务 tool.started 的非空参数摘要去重，直连行情仅计 runtime_direct_market_*，不含 Code Mode 内部调用。重复请求、命中复用、实际计算分别理解。Token 汇总已有用量的请求，缓存读取包含在输入中，HTTP 400 未上报用量不补估。各 JSON 的 turns、events、snapshots、stopByOwner、planUpdates 可回查，-live 和 -sql 为 Worker 退出前采样，可能有尚在流式生成的片段，计数以终态账本为准。

## D 组关键证据

模型主动列出五项，覆盖快照范围、交易及持仓清仓、外部行情、相对比较、HTML 交付检查。仅写入一次，初始一项完成、一项进行中、三项待办。未持续更新。D-sql.json 采到同参数 19 次，前三次 SQL 解析器报告语法错误，字段引用中间有空格。之后 16 次返回 SKIPPED / UNCHANGED_SQL_ERROR，其中 14 次还带重复提醒。analysis-progress.mjs 的 blocked 已阻止相同失败输入继续计算，原生工具状态 completed 仍可承载跳过回执。最终共 20 次 SQL 调用、两种参数。末次模型请求 108 条消息，工具结果累计 183222 字符，上游 HTTP 400 invalid_parameter_error 明确报告 Repetitive tool calls detected，事件 317、319、326 是同一异常链。不能把它归因为业务定义缺失、额度耗尽或超时。

opencode-python.mjs 的 boundary.blocked 在 execute 之前返回。C2 也采到三次解析失败后 17 次跳过，最终上游以重复工具调用拒绝请求。没有证据表明持续重算 SQL 是唯一原因。B 与 C2 均存在行情复用，但命中复用后模型仍会再次提交请求。

## 精简版实测及验收

Dcore 使用 eea63f8fe，镜像 sha256:b3779eebd9bb648c6628d61f86b597c16b2f6c4232be2238f43fafba96ec4f33，补充区分 SKIPPED 和成功计算的说明。与 A 一致的快照，实际 Worker 为一个 instructions 文件和 experimental.todo=true。首个主分析请求 systemChars 15642，较 A 多 821 字符，较 D 少 424 字符。已主动列出数据盘点、个股行情、同期基准、相对比较、报告五项，调用过一次诊断。仅更新清单一次，未推进到交付。

行情历史工具调用 43 次，只有 6 种参数，3 个完成回执、40 条 Broker 失败事件 RUNTIME_TOOL_OUTCOME_UNKNOWN。采样看到 MCP 传输 HTTP 400。governance-server.mjs 的 awaitingTool 捕获分支会对未列入授权错误的在途失败给出统一未知码。Java 和 MCP 服务日志未取得对应参数校验详情，故无法断言是入参、行情服务、授权或其他原因，也不能把 43 次视为实际访问行情源 43 次。随后模型请求因重复调用被拒绝，事件 319、321、328。两处 HTTP 400 分属不同调用链。

**未通过业务验收。** 六次运行均无完整交付，三次有所有者停止记录，三次上游拒绝重复调用。无可独立核验的最终分析，正确率不可评估。D 与 Dcore 的计划标题覆盖主要工作，但没有给每项写出可判定的完成标准，尚未验证按证据调整、处理缺口和交付审查。提前终止、动态时点和单次样本不能证明效率收益。未进行额外模型审查，未放开权限、改变执行预算、压缩、重试或会话策略。

建议暂留 18100 原镜像。下一步优先贯通 Java 拒绝原因、Broker 和模型实收回执，以请求 ID 核对具体失败以及重试前后实际参数。将 SQL 跳过和真实成功分开统计，核对模型能否从跳过回执定位原错误。此次未改执行控制。实验后已恢复原 Executor fd23e18489ca，18100 首页 HTTP 200。
