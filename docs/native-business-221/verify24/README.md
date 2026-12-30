# 221 业务执行验证记录

2026-12-30 ｜ feat/native-business-221 ｜ 基线 ee25da2ee ｜ 仅限隔离验证

## 结论

保留修复后的 JAVA_DAG 为默认。现有证据能说明执行器继承修复了历史流程中的计划缺口，不能比较两种模式的业务准确性、成本或自主纠错。未向 18100 提交任务，未调用线上业务接口，未发起真实模型推理，未修改原助手或生产默认配置。

|检查|观测|证据|
|---|---|---|
|基线离线回归|169 + 19 + 67 = 255，全部通过|[基线](baseline2.txt)|
|本轮离线回归|171 + 19 + 68 = 258，无失败、错误或跳过|[本轮](run4.txt)|
|Java 计划结构|两种流程、两版规划器、两个样本共八个结构观测|[计划](plans.txt)|
|回执复用|三个匹配集分别 2、37、20 行。每组分别覆盖缺字段、未知 ID、跨样本、空集合、重复、参数变化、字节被改|[回执](snap.txt)|
|OpenCode 2.7.0|断网容器启动原生进程，创建 Session，关闭进程，同一 profile 重启后核对 Session ID|[原生会话](session.txt)|
|隔离 Symphony|同名 qwen3.8-27b，CUSTOM，qwen25 + allowToolText。模拟上游返回文本工具调用，验证标准工具名|[协议冒烟](protocol.txt)|

### 原始问题和正常对照

只读关联任务、执行记录及发布历史。原任务 58e0202a 为 v9，历史计划校验通过，规划增强记录 5 次、18,121 Token，工作流 FAILED_REQUIRED_EVIDENCE，返回记录数 0。ab9613d9 为 v83，规划增强 6 次、23,053 Token，工作流 COMPLETED，返回 59 行，但交付为 PARTIAL_RESULT_PRESENTED。以上是原始历史元数据，不能当作新一轮调用或全链路用量。

按历史 metadata.authoritativeWorkflowDag 重建必选节点，使用既有测试 registry 和固定 EXTERNAL 意图调用 AgentPlanner.assembleInterpretation。历史版取 3a117f6cd 的九个差异类放在本轮类路径前面，只比较规划阶段。解除编排组假设仅选中已发布发现工具，未让模型代选。

|场景|历史规划器|当前规划器|
|---|---|---|
|v9 固定|仅发现，仍通过校验|发现和执行，有 1→2 绑定|
|v83 固定|发现和执行，有 1→2 绑定|保留相同绑定|
|解除编排，两份样本|仅发现，仍通过校验|发现和执行，有 1→2 绑定|

初次模拟按发布步骤顺序并包含可选 web_search，旧版 v83 校验未通过。查阅任务持久化的实际 DAG，必选依赖顺序是 1→3→2。按该投影重建后旧版通过。未修改测试预期。v9 的模板选中仅更新了发现结果，历史计划没有可调度的执行步骤。当前规划器继承授权关系并保留参数绑定。这些观测不能证明网络调用成功。

### 取数及安全边界

两份历史记录各恢复 10 个候选。v9 无匹配回执，助手后来发布至 v11，执行上下文、模板及字段已变化，未借用 v11 数据。v83 原始 JSONL 三份内容校验 SHA-256 后脱敏，再用 TemplateInvocationBridge 和 TemplateWorkflowMcp.reuseSnapshot 校验模拟取数。参数与当时默认值相同，无法证明自主解析。金额、日期及标识已掩码，未复核收益口径或行情比较。

ReceiptProbe 仅检查参数证据与复用方法，使用内存替身模拟资产存取，未执行外层 call、权限服务、审批或交付。重复或无匹配的返回值为 false。TemplateWorkflowMcp.execute 在未复用时可继续 runtime.execute，审批恢复时也可直接走执行路径。ToolRuntimeService.executeThroughRuntimeKernel 还存在注册表调用路径。仅传入 workflowSnapshots 无法隔离真实业务访问。TemplateWorkflowDirectory.live 重新校验发布、资源及策略，原任务记录的 request.attributes 中没有可独立使用的 businessResources。不能用当前 v11 或伪造 ALLOW 恢复 v9 权限。

### 分流和预算

- AgentChatModeHandler 和 AgentToolPolicyResolver 区分授权目录和固定步骤，空步骤列表本身不构成可执行编排。显式启用工作流、固定依赖、审批、必选工具及受限工具范围保留 Java。只有服务端解析的 Native 候选可进入自主分支。
- AgentOrchestrationEngine 在分流和 Java 恢复时记录 businessExecutionRequested、businessExecutionSelected、businessExecutionReason。原配置 PUBLISHED_DAG 解析为 JAVA_DAG。配置 OPENCODE 不保证实际进入原生分支。
- 有限工具、步骤或金额仍由 Java 承接，原因 TOOL_BUDGET、STEP_BUDGET、COST_BUDGET。保留请求和 Token 限制，取父级截止时间、绝对截止及相对超时的最早值。NativeAnalysisBridge 对存在预算或仅有截止时间的自主请求走 submitBoundedAnalysis，恢复时复查预算契约。未验证实际耗尽及真实记账。
- 回滚使用 RUNTIME_BUSINESS_EXECUTION_MODE=JAVA_DAG 并重启隔离 API，新任务读取新配置。已有执行按原会话恢复，不迁移进行中的审批。未启用 OPENCODE 生产默认。

### 24 次正式实验

[逐次登记](slots.csv) 中 R 为原助手固定流程 6 次，A、B、C 分别为历史 Java、修复 Java、原生自主各 6 次，只有实验副本解除编排。每组各 3 个 v9 安全停止负例、3 个 v83 模拟取数位。全部 NOT_RUN，空白指标代表未测。两类样本分母独立，真实取数另行验证。

启动前需在隔离副本恢复历史发布和用户、租户、资源及策略授权，由 Java 实际校验。将业务传输层限定于脱敏回放，禁止出网到真实业务地址，覆盖批量、审批恢复及注册表路径。用无匹配负例证明整个任务停止且外发为零。仅模型出口允许统一隔离 Symphony 映射。C 需同时核对 OPENCODE_BUSINESS、原生 Session、无 Java 规划、工具发起来源、权限、预算及交付凭据。任何分流都须按实际路径登记。

### 复现

1. 在隔离源码副本运行 sh docs/native-business-221/offline.sh，需 JDK 17、Maven 离线依赖。指定 LOMBOK_JAR 为本地 Lombok 1.18.38 绝对路径，运行 sh docs/native-business-221/verify24/planner.sh。该脚本把本轮单独完成的历史类编译与结构探针串联，需要本地 Git 历史。
2. 可传两个受控脱敏文件的绝对路径，依次为负例、正例。文件含 question、catalog 数组（templateId、schema）和按模板 ID 索引的 receipts（parameters、rows）。客户记录、证书、密钥不随代码发布。
3. session.mjs 在 2.7.0 Worker 应用目录用 node --input-type=module 读取标准输入，禁网、临时可写 /tmp。gw24.mjs 在同版网关镜像 /app 运行，/io 对应隔离目录 isolated，运行 python3 relay24.py 仅返回本地模拟响应。已移除本轮临时网关容器。
