# Runtime OS 自主业务执行专项审计与离线验证

2026-12-30 · dev 基线 3a117f6cd · 隔离分支 feat/native-business-221

## 结论

保留 JAVA_DAG 为默认模式。OPENCODE 是隔离验证候选。按最终要求，221 仅查询历史记录、编译并运行离线测试。未发布助手、修改数据库、切换网关或重启服务。模型调用与线上业务请求均为零。没有执行三组各六次真实实验，不能用单测通过率代表实际自主执行成功率。

## 历史任务与首次分歧

两项任务使用 qwen3.8-27b，分析时限均为一小时，图文模式。请求的 __taskWorkflowDefinition 与创建时点对应的助手发布版本经 JSONB 对比完全一致。两项均启用顺序执行。history.sql 只输出脱敏结构。

|任务前缀|版本|流程与结果|
|---|---|---|
|58e0202a|v9|只配置必选模板查询。10 个候选选中 1 个，applied=true，未进入执行器，datasetCount=0，data_acquisition_failed，105 秒后部分成功。后续 v11 配置不代表原任务。|
|ab9613d9|v83|目录、模板查询和执行器形成依赖链，另含可选搜索。10 个候选选中 3 个，进入批量执行，evidence_sufficient。执行器在第 2 位，依赖第 3 位的查询。|

首次已证实的差异在发布工作流。v9 本身没有执行步骤。没有证据表明模型曾生成执行节点又被 Java 删除。两项历史任务不具备同条件 A/B 可比性。保留原固定流程时 v9 仍然只查询。若目标是取数，需另建自主副本或由流程维护者明确配置执行步骤。

## 源码调用链

1. InteractionWorkflowCoordinator 将已有业务绑定交给受治理入口。AgentChatModeHandler 解析有效范围、工具策略和任务工作流。AgentToolPolicyResolver.withPublishedExecutors 根据发布声明、服务归属和数据库许可扩充可用工具，不会将执行器自动加入必选列表。
2. AgentOrchestrationEngine.executeAgent 处理身份、模型、时限、必选工具、续跑和待确认调用。AgentPlanner.assembleInterpretation 从配置、选择结果和依赖生成计划。PublishedDataAcquisitionPlanner.compile 能解析固定发布工具的唯一兼容执行器，原路径并非总会使用编译结果。
3. InterpretationPlanValidator 在执行器集合为空时跳过相应依赖检查。InterpretationPlanRuntime 根据 readyStepIds 调度。模板选择将 evaluation.output 写回当前 StepExecution，记录 selectedCount 和 applied，不追加节点。已有前置步骤完成后 final_answer 可以就绪。AnalysisCoverageCoordinator 事后检查证据，无法补回未调度的取数调用。因此原任务未到业务参数校验阶段。
4. C 在 planner.plan 之前经 InterpretationPlanEnhancementPort 的独立方法进入 NativeAnalysisBridge.autonomousBusiness。复用 NativeCodingTasks、工作区、原生会话、Skills 和进度机制。已有任务尝试 reattachAnalysis。没有新增 Agent 循环、固定工具顺序或修改 OpenCode 核心。
5. NativeTaskCapabilities 和 TemplateWorkflowDirectory 按已发布助手、角色、用户、模板绑定与版本生成权限快照。缺少授权目录或引擎不符时停止。NativeRuntimeMcpController 校验凭证和模型准入。TemplateWorkflowMcp 处理参数、审批、探索额度与幂等，仍交现有 ToolRuntimeService 执行。
6. NativeBusinessDelivery 仅接收桥接层观察到的 template.workflow.delivered 回执。检查执行标识、摘要、大小、引用和行数，按执行标识去重。未结算、部分交付、截断、缺少回执或非空数据无引用时拒绝交付。全空时只说明本次查询未返回记录。结构和引用校验不能证明每项业务分析结论正确。

## 配置和回滚

隔离 API 启动前设置 RUNTIME_BUSINESS_EXECUTION_MODE。请求参数没有模式开关。变更时应等待在途任务结束，保持各实例配置一致。

|取值|行为|
|---|---|
|JAVA_DAG|默认，沿用原 Java 规划与调度。|
|PUBLISHED_DAG|非固定编排、存在明确 required_data 且只选择一个发现工具时，复用发布编译器识别唯一授权的两节点链。仍经过原优化与校验。无法确定时保留原选择。|
|OPENCODE|统一 Coding 启用、有效模型可用且有授权目录时，符合条件的业务任务进入原生会话。固定工作流、显式工具范围、已有必选步骤及待确认调用等沿用 Java。|

Native 分析契约尚未等价承接所有父级预算。检测到有限工具、步数、金额、Token 或模型次数等限制时保留 Java 路径。确认实际分组须检查 orchestrationExecutionMode=OPENCODE_BUSINESS。撤销变量或设为 JAVA_DAG，重启隔离进程即可关闭候选模式。若需连同排序修正一起回滚，恢复原 dev 构建，无数据库迁移。

## 221 离线验证

Java 17、Maven 离线定向测试 12 类共 129 项，全部通过，无失败、错误或跳过。构建耗时 2 分 56 秒。规划与交付 44 项、聊天策略 19 项、API 和 Native 66 项。results.txt 为脱敏日志摘要。最终交付断言和中文提示复跑 5 项，不重复计数。未构建前端或部署镜像。

|范围|已验证|未验证|
|---|---|---|
|A|历史配置一致性、固定工作流结构与分流、计划依赖和续跑|重新执行业务任务|
|B|获准执行器继承、权限缺失不扩权|业务参数与真实取数|
|C|模拟端口跳过 Java 规划、零初始数据集启动、文本与图文、授权目录拒绝、事件去重、回执校验和模拟重新挂接|真实 SDK 会话、Todo、自主补查和纠错、业务准确性及报告质量|

AgentToolPolicyResolverTest 在原 dev 的 16 项中有 1 项失败，配置推荐上限 2 却返回 4。修正仅限制本地相关性推荐，保留完整可见和必选工具。历史配置测试使用匿名结构，副本解除步骤后单独检查自主资格。没有复制客户问题、密钥和原始数据。MCP、预算和审批测试覆盖凭证过期、旧 Worker、作用域、幂等键、一次性审批、传输异常和截断。未验证实际故障恢复或跨租户端到端隔离。

在仓库中运行 sh docs/native-business-221/offline.sh。需要 Java 17、Maven 离线缓存、数据库语义迁移资源和 SPI 注册文件。测试使用模拟端口，不调用真实模型及线上业务。

后续如重新授权真实实验，需独立 API、MCP、任务存储、执行器及只读业务数据副本。先校验授权和历史版本，再仅对副本移除助手步骤和请求级编排。按任务比较 A/B/C，固定模型、网关、数据快照、Skills 和预算，每轮新建 Session，记录实际路径、工具账本、参数校验、回执、模型用量、耗时和结论复核结果。
