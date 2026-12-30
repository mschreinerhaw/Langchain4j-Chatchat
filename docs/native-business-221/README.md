# Runtime OS 默认 Java DAG 修复与自主业务执行验证

2026-12-30 · dev 基线 3a117f6cd · 改造起点 2c67996f1 · 隔离分支 feat/native-business-221

## 2026-12-30 本地工作流回归

本轮基于 0c0f8fcb2。以下 221 审计记录为前一版基线。本次未部署，未发送模型或业务请求。线上只读查询已有监控的工作流配置，不导出用户原文、参数值和接口结果。

近 30 天中，按历史模板查询工具命名筛到 744 条任务，按配置顺序、必选标志和依赖关系归并为 5 种结构。次数用于说明覆盖范围。每种结构仅模拟一次，统一使用匿名测试契约，不能当作 744 次真实执行，也没有逐条确认原失败原因。

|工作流结构|记录数|检查点|
|---|---:|---|
|单一固定模板查询|38|继承唯一授权执行器|
|执行器列在模板之前，另有可选步骤|570|按依赖绑定，避免重复查询|
|目录和执行器，两个可选模板|61|不自动调用可选工具|
|已配置执行器但没有显式依赖|52|保留模板参数来源|
|执行器依赖被替代的目录|23|将依赖指向唯一固定发布节点|

原版本在首批 8 项合成测试中有 5 项不符合预期，涉及混合检索、服务错配和多来源解析。新增用例把服务、工具名称、声明和顺序分开变化。复用发布编译器和原 DAG 校验，检查同服务、父工具关系、依赖和绑定路径。缺失授权、来源不唯一或多个来源争用单值执行器时停止组装。仅省略未选中的可选节点，仍校验所有显式依赖。旧式无服务标识的本地工具仍依赖已有角色和协议契约。

本地 Java 17、Maven 离线测试 18 类 255 项通过，含原 201 项、19 项新增模拟与 35 项既有校验器测试。见 local-results.txt。多服务测试验证计划和绑定关系，未验证真实多服务取数及业务结论。

### 如何重复验证

1. 在已缓存依赖的仓库根目录运行 sh docs/native-business-221/offline.sh。只需检查模拟时，用 Maven 离线运行 chatchat-agents 的 AgentPlannerDataRequestsTest。
2. 需要更新监控结构时，在授权只读库执行 workflow-shapes.sql。后缀只用于归类历史记录，不进入生产判断。按实际声明复核新结构，对缺失依赖或未知角色单独处理。
3. 将新结构命名后追加到 chatchat-agents/src/test/resources/published-workflow-shapes.csv。加号分隔工具，2>3 表示第 2 步依赖第 3 步。对新的角色组合单独声明预期，不能用实际输出反推通过条件。回放时不需要数据库、API 密钥或客户文件。

## 前一版 221 基线结论

默认 JAVA_DAG 采用修复后的取数编译与证据校验。OPENCODE 是隔离验证候选。按最终要求，221 仅查询历史记录、编译并运行离线测试。未发布助手、修改数据库、切换网关或重启服务。模型调用与线上业务请求均为零。没有执行三组各六次真实实验，不能用单测通过率代表实际自主执行成功率。

## 历史任务与首次分歧

两项任务使用 qwen3.8-27b，分析时限均为一小时，图文模式。请求的 __taskWorkflowDefinition 与创建时点对应的助手发布版本经 JSONB 对比完全一致。两项均启用顺序执行。history.sql 只输出脱敏结构。

|任务前缀|版本|流程与结果|
|---|---|---|
|58e0202a|v9|只配置必选模板查询。10 个候选选中 1 个，applied=true，未进入执行器，datasetCount=0，data_acquisition_failed，105 秒后部分成功。后续 v11 配置不代表原任务。|
|ab9613d9|v83|目录、模板查询和执行器形成依赖链，另含可选搜索。10 个候选选中 3 个，进入批量执行，evidence_sufficient。执行器在第 2 位，依赖第 3 位的查询。|

