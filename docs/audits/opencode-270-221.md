# 221 的 OpenCode 2.7.0 实验记录

2026-12-30，上海时间。基线 dev 229ca7a78，升级代码 9ab36f419。参见[源码审计和能力矩阵](opencode-270-source.md)。验收未通过。所有模型实验均使用真实 Qwen3.8-27B。协议夹具、独立判分和真实任务分开记录。

**当前部署** 15:10 已在 18100 验证 v2.7.0 主动业务询问镜像 468e96ec0997 与前端 0378c149e569。下文的 v2.6.7 回滚为此前演练，见末尾重新部署记录。

## 构建及隔离验证

- 在线基线由专用 Docker 实例实际执行得到 opencode v2.6.7，Worker 95468699e7fa，API 597a390848b5。不能将历史文档中的镜像当作当前备份。
- 指定代理 192.168.195.225 的 18118 端口从 221 和开发机连接超时。开发机取得官方包并核验发布摘要，传入 221 后再做脚本和 Dockerfile 双重校验。首次从 Windows 导出的许可证因 CRLF 被校验拒绝。重新从 Git 导出 LF，增加 .gitattributes 规则。Worker 使用旧镜像作为固定基础层，复制 dev 源码、Skills 与官方二进制，在 221 断网构建。没有从 TypeScript 重编上游 OpenCode。
- 221 上 JDK 17 和 Maven 离线编译。首次因未传前端目录无法运行 npm ci，后续使用已有前端，运行后端编译测试。核对 NativeSiloTaskService 主类仅版本字符串不同，两个内部类字节一致。基于原 API 镜像重打包 JAR，保留其余条目，构建使用代理参数和 network none。候选 API da8ba97f0a30，Worker 6cca6e2dcd07。
- 只读运行容器直接执行版本查询会因默认 HOME 不可写失败。将该次查询的 HOME 指向临时目录，实际 F 组 Worker 输出 opencode v2.7.0。正常任务由原生启动器设置独立的 profile。

## Symphony 离线结果

使用 221 的 llm-compatibility-gateway:dev-229ca7a78，挂载同提交 replay 目录，容器禁网。matrix、http、check、field-json、policy 用 --adaptive。derived 只读加载历史 Excel 任务请求与响应，首次 EACCES 后用独立 root 容器只读重跑，未更改样本权限。

|测试|实测|
|---|---|
|610 样本的协议组合|12,200 / 12,200 语义一致，errors 为空|
|截断及异常|2,099 / 2,099|
|大参数|64 / 64|
|历史真实参数派生|9 轮各 11 次，99 / 99|
|并发 16、32、80|上游请求数分别 16、32、80，批耗时 128、317、414 ms|
|HTTP 异常|12 条拒绝流无工具增量、无重试。缺少 DONE 时放行 0 个原生调用|
|标准协议|真实标准 1、合成 SSE 404、非流式 4、拦截 645|

离线对比检查网关输出，不调用真实业务工具。原生探针另验 length 携完整写入参数未产生文件。两类结果均不能证明所有线上调用误执行为零。未改网关解析实现。

## 回归

|范围|结果|
|---|---|
|Java 21 个测试类|127 通过，0 失败、0 跳过。包含身份、租户、审批相关权限过滤、MCP、预算、Shell、快照、下载与检查点。首次 H2 缺迁移文件，补传后又缺测试管理员引导值，使用测试进程临时随机值重跑。未改线上口令。|
|Linux OpenCode 专项|普通用户 118 通过、2 跳过，隔离 root 复跑 120 通过|
|原生探针|length、parallel、完整 JSON 加 length、MCP、技能发现、分析回执、三轮两次重启、压缩、隔离 Session 与 API 权限验证通过。最初 verify 缺同级源码映射，挂载完整目录重测通过。|
|完整 cline-agent-server|基线及候选各 564 项，557 通过、5 失败、2 跳过。|
|完整 coding-agent-node|基线及候选各 272 项，271 通过、1 失败。使用开发机离线 npm ci 和 npm test。|
|版本、归档和网关就绪检查|python -B scripts/test-opencode-release.py 三项通过。业务硬编码扫描无候选项。|

