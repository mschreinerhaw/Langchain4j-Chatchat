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

切换前另发现 Native Node、恢复服务和 Executor 的三份挂载配置源文件已缺失。从运行容器现有挂载回收原字节，核对 SHA-256 后更新重建清单。原生产容器继续使用已有挂载。回滚脚本 `rollback-api-native.sh` 已核对固定镜像，并通过针对 API 与 Native Node 的 Compose dry run。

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

专用节点真实 Web 验收使用同一块生产预留 ext4，经绑定挂载缩短 Worker 套接字路径。OpenCode 任务 `native-69bbd1642db4cf3988910eccd07fe3ed5e7f0cc579c9d524dee5256db68a881c`，原生 Session `ses_59f078f3f19fe26aa66d24d6db0aad1d`，实际受控 Python 在写入 2,020,794,368 字节后收到 `ENOSPC`，清理临时文件后恢复可用空间。Web 下载的 `test.py`、`capacity.json`、`capacity.png` 哈希分别为 `9e8af9f63eab9de36a5a1c975711b7365e0870301f63f906cf570a1873fac366`、`946c4915883f73871be979daf50a08ceafe0316b1b47ee7f2ad0a55c6626c73f` 和 `941988b14f0cde095b771ce3785cb83de4dd588c400224a87c32640708763411`。Silo 清单哈希为 `c846d765a86cc40931a2c8ddf2ef8d2b0167dc4970fe52535668a14682a00205`。

第二个 OpenCode 任务 `native-b745f17687957e7fc95bcea109a8fa0b06c5b4ff8355195a9192493b3ea31a10`，原生 Session `ses_93cf0e2b7bb8a8a3684aeb904123007c`，在第一项运行中提交。第一项 17:13:47.731 退出，第二项 17:13:51.445 获得 Worker，两项最终 PID 均为 0。专用生产 Broker、Executor、Daemon 和恢复服务随后上线待命，Broker 显示 `maxWorkers=1`，Executor 确认 cgroup 限制有效。生产挂载的 systemd 单元已启用，本阶段未重启服务器。

## 发布状态

候选代码已推送。定向 Java 回归 62 项通过、1 项跳过，Cline Native Node 历史五项失败仍有记录。OpenCode 与 Cline 许可文件在候选代码中保持上游原文，见[许可清单](../../deploy/docker/production/licenses/README.md)。

候选 API 镜像为 `sha256:5f4c5744dabe9fc04f794db7dd167e68fb60b92c7a2fda96a262d49feaefbe5e`，Broker 为 `sha256:518595ddf019ae8ff5031b23f4e73be127320c33cff846623362de68b39ca162`。两者已在回滚演练网络启动，监控 HTTP 200，Native 健康检查通过。生产候选 Compose 已解析，配置位于服务器私有发布目录。

18100 切换在停机前被生产 Cline 排空检查阻断。两个槽仍被已撤销的 `RECOVERABLE / UNKNOWN` 记录占用，其中一条仍有关联容器进程。对原任务作用域调用独立恢复返回 HTTP 503。生产 Executor 的 `executor.sock` 和 `executor-control` 目录已缺失，后者保存历史撤销及分配封锁。已核对服务器找到的七处历史控制日志，其 Worker ID 与当前记录均不匹配。重建空目录不足以保证旧授权仍被封锁。

18100 仍运行原 API 镜像 `sha256:8ab9283c4e0f34a850d435f0b4fb17e254f6ae84d523f40a203777abf14383c5`，首页 HTTP 200，账号登录及模型管理列表可用。18101 根路径 HTTP 302，MCP 镜像为 `sha256:4a5d8945b60594dbe63838bc95418dcc34880010f61656967d6cb56aedd00ea6`。生产实时 MCP 授权取数、实际快照和新生产任务归档仍待验证。生产 OpenCode 待命服务已准备好，尚未接入 18100。

## 18100 监控更新和停机复核

18100 已更新监控静态资源 `ffebaae34`。生产浏览器登录后验证了顶部筛选的自适应布局、停止本页任务，以及同一滚动区域内展开显示执行事件、命令和输出。历史文件工作区及下载入口仍可访问。使用本地浏览器回归确认 stdout 会随实时命令刷新。

已处理监控中待停止的任务。首次请求的 52 条中，2 条取得完整停止回执并进入 `CANCELLED`。复查时另有 1 条 Native 任务通过已持久化的授权和 Executor 撤销取得未分配 Worker 的回执，随后离开停止待确认列表。最终监控 `ACTIVE=0`，生产 Cline 专用 Docker Daemon 上该执行实例的运行容器数为 0。实际强制终止的 Worker 退出码为 137，确认 PID 为 0。

监控仍有 50 条历史 Cline 任务待确认。只读核对任务日志发现，每条均有一个缺少结束证明的启动操作。45 个模型操作未找到模型回执或本地终止回执。另 5 个 Python 操作在 18101 MCP 数据库中均已结束并有清单哈希，18100 任务日志尚未归并对应的结束证明。停止统计只将已验证的任务计入终态。

旧 Cline Executor 控制目录原始内容仍缺失。恢复的是仅用于停止和撤销的控制入口，该实例没有恢复分配新 Cline Worker。只读清点发现 471 个旧容器定义，其中 470 个没有相应的 Broker 注册记录。生产 API 未切到双引擎候选镜像。末次探测 18100 首页 HTTP 200，18101 根入口 HTTP 302。

提交 `092b6c098` 修复了未分配任务的同步取消、停止入口故障时的独立恢复，以及工作区已清理后的授权停止取证。Java 定向回归 53 项通过、1 项跳过，隔离 Linux 容器定向 Node 回归 22 项通过。后端提交尚未部署。生产取证保存在服务器 `/mnt/disk01/runtime-os-phase7-restore-20261208-164022/release-private`，仅保留脱敏统计于版本库。
