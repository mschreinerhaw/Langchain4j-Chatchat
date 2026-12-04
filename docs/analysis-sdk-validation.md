# 分析 SDK 验证记录

验收日期为 2026-12-04。服务器为 `192.168.195.221:5221`。源码构建和依赖下载使用 `http://192.168.195.225:18118`。构建及测试记录保存在服务器 `/opt/analysis-sdk-source-20261204.Q6oLwp`。

| 验证项 | 结果 |
| --- | --- |
| Python Runtime 源码镜像 | `chatchat-python-runtime:analysis-sdk-20261204-q6olwp-locked`，镜像 ID `sha256:e352944ddc87deb473a0d14cf174dd30584b229e007579690d3d4543efb4e08b`。完整运行时依赖使用代理下载并校验 SHA-256，再从本地 wheelhouse 构建。镜像通过依赖和中文字体检查。 |
| SDK 容器测试 | 3 项通过，覆盖 JSONL、Parquet、CSV、JSON、Arrow IPC、Decimal、数据覆盖状态、完整性核验，以及符合交付目录的确定性 Markdown 和 HTML |
| 隔离并发 | 16 个独立容器全部通过，每个限制为 1 CPU、256 MB、128 PID，使用非 root、禁网及只读根文件系统。总墙钟时间 8.266 秒 |
| Java 定向回归 | 本地及服务器各 14 项通过，覆盖 Native 交接、Studio 复用、版本回退和租户及用户隔离。服务器使用现场基线发布包作为依赖，重新编译了当前 API 改动。程序库测试使用 H2 与模拟资产存储。 |
| Cline Skill 与分析工具回归 | 12 项通过，依赖完整 Standalone 的 1 项跳过 |
| Hamilton | 独立镜像内 3 次执行通过 |

完整 Maven 测试入口在编译既有 `chatchat-agents` 测试时遇到缺失的 `AgentAnswerReview`、`AnswerQualityEvaluator` 等符号。Java 定向结果使用编译后的当前模块及 JUnit Launcher 执行。Python 和并发对照样本为合成数据。原始测试摘要位于 [evidence](testing/evidence/analysis-sdk-20261204/)。

现场的 `18100` 拒绝连接，Docker 缺少现有应用拓扑引用的 API、MCP、Native Worker 和 Silo 等运行镜像。未验证的项目包括应用登录、MinIO 实链路、四轮真实 Cline 复用、真实业务场景、16 路 Agent 并发以及改造前后 Token、模型调用次数和任务耗时。没有填写未测量的节省比例。
