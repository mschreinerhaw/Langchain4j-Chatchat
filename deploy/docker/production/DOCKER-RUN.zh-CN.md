# 用 docker run 启动 Runtime OS

需要直接查看或执行每个容器的 `docker run -d` 命令时，参阅[逐容器启动文档](DOCKER-RUN-COMMANDS.zh-CN.md)。

适用于已经保存 Runtime OS 配置、业务数据和镜像的 Linux Docker 主机。沿用 18100 的部署时可复用原容器名、网络名和端口。脚本依次执行 Docker CLI 的 `network create`、`run`、`start`、`inspect` 等命令，运行主机无需安装 Compose。

## 已部署的 18100

这台服务器已经生成启动清单和脚本。正常运行时可执行 `plan`、`status` 查看重启所需的资源，且无需停止服务。

```bash
cd /opt/ros21/recovery/docker-run
sudo python3 runtime-docker-run.py plan ros18100.json
sudo python3 runtime-docker-run.py status ros18100.json
```

维护窗口或容器意外丢失后的启动命令如下。已有、运行中的同镜像容器继续使用。已停止的同镜像容器重新启动。缺失的容器按清单重建。发现同名容器的镜像不同会停止处理并要求人工核对。

```bash
sudo python3 runtime-docker-run.py up ros18100.json --wait-seconds 240
sudo python3 runtime-docker-run.py status ros18100.json
```

需要重新留档时，使用新文件名。默认的容器映射对应本次恢复后的 18100。其他环境按依赖顺序逐项传入 `--role 角色=容器名`。传入自定义角色时，脚本按指定顺序启动，Dedicated Docker 导入配置需另外保留。

```bash
sudo python3 runtime-docker-run.py capture "ros18100-$(date +%Y%m%d-%H%M%S).json"
```

清单权限为 0600，可能包含数据库密码、访问令牌或其他容器环境变量。将启动清单和配置放入受控备份，限制运维访问。脚本的 `plan` 只显示角色、容器名、镜像和需创建的网络。部署凭据继续放在受控配置中。

## 启动顺序

| 顺序 | 角色 | 运行方式 |
| --- | --- | --- |
| 1 | PostgreSQL、OpenSearch、Silo、Redis | 使用原数据挂载、已登记的数据卷及原端口绑定 |
| 2 | Temporal PostgreSQL、Temporal Server | Temporal PostgreSQL 就绪后启动 Server |
| 3 | 专用 Docker Daemon、Executor、Broker、Recovery | Daemon 就绪后按已固定摘要校验并导入 Worker 镜像。OpenCode Worker 由 Executor 按任务分配 |
| 4 | News、MCP、前端资源服务、Java API | 复用原配置和 Docker DNS 别名。等待镜像已有健康检查 |
| 5 | HTTPS 网关 | 保留 18100 的平台入口和 18101 的 MCP 管理入口 |

配置中的主机网络、`none` 网络和权限用于原有控制面角色。专用 Daemon 的权限仅用于管理隔离 Worker。Executor 使用独立的 4 GiB 文件系统，OpenCode 节点按单 Worker 容量运行。脚本会先校验限额挂载存在、容量符合设定以及镜像摘要可用。清空镜像时，应同时保留并恢复真实使用的 Worker 镜像。

## Docker 网络与手工启动示例

生产使用两个自定义 bridge 网络，分别保留控制服务和应用间别名。Java API 和前端资源服务同时连接两个网络。PostgreSQL 和 OpenSearch 沿用默认 bridge 及原有宿主机绑定。Broker 复用 host 网络；Executor 和专用 Daemon 沿用 none 网络。Recovery 在控制网络提供内部别名 `native-recovery`，应用容器能按原地址查找它。

`plan` 会比对清单中的网络驱动、子网、网关、IPv6 和内部网络属性。网络缺失时 `up` 按原配置创建。已有同名网络配置不同，先处理地址冲突。下例是新建独立测试网络，以及为两个网络配置 DNS 别名的命令语法。18100 恢复时通过清单重建原网络，保留已登记的子网和别名。

```bash
docker network create --driver bridge runtime-demo-control
docker network create --driver bridge --internal runtime-demo-coding

docker run -d \
  --name runtime-demo-frontend \
  --pull never \
  --init \
  --read-only --tmpfs /tmp:size=32m --cap-drop ALL \
  --network name=runtime-demo-control,alias=frontend-resource-hub \
  --network name=runtime-demo-coding,alias=report-preview \
  frontend-resource-hub:recovery-6be0f7033
```

如果手工迁移 18100，按清单保留每个容器的 `--mount`、`--network`、`--env`、资源限制及健康检查。Java API 和 MCP 的后端管理端口继续使用原绑定，用户从 HTTPS 网关接入。检查容器实际连接的网络和别名可执行以下命令。

```bash
docker network inspect runtime-os-app-stage_control runtime-os-app-stage_coding
docker inspect runtime-os-app-stage-api-1 --format '{{json .NetworkSettings.Networks}}'
```

