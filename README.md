# LangChain4j ChatChat · Runtime OS

企业级 AI 工作空间与 Runtime OS（智能任务运行基础设施）。项目以 Spring Boot、LangChain4j、Vue、MCP 和原生 Coding Agent 为基础，连接企业数据、知识、工具和计算资源，支持智能对话、数据分析、业务洞察及辅助决策。

**模型决策、原生 Agent 执行、Runtime 治理、程序计算、用户判断。**

本 README 描述 main 分支的代码基线和目标架构，不代表全部能力已通过生产验收。研发约束以 [AGENTS.md](AGENTS.md) 为准，实际部署版本以发布清单、镜像及验收回执为准。

## 1. 产品能力

| 能力 | 说明 |
| --- | --- |
| 智能对话 | 普通与流式模型交互、多轮会话、知识问答、附件处理 |
| 数据分析 | 从授权业务资产和模板获取真实数据，通过原生 Agent 与 Python 完成计算、分析和报告生成 |
| 数据探索与工作空间 | 业务数据探索、用户文件、项目及成果管理 |
| SQL Studio / Python Studio | 代码辅助生成、编辑与校验；生成与实际执行遵循各自的授权和审查契约 |
| MCP 能力中心 | 数据资产、模板、工具发布、发现、执行、权限和审计 |
| Skills | 按需发现和加载分析方法、专业知识及配套程序 |
| 企业治理 | 租户、组织、角色、用户、数据权限、工具授权、审批及审计 |
| 多模型接入 | 模型配置、供应商协议适配、模型路由及实际用量观测 |
| 多终端 | Vue Web 工作空间、Windows 桌面客户端及第三方认证嵌入接口 |

Windows 客户端当前包含客户定制品牌配置，客户名称不代表项目通用品牌。客户端源码与打包入口见 [desktop-client](desktop-client/README.md)，第三方认证见 [external-auth](docs/external-auth.md)。桌面安装包签名、现场认证及完整交付验收须以对应版本的测试记录为准。

## 2. Runtime OS 架构

Runtime OS 是原生 Agent 的使用者与运行环境提供者，而不是重新实现 Agent 的推理、规划或工具循环。OpenCode 是后续重点建设的执行引擎，Cline 保留兼容和安全维护。

```mermaid
flowchart TD
    U["Web / Windows / 企业集成"] --> J["Java Runtime OS"]
    J --> R{"任务路由"}
    R -->|"普通问答"| M["模型交互"]
    R -->|"执行型任务"| N["Node / Native Broker / Executor"]
    N --> O["OpenCode 原生 Server"]
    N --> C["Cline 兼容引擎"]
    O --> P["模型驱动的取数规划"]
    P --> K["授权 Catalog 与插件执行契约"]
    K --> P
    P -->|"提交取数计划"| V["Java 权限、模板、参数及审批校验"]
    V --> T["现有 Workflow Plugin / MCP 工具"]
    T --> D["授权工作区 / 冻结数据快照"]
    D --> A["原生 Agent 分析与执行"]
    O --> A
    C --> A
    A --> S["Python Sandbox / 受控 OCI Shell"]
    S --> A
    A --> F["成果保全、归档与交付"]
    M --> U
    F --> U
    J -.-> B["PostgreSQL / OpenSearch / Redis / Temporal / Silo"]
    F --> B
    O -.-> G["受控模型代理 / 模型网关"]
    C -.-> G
    M -.-> G
```

图中取数规划表示业务数据分析的目标链路；附件、代码开发等不需要业务取数的任务直接使用相应授权工作区。既有明确配置的工作流仍按原有契约执行。

| 层次 | 职责 |
| --- | --- |
| Java Runtime OS | 身份与权限、任务路由、授权 Catalog、取数校验与执行、资源预算、任务状态、账本、快照、Session 归属及成果归档 |
| Node / Native Broker / Executor | 原生协议适配、Worker 生命周期、工作区交付、事件转发、隔离执行和资源回收 |
| OpenCode / Cline | 原生 Session、模型和工具循环、上下文管理、任务规划、文件操作、Skills、分析与代码修复 |
| Python Sandbox / OCI | 受控程序执行、数据计算、可视化及命令执行；权限和资源限制由平台控制 |
| MCP 与 Workflow Plugin | 资产及模板发布、协议契约、实际业务工具执行和回执 |
| 存储与调度基础设施 | 业务状态、检索索引、缓存、任务调度、文件与执行历史归档 |