首次直接在精简 Worker 跑两个包时还缺 SDK、dist、测试夹具和历史证据。上表为补齐环境后两包各自的完整结果。未删除失败项。现有失败包括 analysis-evidence-mcp 缺 catalogSearchToolName、professional-report-review 模块缺失、business-prompt 缺验证状态断言、business-protocol 首次工具目录断言、business-recovery 交付判定断言，以及 native-skills 对 Analysis SDK、DuckDB、Polars 文案的断言。未为本次升级恢复旧业务门禁或更改断言。

## 真实任务口径

从历史 natEquiv221 的原始任务取出原题，逐字核对。新会话和幂等键由客户端生成，内部工作流字段由 Java 重建。原题 SHA-256 为 99a25f4048b1e8942833d5e28d415c2e374e5b061108c81b4796c3caef62b5cf，原生输入清单为 7b4ad3306a7024baca22c5f5228de1347ab621581e57a57b89bc6b7ee4989463。原始数据、口令、报告与模型日志不入库。

A–D 在独立无外网 Worker 中运行官方 run --standalone，Unix 转发仅连接既有模型路由。A、B 直达供应商，C、D 经 8443 的 Symphony。四组沿用同一只读快照、同一组 Skills、Python MCP 配置、1,000,000 上下文、4096 输出上限、关闭思考的请求参数以及 3600 秒任务时限。旧版与新版内置系统文本、工具实现随版本变化。原生 CLI 没有 Java 任务授权的在线行情及检索连接，也未另授搜索服务。E、F 使用 18100 的完整任务授权与 financial_indicator，线上模型名 qwen3.8-27b 亦指向 8443，不能作为直连样本。原生与完整平台的权限、技能暂存和模型请求参数不能视作完全等价。

早期 CLI 挂载路径不在专用守护进程可见目录内，出现空输出退出 0。更正映射后还有一次文件读取权限错误。两次均无供应商请求。下表只计收到真实请求的独立运行。重复数按工具名与参数相同统计，不能直接解释为错误循环。Token 取自供应商用量。CPU 是容器采样平均值，内存为采样峰值，未覆盖每个瞬间。

|组|秒|请求|输入 Token|输出 Token|工具完成/调用|重复|搜索取消|CPU / MiB|
|---|---:|---:|---:|---:|---:|---:|---:|---:|
|A|734.26|44|951340|23548|34/43|2|6|3.0% / 340.1|
|B|363.87|35|744679|13651|25/34|0|9|5.0% / 303.8|
|C|800.29|323|9819255|22901|54/321|301|267|11.2% / 496.8|
|D|1714.78|234|10919316|78519|20/232|18|210|4.7% / 352.8|

四组模型 HTTP 状态均为 200，CLI 均退出 1，任务成功各 0/1。四组均记录非交互运行不能回答 Web Search 表单。A 有 3 次 length，D 有 2 次。B、D 生成 Markdown，B 明示缺少基准，D 的持仓胜率与快照不能对应。A、C 的 output 目录没有交付件。两版本、两条路线均复现搜索阻塞。C、D 多次搜索，耗时和用量显著增加，不能据单次随机轨迹将差异归因到 Symphony。原题四组未观察到 subagent 工具，未采到完整压缩计数。

独立核验口径为 37 笔委托、27 笔成交、10 笔全撤，成交覆盖 16 个不同证券代码。20 项持仓含 1 项 ETF，另有两笔清仓。E 首次输出中成交涉及 18 只的表述错误，其他部分汇总相符。E 复测正确披露基准与行业数据不足，但卖出证券数量与复算不一致。两份报告均为技术交付成功，业务验证 INCONCLUSIVE。

## 长任务、压缩与恢复

使用 2.7.0 和相同的真实 Qwen 路由单独运行三份各 600 行账本。24,576 上下文组 133.08 秒，27 次模型调用、26 份用量、18 次工具完成。16,384 组 110.44 秒，23 次模型调用、22 份用量、12 次工具完成。后者第 6 次请求有 conversation-checkpoint，Todo 在检查点前后均更新，两个后台子 Agent 相隔 16 ms 启动。两组均退出 0，最终报告三份文件的 SHA-256 和有符号合计 4448197、4479590、4514947 均与独立复算一致。此样本在检查点之后启动子任务，未证明进行中的子任务跨压缩恢复。未将外部 Python Sandbox 任务计作原生后台任务。