首次已证实的差异在发布工作流。v9 本身没有执行步骤。没有证据表明模型曾生成执行节点又被 Java 删除。两项历史任务不具备同条件 A/B 可比性。修复后，单一固定发布查询在明确要求取数且授权关系唯一时可继承执行器。多步固定工作流仍按显式依赖处理。

## 源码调用链

1. InteractionWorkflowCoordinator 将已有业务绑定交给受治理入口。AgentChatModeHandler 解析有效范围、工具策略和任务工作流。AgentToolPolicyResolver.withPublishedExecutors 根据发布声明、服务归属和数据库许可扩充可用工具，不会将执行器自动加入必选列表。
2. AgentOrchestrationEngine.executeAgent 处理身份、模型、时限、必选工具、续跑和待确认调用。AgentPlanner.assembleInterpretation 从配置、选择结果和依赖生成计划。PublishedDataAcquisitionPlanner.compile 能解析固定发布工具的唯一兼容执行器，原路径并非总会使用编译结果。
3. InterpretationPlanValidator 在执行器集合为空时跳过相应依赖检查。InterpretationPlanRuntime 根据 readyStepIds 调度。模板选择将 evaluation.output 写回当前 StepExecution，记录 selectedCount 和 applied，不追加节点。已有前置步骤完成后 final_answer 可以就绪。AnalysisCoverageCoordinator 事后检查证据，无法补回未调度的取数调用。因此原任务未到业务参数校验阶段。
4. C 在 planner.plan 之前经 InterpretationPlanEnhancementPort 的独立方法进入 NativeAnalysisBridge.autonomousBusiness。复用 NativeCodingTasks、工作区、原生会话、Skills 和进度机制。未限额任务沿用 reattachAnalysis，有限额任务重新提交相同任务标识以校验已有契约。没有新增 Agent 循环、固定工具顺序或修改 OpenCode 核心。
5. NativeTaskCapabilities 和 TemplateWorkflowDirectory 按已发布助手、角色、用户、模板绑定与版本生成权限快照。缺少授权目录或引擎不符时停止。NativeRuntimeMcpController 校验凭证和模型准入。TemplateWorkflowMcp 处理参数、审批、探索额度与幂等，仍交现有 ToolRuntimeService 执行。
6. NativeBusinessDelivery 仅接收桥接层观察到的 template.workflow.delivered 回执。检查执行标识、摘要、大小、引用和行数，按执行标识去重。未结算、部分交付、截断、缺少回执或非空数据无引用时拒绝交付。全空时只说明本次查询未返回记录。结构和引用校验不能证明每项业务分析结论正确。

## 修复与切换

仅通过部署变量 RUNTIME_BUSINESS_EXECUTION_MODE 切换。停收新任务、等待在途任务结束，修改隔离 API 环境并重启该进程。所有实例保持一致。关闭候选模式时撤销变量或设为 JAVA_DAG。无数据库迁移。旧缺陷路径只保留在历史提交中。

|配置|当前行为|
|---|---|
|JAVA_DAG 或未配置|默认启用修复。原有多步固定工作流仍使用 Java 调度。|
|PUBLISHED_DAG|旧配置兼容别名，解析到 JAVA_DAG。|
|OPENCODE|候选。须满足服务端授权、自主任务资格、原生引擎和能力条件。查看 orchestrationExecutionMode 是否为 OPENCODE_BUSINESS。固定编排留在 Java。|

