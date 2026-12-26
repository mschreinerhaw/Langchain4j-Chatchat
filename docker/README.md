# ROS21 单机离线部署

### 容器网络监控

新装使用包内 `bash install.sh install` 或 prepare、deploy 两步部署。安装器为 API 设置只读目录挂载，并启用独立的 ros21-network-monitor.timer。宿主机需要 systemd、Docker、Python 3.7+ 和 nsenter，使用域名的源容器需要 getent ahostsv4。API 不接入 Docker socket。

已有标准站点在匹配版本的包目录以 root 运行 `bash install-monitor.sh`。该命令保留已有配置，不重启业务服务。若缺少挂载，先安全备份 /opt/ros21/compose.json，在维护窗口执行 `bash install-monitor.sh prepare` 写入只读挂载，再按站点流程重建 API 及共享其网络的服务，重新执行安装命令。脚本不会自动重建容器。需使用支持容器网络面板的 API 和监控页面版本。

检查定时器、日志和快照的命令如下。

```sh
systemctl status ros21-network-monitor.timer
journalctl -u ros21-network-monitor.service -n 20
ls -l /opt/ros21/config/api/runtime-switches/network-monitor.json
```

默认配置文件 /etc/ros21/network-monitor.json 内容为 `{}`。每次读取 /opt/ros21/compose.json，优先使用明确的 container_name，否则按同一项目的服务标签发现运行中的副本。项目名可用 project 覆盖。标准 API 和共享其网络的 Worker 检查 Temporal，其他依赖按 depends_on 与目标 ports 或 expose 声明的容器 TCP 端口核验。没有声明的链路不会猜测。checks 可逐个角色覆盖，空数组表示禁用该角色检查。

跨项目或自定义部署可用 containers 提供完整清单，此时关闭自动发现。例如

```json
{"containers":{"api":"api-1","temporal":"temporal-1","worker":"worker-1"},
 "shared":["worker"],
 "checks":{"api":[["Temporal","temporal",7233,"temporal"]],"worker":[["Temporal","temporal",7233,"temporal"]]}}
```

仅将应共享 API 网络的角色列入 shared。每条检测依次指定显示名称、主机名或 IPv4、端口和可选的目标容器角色。填写目标角色时会比对解析地址。只填写获准检测的端点，不填凭据。Local TCP 表示该容器内的回环端口，不证明其他容器可访问。网络变更时需同步修改清单。采样周期约 30 秒，超过 90 秒的记录标记为历史状态。停用用 `systemctl disable --now ros21-network-monitor.timer`。

### 共享网络修复

部署完成后自动启用 ros21-network.timer，约每 30 秒核对实际共享网络。巡检、维护暂停和恢复步骤见包内 NETWORK.md。

适用于新装 Linux amd64。默认安装目录为 `/opt/ros21`，项目名为 `runtime-manual-21`。已有站点使用与安装基线匹配的增量包。不要用全量包覆盖现有目录。

## 构建机

在仓库根目录执行。需要 Python 3.11+、Linux 容器模式的 Docker 和足够空间存放构建上下文、原始镜像及压缩包。先按 `deploy/standalone/BUILD.md` 准备包含前端的 API、MCP 和 News 可执行 JAR、已审核的 OpenSearch 2.19.1 插件及本次发布的 OpenCode 运行镜像。脚本使用各模块 target 下的 1.0.0-SNAPSHOT.jar，不会自动重新编译 Java。

基础镜像沿用 `deploy/standalone/build-local-portable.py`。构建机需准备 chatchat-api、chatchat-mcp-server、chatchat-runtime-news、runtime-os-native-worker、frontend-resource-hub 的 1.3.2 基础层，以及脚本指定的 Docker CLI、DinD、JDK、Python、Nginx、PostgreSQL、Redis、Silo、Temporal 和 OpenSearch 镜像。基础层应包含匹配版本的 JDBC 驱动及 Python 依赖。使用独立构建机和唯一版本号。

