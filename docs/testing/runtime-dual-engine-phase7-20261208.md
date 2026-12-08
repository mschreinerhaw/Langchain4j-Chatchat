# Runtime OS 双引擎第七阶段发布验收

2026-12-08。候选分支 `work/runtime-p0-efficiency-20261207` 已推送。初始候选提交为 `41ff05c487fb4afd8ddff2043043c84815c65f20`。阶段工作继续沿用原隔离候选平台及留存证据。

## 网关异常后的实际交付

从真实浏览器提交 OpenCode 任务 `native-b1150430815f49aa66b21e0dbf8e4a4deee127b750e431cda08705853bbaf240`。原生 Session 为 `ses_1db02f5f6d90b86429a7b22963e6cb79`，Worker 为 `f332ebb6-e949-479f-8e07-0cdb492cfb9d`。模型完成源文件编写并启动受控 Python 后，确认两份文件存在，再停止隔离候选模型中转。供应商链路记录 3 次 HTTP 200 成功和 11 次 `UPSTREAM_DNS_FAILURE`。异常请求无上游 HTTP 状态。平台记录受控 Python 已完成、原 Worker 停止、分配封锁，最终状态为 `FAILED / EXECUTION_FAILED`，交付状态为 `PARTIALLY_ARCHIVED`。候选中转已恢复。

| Web 下载文件 | 字节数 | 故障前及下载 SHA-256 |
| --- | ---: | --- |
| `gateway_task.py` | 2090 | `b8a57d12b8b0af38310b8bb87be8fd89623b747cc7e45f8b488d4e68eb69f6c5` |
| `gateway_partial.json` | 410 | `f0896a770cb46ad636f0815dc8bd76fa34bbf1cba55bf9f0b1c8d223ad61f3ac` |

供应商、停机与归档证据存入候选 `/mnt/disk01/ros5/proof/`，文件名包括 `phase7-gateway-provider-receipts.json`、`phase7-gateway-fault.json` 和 `ros7-gateway-delivery.json`。

## Compose 重建与回滚演练

生产容器引用的三个历史覆盖文件未找到。根据正在运行的 13 项服务重建 Compose。私有清单、环境覆盖、网络、固定镜像及卷引用保存在服务器 `/mnt/disk01/runtime-os-phase7-restore-20261208-164022`。比较了展开后的环境值、镜像及挂载计数，保留启动参数、健康检查、重启策略、端口与容器限制。底层挂载和权限以运行快照为准。旧覆盖文件的原始文本及未运行的一次性初始化依赖无法由容器反推。

在内部网络中使用候选 PostgreSQL 导出和候选 Silo 文件副本，启动了固定的生产 API、MCP、Gateway 和 PostgreSQL 镜像及候选 Silo。API、MCP Web 入口返回 HTTP 200，PostgreSQL 健康。通过演练 Gateway 登录实际生产 API 镜像后，重新预览下载 Cline 历史任务 `native-d5e0af2ee30fa2a399966a47320bc5c633e6b4d7c7a5c7daa4d0a85ed07cec38` 的 Python、JSON、PNG，哈希与原存档一致。演练使用候选数据副本。生产业务卷仍在原服务。

固定的生产 Native Node 与 Executor 也已在回滚演练中启动。通过浏览器认证后调用平台正式任务入口提交 Cline 问答 `native-c9e7cbf299e17b746d99c6cc0df4e069ce2be4beea22ad22e9f38ced7398c65a`，原生 Session 为 `1796720191045_1z7aa`，确认完成，实际模型请求 1 次、3381 Token。演练专用网关和数据副本使用测试服务地址。

| 历史文件 | SHA-256 |
| --- | --- |
| `w10_mysql_snapshot_analysis.py` | `111aa51afeb4511ce4ec595b92a61675f97920d72f6d0f74bcada019e752e92d` |
| `w10_result.json` | `1766f181f76204949fd5727496a58f56d174553fe18050bf9c7e1fbef427fcad` |
| `w10_chart.png` | `4cf931b18d95855d2148c531532393d8d9216721bb3cfa8c5ac6e9a0adb85639` |

## 生产 OpenCode 受限存储

按既有受限文件系统机制预制了独立 2 GiB ext4 loop backing，位于重建目录的 `opencode-worker-storage/bounded`，使用 `nodev,nosuid,noexec`。真实受限容器以 UID 10001 写入，内核在 2,023,559,168 字节后返回 `ENOSPC`。测试文件清除后可用字节回到原值。该证据覆盖生产预留 backing 和 Worker 镜像对容量边界的校验，生产调度尚未接入。既有候选 OpenCode Worker 的实际排队、限额和释放见[第六阶段验收记录](runtime-dual-engine-phase6-20261208.md)。

API 私有 Native 连接配置允许为 OpenCode 指定独立的 `openCodeNodeId`。该节点需同时配置正式执行和恢复端点。新 OpenCode 任务由签名后的引擎配置选择该节点，历史续问使用原任务的持久化绑定。同一生产配置下，Cline 保留原节点和并发。OpenCode 节点的 Broker 与 Executor 均应设 `maxWorkers=1`、`maxPerTenant=1`，Executor 配置现有 `workerStorage` 以及与专用 Docker Daemon 真实挂载一致的 Worker 根目录。仅有磁盘文件或连接声明不足以启用生产 OpenCode。生产 XFS 挂载参数保持原值。

## 发布状态

候选代码已推送。定向 Java 回归 62 项通过、1 项跳过，Cline Native Node 历史五项失败仍有记录。OpenCode 与 Cline 许可文件在候选代码中保持上游原文，见[许可清单](../../deploy/docker/production/licenses/README.md)。

18100 和 18101 尚未切换。需要完成专用 OpenCode 节点和正式调度的端到端验收，确认生产回滚全链路，再部署候选。生产实时 MCP 授权取数、实际快照和归档回执待部署后的真实业务验证。候选网关错误和回滚演练的合成问答均不包含业务准确率判定。