1. AgentPlanner 识别 EXTERNAL 与旧版非空 required_data。对单一固定发布的模板发现节点，使用 PublishedDataAcquisitionPlanner 编译完整依赖和绑定。执行器必须在可用范围内，缺失或不唯一时阻止执行。复用原预算、审批、优化和校验。已选择了直接数据工具的混合计划仍允许独立数据路径。
2. TEMPLATE_INFO 表示只查询目录或 Schema。候选与组装后节点均限发现类，禁止进入业务执行。固定配置冲突时报错。后续原生分析不再次开放业务工具。该保护依赖上游正确表达意图。
3. InterpretationPlanOptimizer 在同一资产类型已有唯一固定权威时，避免为只有查询文本的冗余通用查询合成资产步骤。保留显式阶段与过滤条件。
4. InterpretationPlanRuntime 在最终节点执行前检查已选模板和执行器的回执。InterpretationAnalysisSession 复用 AnalysisEvidenceCoordinator 和 DataSupplyStatus，排除无关数据。已核实的零行可以完成交付。执行失败、暂无回执、参数错误、证据不完整均不得据此生成业务结论。后台可读取 failureStage、errorCode、errorMessage、dataSupply.failures 和 supplyMetrics。未调整前端。
5. AgentOrchestrationEngine 将模型调用次数与 Token 上限传给 NativeAnalysisBridge 和 NativeCodingTasks 的预算契约。受限任务恢复时复用 NativeSiloTaskService 的原契约检查。有限工具次数、步骤或金额等当前无法等价传递的场景保留 Java 治理。未修改 OpenCode 核心。

## 221 离线验证

运行 sh docs/native-business-221/offline.sh。需要 Java 17、Maven 离线缓存、语义迁移资源及 SPI 注册。221 共 17 类 201 项通过，失败、错误、跳过均为 0。原 12 类 129 项基础上增加 6 项，并纳入 5 类 66 项扩展回归。脱敏日志见 results.txt。测试使用模拟端口，未构建前端或发布镜像。

|环节|覆盖范围|
|---|---|
|历史异常结构|匿名重建单一必选查询，10 个候选中选第 5 个。参数 year 绑定到前一步的 period，检查执行器收到目标模板与值，调用顺序为一次发现、一次参数绑定、一次执行、一次证据检查。|
|最终回答|完整数据允许最终节点。不完整响应即使有记录也被拒绝。单独验证执行器未运行、错误、模板错配、正常空数据和参数缺口。|
|工作流与治理|固定依赖、缺失授权、只查模板、审批、预算、幂等、过期凭证、旧 Worker、截断与回执去重。扩展测试最初暴露额外资产查询，修复后保留原断言。|
|自主分支|模拟跳过 Java 规划，验证授权目录、工作区、文本与图文交付，以及 4 次模型调用与 20000 Token 上限传递。未实际运行 SDK、恢复断点或耗尽真实模型预算。|

历史助手未改写。测试以脱敏结构、模拟模型决策及工具响应验证 Java 路径，无法证明原任务现场成功率、真实业务结论、跨租户端到端隔离或网络故障恢复。

## 18 次对照方案（未执行）

|组别|机制|异常任务|正常任务|
|---|---|---|---|
|A|历史 dev 3a117f6cd|3|3|
|B|当前默认 JAVA_DAG|3|3|
|C|当前 OPENCODE|3|3|

任务为 58e0202a-2a6e-4871-a0a5-20cfc345ae0d 和 ab9613d9-72c0-4568-8a69-be8fe9212a04。须先重新取得真实调用授权并准备独立 API、MCP、任务库、执行器及只读业务副本。只对各组实验副本解除步骤编排并保持其余授权、Skills、Qwen3.8-27B、Symphony、业务快照、图文模式、时限与预算一致。原版固定流程另行验证，不计入 18 次。每次新建会话，核对实际分流，回落 Java 不计为自主成功。

逐次记录模板、参数校验、真实取数、补查与纠错、重复探索、模型与 MCP 次数、Token、耗时、授权审批、账本及引用完整性。按同一快照复核结论，分别统计完整成功、已验证空数据、缺参、拒绝与异常。保留每次失败。未完成真实验证前不依据离线通过率切换默认模式。