真实中断探针初始配置冲突与只读挂载错误修复后，发现旧 AGENTS.md 保留在 system 中。按上游历史机制区分消息角色并核对模型实际回答，复验两次成功。另在独立卷完成目录转 Git 项目及跨版本重启验证。

## 18100 切换与异常

1. 在 221 的 /mnt/disk01/oc270 下保存原 API、Broker、Executor 与专用 Worker 镜像归档、容器描述、配置、两个业务 PostgreSQL 库及两个 Temporal 库、会话状态和 Worker 工作目录。各库独立 pg_dump，分别做 pg_restore -l，镜像、配置、会话与文件归档做摘要及可读性检查。运行时 socket 不进入 tar。各备份并非全系统原子快照，未在空机执行全库恢复。未清理其他业务的镜像或容器。
2. 13:55 核对执行器配置未变，连续两次确认在途业务数为零，保留原 API 容器。D 为单独启动的无网容器，模型转发独立于应用栈。切换专用 Worker 固定 ID、重启 Executor，使用原挂载和环境运行新 API。13:56:41 健康检查通过，随后首次 F 任务进入规划。
3. 13:56:44 ros21-gateway-trust 开始对新容器同步证书，13:56:52 Spring 进入 graceful shutdown。13:57:24 任务 CANCELLED，13:57:26 Docker restart，API 容器 ID 不变。期间返回 502。同步器 sync_gateway.py 的 restart_on_change 分支和 state.json 中 attempted 对应原启动时间。首次 F 任务没有已计量回执，不能归类为模型失败。
4. 13:58:33 确认 API 和 MCP 均为 trusted 后重新提交。仅 TCP 健康不足以开始实验。新增 `python3 scripts/wait-opencode-gateway-trust.py`，适用于已安装 ros21 HTTPS 同步器的主机。检查 Docker 健康和最近一份晚于两个容器启动时间的 trust 回执。脚本只读，不改证书或重启服务。在 221 实测通过。

## 回滚手册

停止接收新任务并排空业务，核对备份清单、容器及固定 ID 未漂移。锁定既有部署锁，停止候选 API，恢复旧 API 名称和原执行器配置的 openCodeWorkerImage，再启动执行器与原 API。仅当其余配置未变时才可整体恢复 executor.before。验证两个健康检查、网关信任、HTTPS、认证、旧任务归档和新任务。切换版本无需覆盖业务数据库。若涉及数据损坏，应先在隔离实例恢复相应时间点的数据与文件，核对增量及权限后另行切换，不能将验收期间新增业务直接回退。

## Runtime OS 真实任务证据

[脱敏统计](opencode-270-evidence.json)中 A–D 使用原生工具终态，E、F 使用 runtime_coding_event_view 中 MODEL_REQUEST_STARTED、MODEL_REQUEST_COMPLETED.usage、TOOL_STARTED 和 TOOL_COMPLETED。平台规划等其他模型开销不在该视图内。时长为 agent_task_latest 创建至更新之差。已完成工具数不能解释为成功发布报告数。重复按同一工具和参数摘要计数，最长连续重复序列按工具调用顺序计算，含第一次。该指标不能检测改写参数后反复探索的语义循环。未记录的压缩、解析异常和资源项不填零。

|组|终态|秒|请求 / 有用量|输入 / 输出 Token|工具完成 / 开始|重复|平均 CPU / 峰值 MiB|
|---|---|---:|---:|---:|---:|---:|---:|
|E|成功交付|733.376|46 / 46|2259319 / 20970|39 / 46|1|缺采样|
|E2|成功交付|545.985|50 / 50|2634882 / 16595|42 / 50|0|缺采样|
|F|取消|39.504|无回执|未知|未观察到|未知|缺采样|
|F2|用户终止（系统 FAILED）|1237.926|82 / 81|6985002 / 38262|46 / 80|36|9.8% / 432.5|
|F3|用户终止（系统 FAILED）|932.390|82 / 81|5824382 / 23808|78 / 79|2|18.7% / 421.0|