```bash
python3 docker/package.py --version 1.5.0 \
  --plugins /build/vendor/opensearch/plugins \
  --opencode-image runtime-os-opencode:oci-a3a27075c \
  --gateway-image llm-compatibility-gateway:1.2.0-rc.1-a3a27075c
```

镜像标签为示例。添加 --check 可先检查构建输入。已有独立 LLM 网关时可省略 --gateway-image。默认输出到仓库同级 runtime-os，可用 --output 指定。复用新版 portable 构建器已导出的镜像时使用 `python3 docker/package.py --version 1.5.0 --prepared /build/prepared`。需要 offline-images/roles.json、两个原始 tar、SHA256SUMS 和 install-config 内的 Compose 插件。打包仅收集清单指定的文件，不复制现场配置或数据卷。分发前通过独立可信渠道确认归档摘要。

## 客户安装

需要 root、Docker Engine、Bash、Python 3.11+、systemd、flock、ss、sysctl、sha256sum，建议独立主机。Docker 可用内存至少 12 GiB。检查磁盘余量、空闲端口、私有执行器资源隔离能力。部署会按需调高 vm.max_map_count 至 262144。解压到仅管理员可写的目录。

```bash
sha256sum -c runtime-os-ros21-1.5.0-linux-amd64.tar.gz.sha256
tar -xzf runtime-os-ros21-1.5.0-linux-amd64.tar.gz
cd runtime-os-ros21-1.5.0-linux-amd64
bash install.sh check
bash install.sh install
```

也可分步运行 `bash install.sh prepare` 和 `bash install.sh deploy`。prepare 加载并校验镜像，生成本机凭据和 Compose。deploy 完成数据库、Silo、私有执行器初始化及服务验收。初始账户密码仅在受控终端用 `bash install.sh password` 查看。失败后先核对状态和日志，保留数据目录。未完成部署可按阶段检查后重新执行 deploy。

默认应用和 MCP 入口为 HTTP 18100、18101，限可信网络，生产访问另配 HTTPS 入口。可在 install 或 prepare 前 export HTTP_PORT、MCP_PORT。不要将安装后的配置、日志或凭据打入发布包。docker-compose.json 是 compose.json 的相对符号链接，后续升级和运维始终使用同一份配置。

可选网关独立安装。将包内 llm-gateway 目录复制到全新的 /opt/llm-compatibility-gateway，在该目录以 umask 077 将 .env.example 复制为 .env，填入强密码、随机 API Key、配置加密密钥、授权上游地址和证书主机名，按需调整监听地址。执行 `COMPOSE_PROJECT_NAME=llm-gateway sh install-offline.sh`。默认只监听本机。手工配置平台模型路由后做真实调用验收。

## 运维

```bash
cd /opt/ros21
bash ops.sh status
bash ops.sh scheduler  # 在 Docker 宿主机只读检查共享网络命名空间、Temporal 连接和队列轮询
bash ops.sh network-check
bash ops.sh network-repair
bash ops.sh check
bash ops.sh logs api worker1
bash ops.sh disk
bash ops.sh stop
bash ops.sh start
bash ops.sh restart
```

status 查看所有服务。check 检查 Compose、数据库连接及执行服务状态。启停只针对执行服务组，复用 deployment-ops 的任务检查和顺序控制，保留数据库、API 和网关。先暂停提交并排空任务。执行服务停止后先启动 executor-daemon，再启动执行器、节点与 Studio，最后启动 Worker。日志可能含敏感信息，仅限授权管理员查看。

平台增量包支持 `bash ops.sh stage /绝对路径/补丁.tar.gz 可信SHA256`，再依次执行 `bash ops.sh update-check`、`bash ops.sh update-apply`，必要时执行 `bash ops.sh update-rollback`。仅登记受信任的 ROS21 hotfix，操作前备份业务库、配置及数据卷。联合补丁的独立网关按该补丁的 joint.sh 说明操作，勿重复执行。