## 清理主机或迁移前保留的内容

1. 将私有清单、应用配置、TLS 证书和私钥、模型与 MCP 授权配置备份到服务器之外。清单只记录挂载位置。恢复前先把配置放回对应路径。
2. 保留 PostgreSQL、Temporal、OpenSearch、Silo 和 Redis 的数据挂载与命名卷。清单要求原卷存在。新主机需先恢复数据并核对挂载，才能启动使用这些数据的服务。
3. 保存主机镜像和 Worker 镜像，记录 `docker image inspect --format '{{.Id}}' <镜像>` 得到的镜像 ID。保留原镜像归档时可通过 `docker image load -i <归档>` 恢复。重新编译生成不同镜像 ID 后，先审查更新相应清单与 Native Worker 配置。
4. 恢复专用 Daemon 的私有配置、Executor 和 Broker 配置及 OpenCode 限额盘。确保限额盘已经挂载，再运行 `up`。迁移到新主机时，另行核对固定的专用 Docker Daemon ID、原网桥地址、路径、端口和 TLS 主机名。脚本不会重写这些配置。
5. 首次安装空数据库使用项目的初始化流程。现网恢复应继续使用已有授权数据和数据库迁移制度。留存的容器启动清单不能代替恢复数据。
6. 启用过 Temporal 自动扩容的环境，还需备份并恢复备用节点的私有配置、状态目录、专用存储和 systemd 单元。常驻服务启动后，按 [重建备用节点](README.md#重建备用节点) 恢复扩容服务，并验证主节点满载时能派发到备用节点。备用容器由宿主机控制器按需创建，空闲时从启动清单中看不到这些容器。

## 启动后验收

检查启动状态、HTTPS 版本和两个入口。CA 保留旧证书时应继续使用旧信任关系。更换 CA 时，应先核对新 CA 指纹。

```bash
sudo python3 /opt/ros21/recovery/docker-run/runtime-docker-run.py \
  status /opt/ros21/recovery/docker-run/ros18100.json

CA=/mnt/disk01/runtime-os-recovery-6be0f7033/private/tls/served/ca.pem
curl --cacert "$CA" --fail --silent --show-error https://192.168.195.221:18100/version.json
curl --cacert "$CA" --fail --silent --show-error -o /dev/null \
  -w 'MCP HTTP %{http_code}\n' https://192.168.195.221:18101/admin/index.html
```

再用已授权账号登录，读取已有会话并提交一条 OpenCode 普通问答。通过专用 Docker 检查 Worker 的实际退出结果。

```bash
sudo docker --host unix:///mnt/disk01/ros21-nat/run/docker.sock ps -a
```

## OpenCode Shell 临时回退

生产 Shell 使用独立 OCI 容器，继续沿用任务授权、只读输入和工作区隔离。Executor 配置中的 Shell 镜像同样按摘要固定。启用时，仅符合原任务权限和类型的 OpenCode 任务获得 Shell。

18100 默认启用 Shell。任务里的 Shell 命令非零退出或隔离执行通道异常后，执行器会禁用该任务余下的 Shell 调用。OpenCode 仍可使用本任务已授权的文件和 Python 工具。原命令的失败回执保留在 Agent 工作台，后续任务仍按正常授权启动。

在 18100 可用以下开关处理运行异常。开关作用于之后签发的任务授权，普通问答和文件分析仍可继续使用原来允许的工具。已经签发的任务继续按原授权收尾。需要立即停止单个任务时，使用原有取消入口。

```bash
sudo bash /opt/ros21/recovery/docker-run/opencode-shell-switch.sh status
sudo bash /opt/ros21/recovery/docker-run/opencode-shell-switch.sh off
sudo bash /opt/ros21/recovery/docker-run/opencode-shell-switch.sh on
```

开关文件所在的目录以只读方式挂载到 Java API 容器。切换无需重启。配置了开关文件时，文件缺失、不可读或内容不合法均停止为新任务授予 Shell。

平台超级管理员使用有效的企业会话登录后，进入「权限管理 → 空间管理 → 用户配额」即可管理本租户的用户资产配额、共享空间和文件。平台每次请求都核验权限和超级管理员角色，不向浏览器下发 Silo 管理员密钥。其他拥有权限管理权限的账号仍需单独验证 Silo 管理员凭据。

用户配额默认选中当前超级管理员。可切换到本租户其他启用用户，查看已用和剩余容量，选择 GiB 或 MiB 后保存。调整立即生效，保留历史资产。下限取已使用量与单文件上限中的较大值，上限为 1 TiB。逻辑配额不增加实际存储容量。

空间管理的 Silo 管理员登录要求 HTTPS。Java API 只从清单中固定地址的 HTTPS 网关接收正向协议信息。如果迁移时变更网关地址，应同时更新 Tomcat 的代理地址匹配规则。当前生产配置只登记 Silo 管理员账号，密码提交后由 Silo 验证。