E 两次交付、两次均未通过业务校验。F 首次因部署重启中断。F2、F3 经用户确认均为主动终止，计入中断与资源消耗，排除出自然完成成功率及版本失败率计算。F 组没有可判分的完整样本，无法比较两版本的业务成功率。E、E2、F2、F3 各自匹配全部三个原始快照文件。动态分析指南摘要在 F2、F3 间有差异。F3 启动时 F2 尚未退出，按容器名分开统计采样，模型服务可能存在资源竞争。缺少相同负载下的独立重复实验，无法判定性能无退化。

- C 的重复含 261 次 websearch 和 40 次 shell，D 有 18 次同参 websearch。F2 的 36 次重复包括 read 1、分析查询 6、Python 24、报告生成 5。最长同参连续序列为 5。F3 有 50 次分析查询，只有一次同参重复，另有一次重复读取。不能把重复请求都算作实际重算。
- F2 第 397 号反馈显示报告章节使用 rowsFile，要求注册的 tableRef。参见 deploy/docker/python-runtime/analysis-sdk/src/analysis_sdk/report_spec.py 第 127、260 行及 dashboard.py 第 164 行，两种组件的输入契约不同。第 384、391 号反馈明确标示同一脚本曾执行成功，本次未执行，见 cline-agent-server/src/opencode-python.mjs 第 481 行。F3 取消前没有发起报告生成，不能将两次取消都归因于报告校验。
- 两次各有四个任务节点，模型调用分布均为 4、4、5、69。末次分析请求按原生时间分别在 14:18:41.831 与 14:30:44.797 开始。API 记录 CANCELLATION_REQUESTED 的时间为 14:18:51.544 与 14:30:45.679。模型失败终态在 14:18:54.140 与 14:30:47.177。两次 enterprise_token_charge 各有 81 条 SETTLED 与 1 条 UNKNOWN，汇总未把未知用量当作已结算。两次最终均为 Native analysis cancelled，最后一个节点的 stopReason 为 CANCEL_REQUESTED。DurableCodingTaskService.requestNativeModelBudgetStop 使用 BUDGET_EXCEEDED。用户确认在观察到反复查询同一业务语义后主动终止两次任务。相同的请求序号不能说明调用存在固定上限。取消不归因于 OpenCode 版本、预算或网关。
- F2 取消期间有 Stopped Native artifact unavailable 和 Temporal 不可重试 CodingContractException。NativeAnalysisActivityImpl 第 30 行把多种异常合并处理。NativeAnalysisBridge 第 855 行将已终止的取消任务转成异常。未获得可以判定越权的具体错误码。两次都没有可验收的最终报告。保留原授权、预算、工具和 SDK 校验。

## 业务语义澄清机制（用户复核）

用户观察到模型在业务定义不明确时反复改写 SQL，未标记未知或待补充，也未在页面请求澄清。参数摘要只测完全重复，不能量化同义改写。此项归入平台分析机制，独立于升级判定。

原始请求 openCodeQuestions 为 true。AgentChatModeHandler 传递该标记，NativeAnalysisBridge 还要求有效会话、OpenCode 和非绑定程序。opencode-worker.mjs 按授权开放 question，ChatMessageList.js 提交答复。F2、F3 均未记录 question 工具调用，无法据此证明原生工具已在该轮可用，也没有证据判定前端丢失了问题。coding-agent-node/skills/analysis-core/SKILL.md 已要求不猜测字段含义、暂停受影响部分并按需询问，但对重复查询的复核主要针对相同查询。

后续独立验证应以业务问题和证据是否变化为准。若缺少定义且现有数据不能回答，将受影响指标标为“未知（待补充）”，说明缺少的定义及影响。关键口径通过已授权的原生 question 请用户确认，保留已验证结果，回复后仅继续相关分析。无交互能力时在报告列出待补充项，继续可独立完成的部分。用等价 SQL 改写、正常分页、独立复算和新增证据分别验证，避免以固定次数限制正常探索。本次实验未验证该闭环。

## 回滚实测与剩余风险

14:32 确认活动任务数为 0，专用守护进程无在途 Worker，按上述步骤回滚。14:33:51 健康检查通过。原 API 镜像 597a390848b5、原 Executor 配置逐字节比对、原专用 Worker 实际输出 opencode v2.6.7、HTTPS、API 和 MCP 启动后的 trusted 状态均已核对。重新认证后成功读取 E 的三个快照匹配记录并下载原 14774 字节归档，长度与 SHA-256 一致。直连及 Symphony 再次请求真实模型均返回 HTTP 200。没有覆盖数据库，没有在回滚后再跑整份证券任务。磁盘 /mnt/disk01 余 21 GiB，/opt 余 40 GiB。校验容器内 JAR 后已清理两份重复构建件。受限备份和脚本 cutover.py、rollback.log、candidate-api.log 保留在 221 的 /mnt/disk01/oc270。此次回滚已执行，不能重复调用依赖旧容器临时名称的脚本。