普通问答优先直接调用模型，不因使用 Runtime OS 而强制创建 Coding Agent、文件或沙箱。自主分析不强制通过旧 DAG、额外 Reviewer 或二次总结模型；历史固定工作流及其兼容实现不因此失效。

## 3. 原生 Agent 接入

| 执行引擎 | 本分支代码基线 | 接入方式 |
| --- | --- | --- |
| OpenCode | 2.7.0 | 固定版本原生二进制，使用任务作用域内的原生 Server HTTP API、Session 和事件接口 |
| Cline | standalone v4.1.28；Node SDK 0.2.2 | 保留现有原生及 SDK 兼容路径 |

OpenCode 版本见 [原生 Session API 适配器](coding-agent-node/src/opencode-session-api.js)及 [Worker 构建脚本](scripts/build-native-opencode-worker.sh)。升级范围见 [2.7.0 源码审计](docs/audits/opencode-270-source.md)。Cline 版本见 [upstream-pin.json](cline-agent-server/upstream-pin.json) 和 [Node 依赖](coding-agent-node/package.json)。

平台通过受控模型代理提供模型访问，通过授权任务工作区提供数据和工具。不得以平台自建循环替代原生工具调用、上下文压缩和 Session 恢复。引擎能力开放以授权、隔离策略和对应验收证据为准，不以 API 存在作为生产可用证明。

## 4. Catalog 驱动的数据获取

业务数据分析的核心链路为：

**解释计划与取数计划 → Java 校验、执行和数据交付 → OpenCode 原生分析。**

```mermaid
flowchart TD
    Q["用户原话 / 解释计划"] --> E["复用资产关键词；缺失时补提取"]
    E --> P["OpenCode 选择资产、模板和参数"]
    C["授权 Catalog：协议、资产类型、工具关系、执行契约"] --> P
    P --> J["Java 确定性校验"]
    J -->|"参数缺失"| R["结构化缺口反馈"]
    R --> P
    J -->|"授权与审批通过"| W["现有 Workflow Plugin"]
    W --> T["原有工具执行与 invocation 回执"]
    T --> F["冻结数据快照"]
    F --> A["OpenCode / Python 实际计算与分析"]
```

### 插件体系

现有插件位于 [com.chatchat.agents.runtime.plan.template](chatchat-agents/src/main/java/com/chatchat/agents/runtime/plan/template)。

| 插件 | 用途 |
| --- | --- |
| `ApiTemplateWorkflowPlugin` | API 服务模板 |
| `SqlTemplateWorkflowPlugin` | SQL / 数据库模板 |
| `PythonTemplateWorkflowPlugin` | Python 程序模板 |
| `SshTemplateWorkflowPlugin` | SSH 执行模板 |
| `HttpTemplateWorkflowPlugin` | HTTP 请求模板 |
| `LegacyRoleOnlyTemplateWorkflowPlugin` | 历史角色契约兼容 |

现有插件注册及工具关系匹配依据发布者元数据，通过 `TemplateWorkflowPluginRegistry` 和 `TemplateWorkflowPlugin` 管理协议匹配、发现与执行关系、模板 ID 绑定等确定性约束。

新的规划方向是复用这些契约形成统一授权 Catalog，由 OpenCode 根据用户需求选择合法资产、模板和取数能力，而不是让 Java 自主探索数据。解释计划已提取的资产关键词直接复用，缺失时才补提取；完整名称及实例后缀不得丢失。

Java 负责资产归属、模板、参数 Schema、默认值、权限和审批校验，返回结构化缺口并通过原有工具执行。无法确定参数时由模型补充或询问用户。插件仍拥有固定的发现与执行契约；不得绕过工具和审批，也不另建取数执行器。

现有源码仍包含 `PublishedDataAcquisitionPlanner` 等确定性工作流编译逻辑。统一 Catalog 与 OpenCode 规划在各类资产上的实际覆盖率，应通过真实任务逐项验证，不应将目标架构描述为全部已经迁移。

## 5. 数据、执行与成果

