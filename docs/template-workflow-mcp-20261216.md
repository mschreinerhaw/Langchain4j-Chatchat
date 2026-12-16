# OpenCode 模板工作流 MCP 服务

## 接入与职责

服务名为 `chatchat-template-workflow-mcp`。OpenCode 在隔离 Worker 内使用名为 `template_workflow` 的远程 MCP 配置，地址为 `http://127.0.0.1:18329/template-workflow/mcp`。该地址仅在当前任务内有效。Worker 使用无状态 Streamable HTTP POST。Broker 按固定路由设置 `X-Runtime-Mcp` 并转发至 Java 现有的 `/internal/runtime/native-coding/mcp`，不向模型提供服务凭据。平台无需为每个模板注册 OpenCode 工具。

| 工具 | 传入字段 | 回执 |
| --- | --- | --- |
| search_assets | 可选 query 和 offset | 授权资产及分页信息 |
| list_templates | assetId，可选 query 和 offset | 当前资产上的模板引用和标题 |
| describe_template | templateId | 发布版本、参数 Schema、默认值及已声明的输出 Schema |
| execute_template | templateId、parameters 对象 | executionId、执行或审批状态，成功时有数据摘要 |
| get_execution_status | executionId | 本任务保存的回执 |
| get_dataset | executionId | 下载验证后的 JSON 文件路径、SHA-256 和引用 |

分页每次最多 20 项，nextOffset 为 -1 时结束。模型使用发现工具返回的不透明标识。业务参数按 TemplateInvocationBridge 校验，用户没有提供的值交给契约默认值处理。模型不得提交执行器、连接信息或审批标志。

## Java 授权与执行

1. NativeTaskCapabilities 对已发布 Agent 计算权限快照。TemplateWorkflowDirectory 使用数据库授权集合、Agent 绑定、有效主体、模板权限和调用者可见的资产版本交集。仅向有可用模板的 OpenCode 任务授予六个工具。规划、Studio 和无授权子 Agent 不继承该能力。
2. 每次调用都重新核对 Agent 发布及目录摘要。目录变化时拒绝旧授权，需重新创建任务。固定发布组按同一服务、模板发现关系和 TemplateWorkflowPluginRegistry 匹配唯一执行器。已明确绑定的执行器按插件协议匹配，隐式依赖须声明匹配的父工具。旧契约通过低优先级兼容插件处理。单独发布的受审模板使用现有 TemplateCapabilityService 授权校验和 TemplateCapabilityPublisher 注册的工具。
3. Java 通过 ToolRuntimeService 进行实际执行和权限、审批、版本校验。相同任务、模板版本及有效参数复用执行回执。派发前持久化执行标识，结果不确定时保留未知状态，避免自动重发。需要确认时，由 Java 向已登录任务所有者提供一次性表单。批准后重新校验并继续原调用。模型无法提交审批令牌。未能展示表单时返回 APPROVAL_REQUIRED，超时为 APPROVAL_EXPIRED，拒绝为 REJECTED。
4. 数据以任务专属 Silo 资产归档。get_dataset 重新校验任务、授权和哈希。Broker 校验大小及 SHA-256 后写入工作区，去除传输内容再返回模型。NativeAnalysisBridge 根据交付事件按执行 ID 去重，将补充数据纳入引用、字节、行数和完整性统计。文件有数据不代表业务结论已核验。
5. 当前执行为同步调用。执行次数使用现有 data-supply 的 maxRounds 配置。单份 JSON 交付上限为 1 MiB，超过时返回 DATASET_LIMIT_EXCEEDED，不截断冒充完整数据。输出协议未声明结构时，describe_template 的 outputSchema 为空对象。

## 审批接续

Java 将当前待审表单、执行号、调用摘要和决定写入原任务的私有检查点。默认等待 5 分钟，可通过 `chatchat.runtime.coding.template-approval-window` 设置正时长，最多 15 分钟，并受任务截止时间限制。每个任务同时只展示一个待审表单。提交人必须有原任务权限，回答只能是该表单的一次批准或拒绝。

Broker 在收到 Java 返回的 202 和 `X-Workflow-Wait` 后，保持原始 MCP 调用，携带执行号续查。断线或 502、503、504 可在两分钟内重连。首次派发没有获得等待标识时不自动重试。恢复时 Java 重新检查授权目录、模板、目标和参数，原子领取审批并清除私有令牌后再执行。领取后发生中断且结果未知时，需要核对审计，不自动补发。API 与 Worker 应配套升级，建议空闲时先更新 Worker。无需新表。

## 正式对话与已交付快照

固定发布组内精确点名模板编号时，按授权目录中匹配的编号确定本次供应范围，保留发布组的原始必需数量。未点名时沿用发布组原有策略。已成功的固定发现仅能覆盖同类、由模板持有目标的通用发现，计划中明确列出的步骤仍须完成。

同任务下完整、参数无丢弃和未映射约束、大小不超过 1 MiB 的快照可供复用。Java 核对目录授权、执行器、模板、目标、有效参数摘要、文件哈希及记录数。没有显式目标时仅允许模板自带目标且授权目标唯一的情况。复用回执带 source=TASK_SNAPSHOT。业务范围仍需结合输入约束检查。此机制不跨任务复用，也不以任务完成推断外部业务数据已更新。

用户可在独立行用 `toolId=<已授权候选工具名>` 或 `assetId=<已授权资产编号>` 指明选择。只在对应目录的选择阶段使用，仍需校验成员身份。带数组的参数应在用户输入中包含完整 JSON 对象。Java 按字段核对结构，数组顺序、值和类型必须一致。对无指定输出结构、无绑定程序且全部输入为可复用快照的普通问答，OpenCode 可直接交付 Markdown。既有引用校验继续生效。

详见[正式对话和审批验收记录](template-workflow-acceptance-20261216.md)。

## 221 初版集成验证

2026-12-16 在 18100 使用真实 qwen3.8-27b。以下是监控中的任务 ID 前缀。

| 任务 | 结果 |
| --- | --- |
| temporal-native-c1913943 | 六个 MCP 工具完成调用。相同默认参数提交两次，Java 只执行一次，返回 300 行 |
| temporal-native-f45a6cbc | 一项任务取得两份独立的 API 数据，记录 300 行和 5 行，两条交付事件 |
| temporal-native-befae973 | 同一账号和 Agent 使用其他任务的执行号，get_dataset 被拒绝 |
| temporal-native-43d40a83 | SQL 只读统计模板触发 confirmation_required，未执行查询 |
| temporal-native-4b9a9968 | HTTP 目录、模板及参数发现 |
| temporal-native-bd130c22 | SSH 目录、模板及参数发现 |
| temporal-native-d3d6e815 | SQL 目录、模板及参数发现 |

另验证撤回的 Agent 提交返回 403。Java 定向测试及原插件回归共 22 项通过。Windows Node 测试 98 项通过、2 项跳过，Linux 容器定向测试 20 项通过。实际取数验收覆盖 API。未执行 SSH 命令和 HTTP 业务操作，未授权代批 SQL。已发布 Python 模板的环境均停用，本次未取得 Python 真实执行回执。旧契约仅做注册与匹配回归。正式对话分析桥接的交付统计使用定向测试验证，真实任务由原生编码任务入口提交。

本次部署仅限 221 测试环境。回滚时应在任务空闲后将 API 与两侧 Worker 配置一起恢复到测试前的 native1216q、align-cost1216q 版本，并确认任务和服务健康。
