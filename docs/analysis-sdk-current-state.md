# 分析 SDK 仓库审查

基线为 `7add92d08`。以下路径以仓库为根。

| 环节 | 实际实现 |
| --- | --- |
| 第三阶段入口 | `chatchat-api` 的 `CodingAnalysisService` 交给 `NativeAnalysisBridge`。Bridge 通过 `NativeCodingTasks` 提交 DATA_ANALYSIS，直接分析支持已有任务重连。 |
| 输入与授权 | `NativeAnalysisBridge` 生成 JSONL、上下文及 `native-data-supply-inventory.v1`。`UserAssetService` 绑定租户、用户、配额、摘要和对象版本，`SiloAssetBlobStore` 使用 MinIO。`s3-task-transport.mjs` 在 Executor 侧检查输入绑定。 |
| 执行 | Native Cline 在 `cline-agent-server` 的受限 Worker 内通过 Shell 调用 Python。Python Studio 同时有单独的 Managed Python 路径。两个入口共享科学计算基础镜像的依赖锁。 |
| Skills | `native-capability-files.mjs` 将授权 Skills 写入任务项目并提供发现索引。Cline 只加载所选 Skill 内容。`coding-agent-node/skills/python-data-analysis` 和 `data-acquisition` 已覆盖分析与输入核验。 |
| 产物 | Native 交付规则使用 REPORT 或 REPORT 加 RESULT。`node-validation.py` 校验结果 Schema 和 HTML 附件引用。保留既有归档与交付格式。 |
| 复用 | `PythonCodeReuseService` 支持精确版本、SHA-256 固定的 Studio 代码来源、显式执行授权及历史分析回收。Native 分析缺少面向任务投递的分析代码检索和发布闭环。 |
| 恢复与统计 | Native 任务保留工作流、任务及运行身份，并记录工具、模型和归档事件。Studio 同样保留执行反馈、代码版本及 usage。缺少统一的复用率与可比较的四轮真实业务基准。 |
