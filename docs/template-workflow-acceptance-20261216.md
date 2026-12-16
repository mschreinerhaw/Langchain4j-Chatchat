# 221 模板工作流真实入口验收

2026-12-16，18100，main 0fe2b93bc，Qwen3.8-27B。通过 POST /api/v1/agent/tasks 提交 agent_chat、interactive_chat、SMART 请求，以 GET /api/v1/agent/tasks/{taskId}、COMPLETE 事件、工具审计和原生交付事件对账。原生单独测例使用 POST /api/v1/coding/tasks。仅记录统计及定位标识，不保存凭据、客户明细和容器列表。

## 正式对话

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