本次仅确认已覆盖的边界与场景。两包全量测试仍有六项基线失败，A–D 非交互搜索无法完成，F 组没有完成交付。尚未证明所有跨租户路径、后台任务跨压缩与外部作业协同、全库恢复、全功能无退化及性能验收。当时恢复 v2.6.7，后续按用户要求重新部署 v2.7.0。

## 重新部署与业务语义修复

按用户确认，先在 14:39 排空业务、切换 API 和 Worker 至 v2.7.0，再在该版本修复。证书同步首次状态为 waiting 并触发重启，14:42 重新确认 API 和 MCP 健康且 trusted，真实直连及网关均为 HTTP 200。14:47 再次确认任务为零，仅替换 Executor 的固定 Worker 镜像，原 API 保持 da8ba97f0a30。新镜像 dev221:oc270-meaning 为 sha256:f9ad0bb5219a1340efc24398db87dcd6e2df2f4e9509ba1d3d5177a748079737，实际执行 --version 返回 opencode v2.7.0。服务器 apply-meaning.py 核对镜像与配置后激活，保留 executor.270.before-meaning。此前 cutover.py 的镜像漂移保护会拒绝新 ID，不能在新配置直接套用旧回滚命令。

- 字段查询区分未观测列和已观测但未声明含义的列。对后者返回成功的目录回执，meaning 与 dictionary 独立。字段标题、物理类型、统计分布不能证明业务定义。声明冲突、需查看完整字典分别标示。
- 在分析条目阻塞、字段含义或码表缺失及可复用结果的相关回执中给出条件性澄清选项。仅 Java 已授权提问的 Worker 提示原生 question。保留批准范围、原生调度和所有 SDK 工具。analysis-core 按业务问题检查新证据，沿用已有 BLOCKED 条目、原生表单和用户回答；缺少答复时标记未知或待补充，继续独立分析。没有用 SQL 字符串或返回值相同来断定业务语义相同。
- 221 在本地校验归档与固定基础层上从源码重建，Worker 专项 57 项通过。扩大到 opencode*.test.mjs、semantic-clarification、query-feedback 和 analysis-cycle 共 151 项，隔离容器 root 下全部通过，包含前述测试。没有重写基线失败项。
- 真实模型专项使用独立合成数据，原题另测。早期只挂文件未成功加载 Skill 的运行不计通过。切换至平台 MCP 分发后，宽泛 CLI 配置下曾调用 classify 遇到外网不可达，另有一次模型把总数 71 算为 57，一次容器名冲突未运行。按 openCodeWorkerPermissions 生成分析权限后，模型加载了已修改的 analysis-core，发出原生问题并接收测试程序给出的自定义口径，返回 71 和 40。这轮 MCP 加载实验与线上内置指引路径不同，后续改用下述原生 instructions 复验。此测试未驱动浏览器，不能证明每种不确定情况都会触发表单。

### F4 与最终修订

[脱敏复测数据](opencode-270-clarification.json)。14:48 在 18100 以原题和原始设置启动 F4。实际 Worker f9ad0bb5219a，三份快照全部匹配。14:57 收到 CANCEL_REQUESTED，任务视图 FAILED、分析节点 TASK_CANCELLED。未确认取消发起方，未自动重提。耗时 568.434 秒，模型请求 49 次，计量输入 2,905,352、输出 8,244 Token。51 次工具调用中 46 次完成，包含 17 次分析查询请求。相同工具与参数摘要重复 0 次，不能据此排除语义相同的 SQL。未观察到 question 调用或 live-results 表单。没有证券报告可供业务核验。容器采样平均 CPU 26.4%，峰值 462.1 MiB。

