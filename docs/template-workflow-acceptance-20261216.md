# 221 模板工作流真实入口验收

2026-12-16，18100，main 0fe2b93bc，Qwen3.8-27B。通过 POST /api/v1/agent/tasks 提交 agent_chat、interactive_chat、SMART 请求，以 GET /api/v1/agent/tasks/{taskId}、COMPLETE 事件、工具审计和原生交付事件对账。原生单独测例使用 POST /api/v1/coding/tasks。仅记录统计及定位标识，不保存凭据、客户明细和容器列表。

## 12 月 16 日晚间复验

221 上使用 18100 正式接口和已发布工具，API 分阶段更新至 approval1216g，Worker 使用 approval1216a。以下编号可在监控和 Java 工具审计中复核。HTTP、SQL、SSH 和 Python 使用分阶段构建，未在最终镜像重复执行全部只读业务。

| 场景 | 任务编号 | 结果 |
| --- | --- | --- |
| HTTP 正式对话 | 7f8b90de-8052-479a-b625-31dea0aa742a | SUCCESS / SUCCEEDED，GET 一次，STARTED、ACTIVE，1 条记录。原生任务 030df58f 读取复用数据集 |
| HTTP 重启接续 | temporal-native-86a97df58861424e1cb3fb057cb5d823885a660e3def8f37f65dfba4e8621f87 | 单独测试。审批中重启 API，原表单仍有效。执行号 c9afcedf5bd6 在 11:02:27 UTC 要求确认，11:04:18 同号成功一次。任务 COMPLETED，模型仍要求再次确认，未将本次计作业务内容读取验收 |
| SQL 正式对话 | 1cb64961-c99d-4d03-be1a-db7e1fc94355 | SUCCESS / SUCCEEDED，点名 MYSQL_DATABASE_SIZE 后 SQL 执行一次，返回 db、size_mb。此前未提供模板编号的 68f16f2a 按发布组执行了 9 项 |
| SSH 正式对话 | 51e5c6f3-e584-41fd-bbda-7778c951ac77 | SUCCESS / SUCCEEDED，按已授权工具和资产编号选择，CHECK_DOCKER_PS_ALL 一次，12 个容器中 4 个运行。原生任务 7a79b763 完成 Markdown 交付，含快照引用。正式前置查询按既有策略执行，没有人工代批 |
| Python 原生 | temporal-native-6013b072ce21c159d710a3133a3bd441343e863d832afcfbbbe89812d5e97a42 | 断网环境中运行 TPCDS 同源码副本，执行号 5fa718ef4324，get_dataset 读取成功。1999 年年度样本减去 1 月 Music 样本的净收款差额为 115062.55，仅为样本核对 |
| Python 正式对话 | 10f8144b-6cb6-4290-9344-4bfebcd8a2dd | SUCCESS / SUCCEEDED，明确要求查询和执行，受控组查询和 python_template_execute 各成功一次。原生任务 05bc0973，最终回答含差额 115062.55 和快照引用 |

Python 验收中，924b92f1 的结构化参数超出检索关键词预算，0671279f 的子工具被替换成父工具，43f8f622 的旧契约缺少必填 query。本轮分别修正了授权工具本地排序、同服务父子匹配和必需 query 绑定。6fa0eaaa 的模型只选了查询，未执行程序，未计为成功。验收后测试 Agent 已撤回，临时发布组已下线，副本脚本已删除，模板及断网环境已停用，原模板保持 PUBLISHED。

最终 Java 定向测试 143 项通过，1 项缺历史样本跳过。不同任务服务实例对同一 JDBC 存储的审批读写、领取和拒绝由集成测试验证。实际服务器完成单实例重启验证，未实际部署双 API 负载均衡。

Windows Worker 工作流与业务定向测试 6 项通过。全量 Node 测试在并发度 2 下通过 312 项，跳过 48 项，失败 6 项。基线 7271ca6d5 同样复现两项缺失模块或导出、三项早期业务契约断言及 Windows 不支持 /proc/self/fd 的交付测试。默认并发下另有一次请求体测试失败，单测与降低并发后通过。

旧契约复验读取 221 的 mcp_tool_workflow_contract 记录并交由 Java 插件注册表匹配。历史无协议族的 jmx_capability_query 和 jmx_monitor_execute 匹配，当前 mcp.jmx-template.v1 以及历史 mcp.jmx-capability-query.v1 均拒绝与无协议族执行器混用。没有可用的同族发布组和 Agent，未激活旧契约、变更权限或执行 JMX。

此前 SSH 任务 ab86969c、9759eeec 的目录选择文件无效，未执行 SSH。69d7e7a4 已取数，结果文件 JSON 校验失败，外层 PARTIAL_SUCCESS。保留失败记录。

## 早期正式对话复验

221 的 API 测试镜像为 chatchat-api:align1216e。正式对话任务 8c70f4f4-cc89-4854-bc49-2e01a2982891 最终为 SUCCESS / SUCCEEDED。对应原生任务 temporal-native-7a445d3c2b9783f116721d976d34615670d56fc5f42e9d7c4950df1910c5c8e8 为 COMPLETED，Silo 版本和 SHA-256 已验证。

清算用例点名一个模板并使用默认参数，工具审计记录一次目录查询、一次业务执行。OpenCode 的 execute_template、get_execution_status 和 get_dataset 使用执行号 ab94c2028fb3efc451f68cb67499cc5c0aa68fd8f53850c60626015e62924cf4。Java 回执为 TASK_SNAPSHOT / SUCCEEDED，模型读取 300 行 25 列。没有第二次清算业务执行。