- 原始业务数据留在授权工作区和不可变快照中，按实际契约使用 Parquet、JSONL、CSV 等格式；避免将全量数据默认注入提示词。模型通过原生文件工具和 Python 进行真实计算。
- 平台管理用户、租户、任务及文件归属，记录 invocation ID、执行回执和 SHA-256；业务数据源凭据不直接暴露给 Agent。
- Session 使用原生历史及接口接续，正式续问重新核验权限。Silo（S3 兼容对象存储）承担成果及恢复数据的持久化；Worker 本地存储不是正式成果的唯一副本。
- 交付支持文本、Markdown、PNG、HTML 及结构化文件，按任务和配置选择。报告模式包括 Markdown + PNG、HTML + PNG、HTML + JS；历史任务按其有效配置和归档版本展示。
- 合法原件通过归属、授权、路径及 SHA-256 校验后必须可访问。预览与原件分离，交互内容隔离运行；结构化结果供程序消费时校验接口契约。平台不认证模型业务结论。
- 正常完成、异常、取消和超时应统一收尾，保全合法成果、反馈实际状态并回收资源。60 分钟上限、阶段性交付、跨节点恢复及唯一最终答复属于重要验收约束，不能仅凭代码存在认定已经通过。

监控使用实际模型请求和供应商用量、工具与命令回执、原生事件、证据及归档状态。没有用量回执时不得将字符或字节数冒充 Token。

## 6. 项目结构

| 模块 / 目录 | 职责 |
| --- | --- |
| `chatchat-api` | 主应用、REST/WebSocket、Vue Web 前端及业务交互入口 |
| `chatchat-agents` | Runtime 控制面、任务和模板契约、取数、原生分析桥接及执行治理 |
| `chatchat-chat` | 对话、会话、交互及任务管理 |
| `chatchat-enterprise` / `chatchat-license` | 企业权限、身份、组织及 License |
| `chatchat-mcp-server` / `chatchat-mcp-grpc` | 独立 MCP 服务及内部 gRPC 接口 |
| `chatchat-runtime-mcp` / `chatchat-tools` | 工具注册、路由及内置能力 |
| `chatchat-runtime-skill` | Skills 管理与提供 |
| `chatchat-runtime-temporal` | 持久化工作流及调度集成 |
| `chatchat-runtime-news` / `chatchat-runtime-market` | 新闻、检索及市场数据能力；Market 为 MCP 内部模块 |
| `chatchat-knowledge-base` | 知识库、文档处理及检索 |
| `chatchat-integration` | 模型及外部系统集成 |
| `chatchat-common` / `chatchat-platform-spring` | 公共契约和 Spring 基础设施 |
| `chatchat-data-migration` / `deployment-ops` | 数据迁移及部署运维 |
| `cline-agent-server` | 历史命名保留；包含 Native Broker/Executor、OpenCode Worker、Cline 及交付恢复代码 |
| `coding-agent-node` | Node 执行适配、原生 API、Skills 与监控 |
| `cline-python-runtime` | Python 执行环境 |
| `llm-compatibility-gateway` | 独立模型兼容网关 |
| `frontend-resource-hub` | 前端资源及报告预览相关服务 |
| `desktop-client` | Windows 业务工作空间客户端 |
| `iframe-business-verifier` | iframe 业务对接验证 |
| `chatchat-e2e-tests` / `scripts` | 回归测试、验收、构建与发布工具 |
| `deploy` / `database` | 容器部署、基础设施配置和数据库脚本 |

## 7. 技术与部署基线

- Java 17、Spring Boot 3.5.3、LangChain4j 1.20.0（以 [pom.xml](pom.xml) 为准）。
- Vue 3 / Vite 前端，Node.js 执行适配及 Electron Windows 客户端。
- 生产 Compose 提供 PostgreSQL、OpenSearch、Redis、Temporal、Silo，以及 API、MCP、News 和相关执行/预览服务。实际拓扑按部署配置和启用能力确定。
- 支持私有化模型服务及供应商接入；独立 [LLM Compatibility Gateway](llm-compatibility-gateway/README.md) 提供 OpenAI Compatible HTTPS、模型别名及协议适配。
- 业务入口通过 TLS 网关暴露，原生执行控制、模型代理、内部 MCP 及存储接口不直接面向公网。

默认开发服务端口（可配置）：

| 服务 | 端口 / 路径 |
| --- | --- |
| API / Web | 8080 |
| MCP Server | 8090，`/mcp` |
| News Runtime | 8091，内部服务 |

完整部署以 [production/compose.yaml](deploy/docker/production/compose.yaml) 和现场配置为准。开发端口不是生产地址。

## 8. 构建与运行

### 源码开发

需要 Git、JDK 17、Maven 3.8+、Node.js 与 npm；容器构建需要 Linux containers、Docker Compose v2 和 Python 3.10+。Node 版本按各子模块的 package.json 和 Dockerfile 选择。

