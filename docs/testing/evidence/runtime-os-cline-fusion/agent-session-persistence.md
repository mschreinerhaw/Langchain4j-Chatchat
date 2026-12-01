# Cline Session 持久化及恢复设计与验收记录

基线为 `e6342af00`。本轮实现提交为 `0e988cce7`。G001/G002 保持开放。

## 已有持久化边界

| 组件 | 当前持久化行为 | 尚缺的证据或能力 |
| --- | --- | --- |
| Java Native 执行 | `DurableCodingTaskService` 经 PostgreSQL `runtime_evidence_entry` 保存任务记录、私有状态、执行租约及 Fence Token | 业务任务 ID 到运行实例的关联需从正式任务登记取证。 |
| Temporal | Plan Workflow 将实际子执行的命令与结果保存为有序 `PlanToolExecutionReceipt`，重放核对执行范围和步序 | 该命令由 Runtime 调度，其调用身份与 Core Tool Call ID 尚无可信绑定。 |
| Gateway | 分配记录和计划检查点写入宿主状态目录，原计划字节按 SHA-256 保存 | 重新加载时对非终态 Session 采取失效保护。原 Core 的上下文恢复尚未接入。 |
| Cline Worker | Host 的 `session.json` 和事件日志保留外部 Session、Core ID、Epoch 和轮次。Worker 启动时将未完成状态置为 `recoverable` | 当前 Host 流程尚未加载原 Core 会话历史，也未恢复待处理工具或供应商请求。 |

Java 在接到 Gateway 的真实身份快照后，在归档事件和推进任务前，以任务日志的比较交换机制登记 Native 任务、业务运行、Gateway Session、Worker、Core、Epoch 和可见轮次。原有绑定在同一执行内拒绝身份替换，轮次可随真实 Core 快照推进。计划封存前核验 Core 和轮次匹配，校验原始计划字节后将登记信息、检查点标识、原执行 Fence 和当前检查点 Fence 一起提交。旧格式在下一次合法观察时补充字段。本轮复用 PostgreSQL 已有检查点表，未引入数据库 DDL。

## 恢复边界

1. Core 可恢复历史、工作区和待处理的 Tool Call 要与 Session 检查点建立内容绑定，并保存在 Worker 停止后仍可访问的位置。恢复前，按作用域验证持久化清单、原 Core ID、检查点哈希以及旧 Worker 停止证明。
2. MCP 调用仅接受可信 Core 工具开始记录的真实 Tool Call ID。把租户、业务任务、运行、原 Session、Epoch、轮次、工具输入哈希和执行 Fence 与实际 MCP 执行绑定。Runtime 现有的步骤 ID 继续用于 Temporal 重放。
3. 验证 MCP 原始结果后，以回执标识或内容哈希去重。分别记录结果持久化、投递、Core 确认及供应商响应。重复请求返回已有状态。发现未确认的外部操作时按实际执行登记查询，并保留不确定状态。
4. Worker 重新分配需要独占租约和新 Fence。保留逻辑 Session 身份，以持久的 Core 会话历史恢复原 Core。旧 Fence、Epoch、跨租户或过期轮次均应被拒绝。原 Context 恢复成功以前不派发工具或模型请求。
5. 正式链路以真实供应商请求与响应为准。报告按原证据门禁验收，Docker 与 InnoDB 分别核对原始数据、关键声明和交付文件。

## 当前验证

- 本地 Java 全模块依赖编译通过，Session 登记与现有提议相关定向测试 50 项通过。零 Java 业务生成边界门禁通过。
- 在 18477 的原隔离库核对了现有 PostgreSQL 证据表和该运行的两条 Native 任务投影。真实 MCP 查询已在前序运行中完成，原规划 Session 的供应商日志 SHA-256 仍为 `465128c321f86748eddbc38bdcb79bbea8f0263fb0d5509ab20115ade59d614f`，没有取数后的模型请求。
- 原隔离 Session 保留供对照，本轮未切换 18100 或 18477。原始回执投递、Core 历史恢复、Worker 重启和最终报告均待验收。
- 服务器源码编译通过，日志位于 `/mnt/disk01/source-restore-82064d396/g001-0e988cce7/compile.log`。
