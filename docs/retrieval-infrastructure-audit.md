# 检索基础设施首批整改审计

实施版本为 `3dd863f77`。审计以当前分支 Java 生产源码、模型目录、检索入口、配置文件和验证环境运行状态为依据。

## 调用分类

| 分类 | 实际入口和路径 | 运行责任 |
| --- | --- | --- |
| Embedding | API 内的 MCP 工具语义索引、领域 Skill 索引、Python 模板索引 → `OpenSearchEmbeddingClient` | Java 非生成式基础设施 |
| Embedding | MCP Server 的模板和资产索引 → `OpenSearchMcpSearchService` → `McpEmbeddingClient` | Java 非生成式基础设施 |
| Embedding | News 每日索引写入、新闻检索 → `OpenSearchNewsDocumentStore` → `NewsEmbeddingClient` | News Runtime 独立配置和部署 |
| BM25、KNN、融合 | OpenSearch 负责召回，调用端合并候选。知识文档与 MCP 的 Lucene 路径继续提供本地词法能力 | 确定性检索 |
| 文档证据排序 | 文档证据及联邦候选 → `EvidenceReranker`，Lucene 文本块 → `ChunkReranker` | 本地确定性评分 |
| 专用 Rerank | 生产源码当前没有可定位的专用 HTTP Rerank 客户端或 BGE Adapter。原工作流中的阶段名称已与实际算法对齐 | 专用 Rerank 运行态尚无验收数据 |
| 生成式检索 | 原 `ModelQueryRefinementConfiguration` 在 Java 中调用生成模型改写检索词，已删除其实现及挂载点。Spring 默认检索装配采用确定性查询处理 | 生成式检索改写入口收敛 |
| 生成式业务调用 | 规划、审查、答案等剩余站点使用既有架构断言扫描，参见独立的 Java 调用清单 | 整体 Cline 唯一入口迁移仍有待完成的调用点 |

调用清单见 [Java 生成式调用审计](runtime-os-java-generation-inventory.tsv)。本批删除了其中的 Java 检索改写实现。MCP 资产资料里的 `llm_rerank` 是路由建议字段，源码未发现该字段连接到专用排序服务。其业务决策迁移属于剩余的 Cline 工作。

## 已实现的检索约束

- API、MCP 与 News 共用 Embedding 响应解码。多条响应按显式位置还原顺序。重复、缺失、越界、非整数位置、错误维度、非有限浮点值均整批拒收。单条调用兼容合法的无索引响应。
- MCP 固定索引、News 每日索引和 Python 模板索引以端点、模型和维度的摘要标记向量空间。旧索引缺少标记或模型不同的情况下仅使用词法路径。领域 Skill 和 API 的 MCP 工具索引沿用已有物理索引版本规则，向量计算和索引选择使用同一配置快照。
- API 与 MCP 的配置对象在本地数据库事务提交后一次切换，校验失败沿用上一对象。MCP 跨服务发布仍沿用 RPC 在先的流程，API 提交异常或 RPC 响应丢失时的分布式一致性尚未覆盖。News 沿用独立部署配置。
- Python 模板向量查询在 KNN 内限制租户和发布状态，输出前从数据库批量核验候选并读取当前模板信息。领域 Skill 返回 ID 与调用侧授权清单取交集。知识文档的 document-first 结果组装会再次核验权威源。
- 已知生成式或专用 Rerank 协议路径无法作为 Embedding HTTP 端点。端点类型校验依赖可识别的 URL 和实际响应合同。单凭自定义路径无法确认服务端模型身份。

## 验证环境基线

验证服务器 18100 当前 API 镜像为 `validation-18100-live/api:plan-alias-56c34edaaf42`。MCP 和 News 为 `validation-18100-rebuild` 下的 `c1b058524` 镜像。HTTP 根路径检查返回 200。API 发布表有 17 条启用的生成式模型和 1 条启用的 Embedding 模型。MCP 本地已发布目录有 1 条启用 Embedding 配置，维度 2560。News 日志记录 `vectorizationEnabled=false`。这些数据反映线上配置和启动状态，模型调用健康需单独验证。


## 专项测试

本地 Maven 三组专项共 83 项全部通过。57 项回归覆盖响应校验、News 同维度换模型、模型目录、索引架构、授权文档、工具和 Skill 检索。25 项补充回归覆盖授权作用域、Lucene、引擎兼容和 Python 模板发布生命周期。另有 1 项通过模拟 OpenSearch 返回越租户及撤销候选，验证 KNN 租户过滤和返回前回表核验。

Java AST 守门检测到 52 个待审查位置，共 58 处语法匹配。该计数包含模型调用相关的静态匹配项，不能当作生产调用量。本批新增的已知生成式 URL 拒绝检查按精确方法归类为配置逻辑，方法中的模型调用仍会被守门扫描。

使用验证环境管理员登录和已授权模型目录读取均返回 HTTP 200。目录返回 `chat` 和 `embedding` 类型。


## 服务器构建与验证

服务器由基线源码与提交差异重建候选源码，校验源码压缩包摘要及删除清单，使用指定代理配置完成构建。服务器 Maven 的 57 项专项测试通过。API、MCP、News 三个候选镜像分别以隔离容器启动，健康检查均为 HTTP 200。API 管理员登录及会话资料读取通过。测试结束后容器由现有冒烟脚本清理。

服务器用候选版 Embedding 客户端向目录已发布的真实服务发送一条合成文本，配置维度和返回维度均为 2560，单次测量耗时 1805 毫秒。本次测量覆盖请求连通和向量维度校验。现有 18100 服务在测试结束后返回 HTTP 200，候选镜像尚未切换至 18100。

镜像摘要、候选源码提交、测试数量和模型探测记录见 [服务器证据](retrieval-infrastructure-validation.json)。

## 剩余验收范围

固定和历史索引的后台重建、别名切换及回滚需要独立工作流。专用 Rerank 的配置、授权输入隔离、降级及真实服务验收仍待实施。行业语料质量 Benchmark、效果及成本前后对比、模型管理页面、正式 Cline 业务报告和全局零 Java 生成式业务调用尚待验收。