```bash
mvn clean package -DskipTests
mvn -pl chatchat-agents -am test
mvn -pl chatchat-e2e-tests -am test
```

Windows 本地开发可使用：

```powershell
.\run-chat-api-mcp.ps1
.\run-chat-api-mcp.ps1 -Action status
```

本地启动脚本主要管理 Java 服务；原生 Worker、模型、存储及其他能力依赖须按相应部署契约准备。

### 容器构建与离线部署

```powershell
.\build-docker.ps1 -Tag RELEASE_TAG -RunTests
```

或：

```bash
python3 scripts/build-docker-release.py --tag RELEASE_TAG
```

上述入口用于现有离线构建流程，不能假定其自动包含最新 OpenCode Worker、所有部署覆盖配置及验收结果。原生镜像按锁定版本和对应构建脚本核对，正式发布前应核对完整镜像清单。

- [源码构建与离线部署](deploy/docker/LOCAL-BUILD.zh-CN.md)
- [统一部署与现场验收](deploy/docker/RUNTIME-DEPLOYMENT.zh-CN.md)
- [生产容器部署](deploy/docker/production/README.md)
- [OpenCode 原生 Worker 构建](scripts/build-native-opencode-worker.sh)

新装与既有环境接入必须区分。既有环境先完成备份、任务排空和数据迁移检查，禁止使用空库初始化覆盖现有业务数据。模型 Key、内部认证、数据库密码、Silo 凭据、证书与 License 由现场配置或秘密文件提供，不进入 Git。

### Windows 客户端

客户端复用 Vue 工作空间，通过 HTTPS 调用 Java 服务；登录支持现场配置的认证来源、验证码及外部身份 AccessKey，使用本地 SQLite 保存必要配置。

```powershell
cd chatchat-api/web-app
npm.cmd ci
cd ../../desktop-client
npm.cmd ci
npm.cmd test
npm.cmd run package:win
```

安装包位于 `desktop-client/release/`。详见 [桌面客户端构建、证书及部署说明](desktop-client/README.md)。

## 9. 测试与发布

研发及生产发布必须遵循 [AGENTS.md](AGENTS.md)。原生能力变更须使用相同输入、模型、原生版本、快照、权限及预算开展对照实验。独立判分仅用于研发，不阻断合法业务成果交付。

分析执行效率专项生产发布前在 Linux 执行：

```bash
python scripts/run-runtime-analysis-regression.py <证据清单> --base <当前生产提交>
```

该入口执行业务硬编码检查、原生执行回归、Java 平台及权限相关回归和真实证据校验。其他重大变更同时满足适用的专项 P0 门禁。

源码合入、构建成功、接口可访问、模拟测试通过均不等于生产验收通过。真实验收应覆盖适用的模型请求、工具执行、成果下载哈希、授权、故障收尾、Session 恢复及资源回收。正式发布仍需获得授权，并记录镜像、提交、配置、验收证据和回滚入口。

## 10. 设计与工程资料

| 文档 | 用途 |
| --- | --- |
| [AGENTS.md](AGENTS.md) | 当前核心架构与研发红线 |
| [模型分析主权](docs/runtime-model-sovereignty.md) | Runtime 与模型的职责原则 |
| [Single Brain + Data Workspace](docs/runtime-single-brain-data-workspace.md) | 单一分析决策主体及数据工作区设计背景 |
| [模板工作流插件](docs/architecture/template-workflow-plugins.md) | 现有插件契约与固定工作流兼容机制 |
| [OpenCode 2.4.5 原生能力审计](docs/opencode-v245-native-capability-audit.md) | 历史原生对照方法与能力矩阵，不作为 2.7.0 全量验收结论 |
| [OpenCode P0 交付记录](docs/p0-opencode-delivery-20261210.md) | 交付异常复盘、原件保全与阶段验收 |
| [报告输出模式](docs/runtime-report-output-modes-20261209.md) | 报告配置及历史验证 |
| [最低模型与硬件要求](MINIMUM_MODEL_HARDWARE_REQUIREMENTS.md) | 模型部署参考，按实际任务基准复核 |

历史 DAG 审核、自动修复、答案评审及旧 Cline 专项文档保留在 docs 中，用于对应版本、显式工作流或兼容路径的追溯，不作为当前 OpenCode 自主分析架构的默认执行规范。
