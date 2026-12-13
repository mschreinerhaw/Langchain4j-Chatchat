# Runtime OS 18100 逐容器启动

`start-runtime-os.sh` 是可直接执行的 Bash 脚本。里面有两条实际的 `docker network create` 定义和 15 段完整的 `docker run -d` 命令。镜像使用生产环境的固定摘要，挂载、网络别名、健康检查和端口来自运行配置。

服务器上已生成两套脚本及各自的私有环境文件。

| 文件 | 用途 |
| --- | --- |
| `/opt/ros21/recovery/docker-run/explicit/start-runtime-os.sh` | 按依赖顺序启动 15 个常驻容器 |
| `/opt/ros21/recovery/docker-run/explicit/env/` | 常驻容器的私有环境文件 |
| `/opt/ros21/recovery/docker-run/explicit/standby/start-opencode-standby.sh` | 启动 3 个备用节点容器 |
| `/opt/ros21/recovery/docker-run/explicit/standby/env/` | 备用容器的私有环境文件 |

## 启动常驻服务

先恢复数据目录、挂载、TLS 证书、私有服务配置和镜像。已有数据库卷与 OpenSearch、Silo 数据目录应使用原数据。安装镜像可用 `docker load -i <镜像归档>`。在宿主机恢复主节点和已启用备用节点的专用工作盘后运行以下命令。

```bash
cd /opt/ros21/recovery/docker-run/explicit
sudo bash start-runtime-os.sh check
sudo bash start-runtime-os.sh start
```

`check` 核对镜像、私有环境文件、已有网络和挂载。对于已有且镜像一致的容器，`start` 保留运行中的容器，并启动已停止的容器。缺失容器用脚本内对应的 `docker run` 创建。如同名容器镜像不一致，脚本停止并给出容器名。启动过程使用 Docker CLI 和 Bash，无需 Python 或 Compose。

启动顺序如下。实际参数以脚本中同名容器对应的命令为准。

| 顺序 | 组件 | 容器名 |
| --- | --- | --- |
| 1 | 业务 PostgreSQL | `postgresql18` |
| 2 | OpenSearch | `opensearch-node` |
| 3 | Silo | `silo` |
| 4 | Redis | `runtime-os-source-production-redis-1` |
| 5 | Temporal PostgreSQL | `runtime-os-source-production-temporal-postgresql-1` |
| 6 | Temporal Server | `runtime-os-source-production-temporal-1` |
| 7 | Worker 专用 Docker Daemon | `runtime-os-recovery-6be-dedicated` |
| 8 | OpenCode Executor | `runtime-os-native-recovery-6be-executor-1` |
| 9 | OpenCode Broker | `runtime-os-native-recovery-6be-broker-1` |
| 10 | OpenCode Recovery | `runtime-os-native-recovery-6be-recovery-1` |
| 11 | News | `runtime-os-app-stage-news-1` |
| 12 | MCP | `runtime-os-app-stage-mcp-1` |
| 13 | 前端资源服务 | `runtime-os-source-production-frontend-resource-hub-1` |
| 14 | Java API 与 Web | `runtime-os-app-stage-api-1` |
| 15 | HTTPS 网关 | `runtime-os-source-production-gateway-1` |

脚本会创建 `runtime-os-app-stage_control` 和 `runtime-os-app-stage_coding`。生产网关固定地址、默认 bridge、host 和 none 网络按原配置使用。网关对外提供 HTTPS 18100 和 MCP 管理入口 18101。OpenSearch 的端口绑定沿用服务器配置。

```bash
CA=/mnt/disk01/runtime-os-recovery-6be0f7033/private/tls/served/ca.pem
curl --fail --cacert "$CA" https://192.168.195.221:18100/version.json
curl --fail --cacert "$CA" -o /dev/null https://192.168.195.221:18101/admin/index.html
```

## 备用 OpenCode 容器

`standby/start-opencode-standby.sh` 包含 `ros18100-opencode-elastic-executor-1`、`ros18100-opencode-elastic-broker-1` 和 `ros18100-opencode-elastic-recovery-1` 的逐容器命令。它们用于按需扩容。常驻服务启动时不占用备用容量。

```bash
cd /opt/ros21/recovery/docker-run/explicit/standby
sudo bash start-opencode-standby.sh check
```

如果采用纯 Docker CLI 的扩容方式，先把交付目录中的 `opencode-autoscale.py` 安装到
systemd 单元的 `ExecStart` 指定位置，再在宿主机的扩容策略登记
`runScript` 为该脚本的绝对路径，`brokerName` 为
`ros18100-opencode-elastic-broker-1`，继续沿用既有空闲阈值和围栏检查。
切换前应排空备用节点，再重启扩容 systemd 服务。动态 Worker 与 OCI Shell 容器由
Executor 根据任务授权创建，退出后按任务回收。

## 镜像升级后重新导出

生成阶段使用 Python。用经过核对的私有启动清单重新导出脚本与环境文件，再执行检查。
清单中已有的网关静态 IP、网络别名和备用工作盘绑定应一并保留。

```bash
cd /opt/ros21/recovery/docker-run
sudo mkdir -m 0700 explicit-new
sudo python3 explicit/export-docker-run-sh.py ros18100.json explicit-new/start-runtime-os.sh
sudo bash explicit-new/start-runtime-os.sh check
```

`env/*.env` 和启动清单含运行凭据，应放在受控备份中。只分发脚本和文档时，目标服务器仍需从私有备份恢复环境文件和数据配置。使用原有授权及证书配置，避免在 `docker run` 命令或文档中直接填密码。