HTTP 拒绝用例 temporal-native-c4b479e9659a632400a4a7eb711587729a5b09dc6f01cf198a613dfc75bfe639 仅产生 confirmation_required，模板回执为 REJECTED，未产生 HTTP 成功执行。模型回答完成与业务拒绝分别记录。

服务器 JUnit 定向测试 111 项通过，0 项失败。缺少 ANALYSIS_PROJECTION_LIVE_FIXTURE，跳过 1 项历史数据回放。API 重启的健康检查早于动态 MCP 工具注册，任务 0f93e2cf 在注册完成前失败。部署时需等对应发布工具注册后再验收。未修改客户环境。回滚使用本轮保留的 calendar1216b 镜像与 before27 容器配置。

## 单次审批与恢复复验

221 的 Java 服务通过已有 live-results 和 questions 接口展示审批并接收用户选择。确认绑定当前任务、随机表单和原始调用，工具参数、资产与执行号不由回答方提供。审批令牌仅保留在 Java。确认后重新验证任务、执行租约和发布授权，再将原调用交回 ToolRuntimeService 校验。拒绝、超时、停止或授权变化均不允许继续派发。

| 原生任务 | 审批审计与交付 |
| --- | --- |
| temporal-native-12dc12c3ed1f4d8b4a2cb50fb55d9466302e29b2ec5429f0deda9a5dd3cc8615 | CDH YARN GET 的执行号前缀 6298d6eaa5。确认前 confirmation_required，确认后同号 success 一次。get_dataset 后读取到 STARTED 和 ACTIVE |
| temporal-native-aa25ac5cc6b6c4371b949bca532935dab7dcfd03ca741992923c3155cb45b8d8 | Docker 数据库模拟服务器 CHECK_DOCKER_PS_ALL 的执行号前缀 4bc9d54276。确认前 confirmation_required，确认后同号 success 一次。读取到 11 个容器，运行 4 个，退出 7 个 |

这两次复验使用 align1216a。模型将等待确认后的成功回执误述为无需审批，审批事实以 Java 审计为准。后续版本已在回执中增加 approvalStatus 字段。按单次授权范围未重新批准执行。

早期版本使用 45 秒进程内等待，晚间版本改为任务私有检查点。实际验收使用登录账号调用正式接口，未做浏览器点击验收。

## 改造前的正式对话

| 任务 | Java 前置计划 | OpenCode 分析 | 对话结果 |
| --- | --- | --- | --- |
| 9365705e-66fc-4827-ac02-b6d5d6c09681 | financial_indicator 选择 10 个模板，API 执行成功 6 次，拒绝 4 次 | temporal-native-6ed112dd 调用全部六个工作流工具，新增一次成功的清算查询，读取 300 行 25 列 | PARTIAL_SUCCESS |
| f983855c-b1e2-441c-b141-e38eb66c6531 | yarn_task_assistant 选择 16 个模板，HTTP 执行成功 12 次 | temporal-native-e947d63e 的独立调用待审批。回答取自前置快照，CDH 集群状态 STARTED，HA 为 ACTIVE，共 1 条 | PARTIAL_SUCCESS |
| 846cc4d5-2b3f-4623-8c47-ec42affa4c24 | server_ops_assistant 选模板时尝试写入只读 input，未获得可执行计划 | 未执行 SSH，回退直接回答 | PARTIAL_SUCCESS |

清算执行号 c212640438c4c7fe9a25e8fb6e9793534d36e30494a937ff25c400028dca5b52。分析阶段的业务执行审计为 success。报告中列出的前三列为 busi_date、seq_no、cust_num。两次查询的结果不能假定相同。模型报告前置快照与动态查询存在行级差异，未独立确认原因。

两条原生分析均完成 Silo 版本与 SHA-256 校验。正式对话 COMPLETE 事件的 debug.agent.observations 记录工作流检查未通过。清算缺少 api_service_query，HTTP 缺少 http_capability_query。两条计划均无缺失步骤，但服务发现必需工具没有完成记录。任务详情的 datasets 为空。不能用原生任务完成状态替代外层工作流验收。

## 原生独立验证

- temporal-native-45a0ee2c 发现 CDH 集群状态模板并提交只读 GET。execute_template 与 get_execution_status 返回 APPROVAL_REQUIRED。执行号 09a5263610ae49c9ca0d1dd88f0db0f33d7d73a072db97f93f2becda2b420db0。未产生本次数据集。
- temporal-native-954a903b 查询授权目录，未找到主机名模板。temporal-native-12864e6b 按发布标题查询到 Docker 数据库模拟服务器及其容器列表模板 CHECK_DOCKER_PS_ALL。主机允许的命令范围与 Agent 已发布模板范围不同。

## 复验标准

1. 保持 Java 审批和资源绑定。核对选定模板、参数及资产，确认审批事件与业务执行号对应。
2. 分开统计 interpretation_plan 和 analysis 审计。固定发布组启用 completeSupply 时，AgentOrchestrationEngine 选择整组候选。单项查询不得将整组执行算作单次调用。
3. 依次核对业务执行成功、数据集可读取、结果内容、交付校验、必需工具与最终对话状态。拒绝、待审批和直接回答均不计为成功取数。
