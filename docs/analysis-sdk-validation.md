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

## Compose 恢复验证

按 `/opt/ros21/compose.json` 和安装记录恢复的 Redis 已健康，鉴权探测返回 `PONG`。Silo 使用匹配安装记录的镜像和原数据挂载启动，就绪探测返回 HTTP 200，现有 `runtime-assets` 桶的版本控制已启用。

独立 Silo 容器用真实 S3 存储和 H2 索引验证了分析代码对象版本、发布后读取、停用拒绝、恢复后读取和跨用户拒绝。[Silo 验证日志](testing/evidence/analysis-sdk-20261204/compose-silo-verification.txt)

服务器 Maven 源码编译的 17 个模块全部成功。首次源文件打包漏掉了名为 `target` 的 Java 路由源码包，补齐后重新编译成功。该验证编译任务跳过了前端打包和全量测试。

现场的 `18100` 仍拒绝连接。安装脚本因缺少原 Native Worker 镜像停止，API 和 MCP 的配置镜像也无法在现有仓库拉取。当前 PostgreSQL 镜像 ID 与安装记录不一致，OpenSearch 就绪探针仍未通过。应用登录、四轮真实 Cline 复用、真实业务场景、16 路 Agent 并发，以及改造前后 Token、模型调用次数和任务耗时仍待验证。
