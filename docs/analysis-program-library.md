# 分析程序库

接口沿用 Python Studio 的 `/api/v1/data-science/python/code-reuse` 及 Data Science 工作区授权。PostgreSQL 的既有执行证据存储保留按当前租户与用户划分的索引。代码通过 `UserAssetService` 存入现有 Silo/MinIO，下载使用对象版本及摘要核验。

1. 在 Studio 完成一次分析程序的执行。使用 `POST /{requestId}/program-candidate` 提交已审查的代码。请求提供 `operationId`、`codeSha256`、`sourceReviewed` 和 `metadata`。审查源码需确认其中没有真实客户数据、凭据或任务敏感信息。服务会核对同一源码摘要的成功执行记录。
2. 用 `GET /programs?status=CANDIDATE` 发现候选程序，用 `GET /programs/{analysisId}@{version}/project` 检查已绑定源码。元数据记录业务领域、关键词、依赖数据集及字段、参数、输出和 SDK 版本。索引查询支持 `query`、`domain`、`dataset`、`field`、`parameter`、`output`、`sdkVersion`。
3. 用 `POST /programs/{analysisId}@{version}/status` 提供 `expected`、`status` 和项目 `sha256` 完成状态变更。允许候选发布、发布停用、停用恢复。修改源码需填写新版本，`parentVersion` 关联已有版本。回退时重新选择所需的历史发布版本。
4. 通过既有 `prepare` 接口提交项目清单里的文件引用。每项使用 `kind=PUBLISHED_PROGRAM`、`id=analysisId@version`、`version=1`、`path` 和每文件 `sha256`。选择元数据中的 `entryPath`，正常确认执行快照。系统只读取选中的程序，执行授权前再次检查发布状态和文件摘要。

程序库目前服务于有显式版本选择的 Studio 复用。Native Cline 已有 SDK 和 Skills，可使用任务既有授权输入。Native 任务自动发现、下载、提交候选和原样执行的闭环需要进一步接入其专属 Runtime MCP 协议。现有成功执行回执用于候选来源核验，专业口径与跨版本回归结果仍需在真实验收中核实。
