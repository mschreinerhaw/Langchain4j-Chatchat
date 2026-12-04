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

首次恢复时，现场的 `18100` 拒绝连接。安装脚本因缺少原 Native Worker 镜像停止，API 和 MCP 的配置镜像也无法在现有仓库拉取。现场 PostgreSQL 镜像 ID 与安装记录不一致，OpenSearch 就绪探针尚未通过。

## 从源码恢复运行

服务器从当前源码重新打包了 API、MCP、News 及两个 Web 前端。原基础 JDK 镜像拉取时 Docker 无法注册层，因此使用服务器 JDK 17.0.5 构建了 JVM 基础镜像。Compose 覆盖文件指定了其 Java 路径。

恢复后的 PostgreSQL 使用 18.6 和现场原数据目录。目录已通过既有符号链接迁移至 `/mnt/disk01`，启动前通过 `pg_controldata` 确认集群已干净关闭。Temporal 返回 `SERVING`，精确镜像的 OpenSearch 通过原有就绪探针。Native daemon 和 Worker 控制端使用当前仓库源码重建。启动初期使用了核对过清单的 Cline Standalone 产物，随后完成固定提交 `cbc7d1419a74464c622117a740fdfe87a5e0a7b2` 的全量源码编译，并在执行器空闲时切换到新 Worker 镜像。

工作站访问 `http://192.168.195.221:18100/index.html` 返回 HTTP 200。管理员登录、身份接口、资产空间及分析程序库列表均通过。MCP 就绪及前端资源服务返回 HTTP 200。部署到受限 daemon 的 Worker 镜像在只读、禁网环境下执行 SDK 0.1.0，DuckDB 定点求和得到合成样本的预期值 `44.50`。

预览 Worker 从资源服务源码和 Debian Chromium 构建。恢复缺失的 seccomp 文件路径时，验证了新路径上的 JSON 策略与发布归档一致。配置可写的 `HOME=/tmp` 后，保留 Chromium sandbox 的 PDF 生成检查通过。现场 15 个常驻服务均已启动。

部署记录及 Compose 覆盖在服务器 `/opt/analysis-sdk-source-20261204.Q6oLwp/source-deploy`。在原 `/opt/ros21/compose.json` 上依次叠加 `source-recovery.override.json` 和 `preview-seccomp.override.yaml` 可使用本次构建。OpenSearch 和 PostgreSQL 原有挂载路径继续使用，Redis、Silo 和 Temporal 保留原有数据。[运行镜像及容器证据](testing/evidence/analysis-sdk-20261204/source-runtime-recovery.json)

自动审批拦截了合成数据的真实 Cline 验收提交。真实模型复用、业务任务、Agent 并发以及改造前后的成本基准仍待验证。