F4 反馈出现 Unable to load skill analysis-core。原生 Worker 通过 analysisReview 的 instructions 注入内置方法，专业 Skills 由另一路径发现。分析阶段模型回执可见 analysisCoreCount 为 1。/analyze 与工作区指引重复点名可能导致多余加载，删除这两处冗余名称，保留原生 instructions、完整 Skill 和专业 Skills 发现。F4 还出现 SQL 解析、列引用和已有结果文件冲突，未放宽校验。

最终镜像 dev221:oc270-core 使用 221 源码构建，固定 ID sha256:95e77da841a1de84b438fbd8a0ef1e8965216a606938840829183c9d24a8027b。加入 workspace-guide 回归后 159 项通过。coding-agent-node/scripts/verify-opencode-clarification.mjs 使用真实模型和隔离容器的 /io/model、/io/provider.json，按实际 runtime-analysis 选择权限及 instructions，验证系统收到修订内容、原生 question、答复和最终值。两次均通过，分别 13.57 秒、10.35 秒。题目采用合成记录，答复由测试端提供。未覆盖浏览器 UI 或完整证券任务。

14:58 排空任务后运行 apply-core.py 切换 Executor 的固定 Worker ID。API 和 MCP 健康且 trusted，读取在线配置与目标 ID 一致，Worker 实测 opencode v2.7.0，真实直连和 Symphony 返回 200。保留 executor.270.before-core。后续主动询问版本仍使用 v2.7.0。F4 发生于这次指引精简之前，不能作为最终镜像的完整业务验收。

## 业务询问与页面补充

用户希望在口径或操作不明确时看到当前决策、原因和建议。沿用原生 question、Java 任务身份校验、ChatMessageList 的 live-results 轮询和原任务答复接口。授权分析任务由 analysis-core 引导模型说明已知事实、缺失内容及结论影响，给出可行选项、选项影响和最小补充材料要求。是否询问由原生模型决定。未增加第二个循环，未将回答当作 Java 审批或读取授权。

- NativeQuestionForm 支持单选、多选、自由文本、选择加说明、单题暂缓和停止整轮。暂缓会提交明确的待补充回答，不携带本题已选内容或草稿。旧版 dismiss 仍停止整轮。审批及验证码使用原有工作流，不开放文本导入或暂缓。
- 可粘贴材料或本地读取 8 KiB 以内 UTF-8 TXT、MD、CSV、TSV。导入后可检查编辑。只提交文本摘录，原始文件、文件名和路径不上传。单答含说明不超过 2000 字符，多选含补充说明最多 20 项。二进制、非法编码和超限内容不截断提交。应先去除敏感内容。PDF、图片和 Excel 整体附件未纳入运行中问答。
- 本地 Vitest 共 73 项通过。Chrome 在 390、960 像素宽度对真实 Vue 组件做了选择、导入、暂缓、提交及页面宽度验证。浏览器使用测试问题和回执，不作为模型验收。
- 第一版真实模型一次提出问题后正确计算，另一次连续猜测不存在的规则文件路径，已停止该隔离测试。修订后只根据用户、目录、文件列表或来源引用定位规则文件。最终镜像用同一合成记录测试两次，均在首次工具调用发出原生 question，接收测试端答复后返回 71 和 40，约 16 秒和 10 秒。159 项 Worker 回归通过。这些结果未证明所有模糊情况都会触发表单，未以此替代原证券题业务验收。
- 221 使用锁定依赖离线编译前端，装载同一提交的 chatchat-common 资源。修正首次解包后 esbuild 执行权限及缺失的共享资源挂载后构建通过。保留旧的哈希资源供已经打开的页面使用。与原 API 对比，1678 个非静态条目的 CRC、大小和压缩方式相同。原容器保留为 runtime-os-app-stage-api-1-pre-ask270，Executor 原配置为 executor.before-ask。

15:08 三次在途检查为零后切换。API dev221:oc270-api-ask 为 0378c149e569，Worker dev221:oc270-ask2 为 468e96ec0997。15:10 证书同步重启后验证 API 和 MCP 均 healthy、trusted，模型直连和 Symphony HTTP 200。HTTPS 访问 18100 的 index.html、index-0MOVsxLh.js 和 ChatAssistantView-Bcw5wjZm.js 均与服务器构建内容逐字节一致。重新登录后读取 E 的历史快照和报告成功。未在真实客户任务中自动代答。清理两份重复 JAR 和解压依赖后 /mnt/disk01 剩余 21 GiB。
