# Runtime OS ROS21 离线全量更新包

适用于已部署标准 Runtime OS Compose 的 Linux x86_64 主机。默认现场目录为 `/opt/ros21`。软件从本地源码和 Docker 构建，包含 OpenCode 2.5.1、Java 应用、MCP、报告渲染器、Python、Native Worker 和基础服务镜像。镜像清单和构建版本在 `manifest.json`。

脚本保留现场端口、挂载、模型路由、身份、证书、Silo 和数据目录。更新应用层及两个标准 Native 节点，复用它们的独立执行 daemon 与停止控制。已有开放模型在平台模型设置中可指定 OpenCode 引擎。OpenCode 的实际请求仍依赖现场配置的授权模型，MCP 仍依赖现场数据库和授权。现场独立模型网关和基础服务的镜像供离线恢复，更新时保持这些状态服务的现有版本和数据卷。

## 执行

准备有 Docker 和 Python 3.7.9 或更高版本的客户 Linux 主机。包内提供 Linux x86_64 Compose v2，供现场缺少插件时使用。全量复制本目录并确保有镜像和数据库备份空间。先暂停用户提交和定时调度，确认运维台无在途任务，保存现场快照。脚本在切换前还会检查任务账本、独立 daemon、既有镜像和数据库。

```sh
cd /path/to/runtime-os-ros21-update
sha256sum -c SHA256SUMS
sudo sh update.sh check --root /opt/ros21
sudo sh update.sh apply --root /opt/ros21
```

外置 PostgreSQL 容器使用 `--postgres-container <现场容器名>`。脚本使用标准数据库 `live_runtime_api`、`live_runtime_mcp` 和 `chatchat_news`。其他 Compose 拓扑应先按现场配置评估兼容，脚本会在遇到未知拓扑时停止。

OpenCode 使用已有的 Silo 签名传输链路。输入按版本下载，成果在停止和封存校验后上传，恢复数据按任务和执行代次隔离。系统计算目录按 Worker UUID 分开，无需配置 `workerStorage` 或独立磁盘配额。并发数由 Broker 和 Executor 的容量策略控制。

需要清理旧配置或补齐 Python 工具权限时，在同一个更新目录运行以下命令。

```sh
sudo python3 repair-opencode.py --check
sudo python3 repair-opencode.py
```

先暂停新任务并排空分析和 Studio。脚本备份配置、移除旧的 `workerStorage` 字段并迁移 `python_execute` 权限，随后恢复原先运行的服务。已有磁盘镜像、挂载和开机挂载配置保持原状。如果旧目录仍挂载在限额文件系统上，物理容量限制仍然存在。需在停机并备份后将数据迁移到普通系统目录，同步调整开机挂载和各服务绑定路径，核对数据和权限后再恢复服务。

## 验收与回滚

检查原网址的 Web 与 MCP 登录、桌面登录来源、报告预览与下载，以及有权限的 OpenCode 测试任务。登录后检查已有数据和历史会话。HTTPS 客户端沿用现场签发的证书及受信配置。

回滚目录由更新脚本输出，并含原配置、镜像 ID 与三个 PostgreSQL 的本地备份。确认在途任务已结束，再执行：

```sh
sudo sh update.sh rollback --root /opt/ros21 --backup /opt/ros21/.runtime-updates/<实际目录>
```

回滚恢复对应镜像和配置，保留兼容性新增数据库列和更新后的业务写入。数据库恢复如有必要由 DBA 使用备份单独执行。保留旧镜像标签直到验收结束。

## 镜像恢复

`runtime-os-app-images.tar` 提供应用和 Worker 镜像。`runtime-os-infra-images.tar` 提供 PostgreSQL、Redis、Silo、Temporal、OpenSearch 和隔离 Docker daemon 镜像。两组镜像均使用本包专用标签，防止覆盖现场标签。恢复基础服务时，先按 `manifest.json` 核对部署架构和镜像版本，再从包内标签恢复对应服务，沿用现场数据库备份和数据卷。

本次更新介质适用于已有标准站点。站点自己的模型密钥、CA 私钥、许可和业务备份仍由现场保管。客户环境验收需要用站点授权账号和模型实际提交一次任务。
