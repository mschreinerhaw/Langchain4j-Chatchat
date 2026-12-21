# ROS21 单机运维

安装时同步启用 [共享网络巡检与自动修复](NETWORK.md)。管理员可使用 `ros21 network-check` 检查，或使用 `ros21 network-repair` 安全修复。控制台现有检查、启动、重启、升级和回退操作也会核对实际共享网络。

适用 Linux、systemd、Docker Compose v2、Java 17、/usr/bin/python3 3.11 以上，控制台数据盘须独立挂载在 /mnt/disk01。控制台和 ROS21 必须在同一主机。离线包不包含 Java、Docker、业务镜像或客户配置。

## 安装与接管

1. 核对交付方提供的归档 SHA-256，解压本包，在包目录执行以下命令。主机管理员安装固定动作的本地维护服务。

   ```sh
   sha256sum -c SHA256SUMS
   sh install.sh
   systemctl status ros21-ops.socket
   ```

2. 首次安装 Deployment Ops 时在本目录执行以下命令。默认仅本机访问，远程维护可用 SSH 端口转发。通过日志里的首次安装令牌初始化管理员。

   ```sh
   OPS_BIND=127.0.0.1 java -jar deployment-ops.jar --install-service deployment-ops
   journalctl -u deployment-ops -n 100
   ```

   已有控制台先备份其 H2 数据和旧 JAR，按现有部署方式替换控制台 JAR。不得再次注册同名服务。使用原生托管升级的站点走其原有升级包流程，勿覆盖按哈希命名的 JAR。以非 root 账号运行控制台时需该账号属于 deployment-ops 组，变更后重启控制台。只有受信任的控制台账户可访问此组，组成员拥有业务停启及已登记升级包执行权限。

3. 首次安装业务系统时使用「部署发布」导入已签名的业务包，按向导完成预检和部署。已有手工站点保留 /opt/ros21 下的 compose.json、installation.json、原挂载和密钥，不重复部署。
4. 默认管理 /opt/ros21。向导安装的站点按实际目录设置 /etc/ros21-ops.env，仅允许以下两项，每行一个，文件归 root，权限 0600。目录须直接位于 /mnt/disk01/ops/r 下且为 root 所有。每台主机一次只管理一个项目。证书地址可选，仅由支持该参数的更新包使用。

   ```ini
   ROS21_ROOT=/mnt/disk01/ops/r/实际安装目录
   ROS21_HTTPS_HOSTS=实际访问IP,实际域名
   ```

5. 打开 http://127.0.0.1:19240/#/settings，选择「ROS21 运维 → 检查状态」。仅支持含独立 executor-daemon 的标准 11 服务拓扑，数据库须已启动。首次确认项目和路径。源码部署与旧版独立单执行器拓扑会被拒绝。

## 日常操作

页面和主机命令共用同一执行器。先暂停入口提交、等在途任务完成，再执行维护。状态检查显示检查时的运行快照。中途失败会停在出错阶段，核对日志后可使用启动节点恢复。

| 页面操作 | root 命令 |
|---|---|
| 检查状态 | ros21 inspect |
| 停止节点 | ros21 stop |
| 启动节点 | ros21 start |
| 重启节点 | ros21 restart |
| 最近执行记录 | ros21 status |

停止前检查任务账本和独立 Worker。依次停止 worker1/2、node1/2 与 recovery1/2、studio 与 studio-executor 及 executor1/2、executor-daemon。第一组停下后若发现新任务会尝试恢复原先运行的 Worker。
启动先执行 systemctl daemon-reload，随后依次启动 executor-daemon、三个执行器、node1/2 与 recovery1/2 及 studio、worker1/2。每组使用 --no-deps --pull never --wait，最长等待 240 秒。不会拉取镜像、卸载磁盘或删除数据卷。不要与手工 Compose 操作并发。

## 固定更新流程

1. 在宿主机核实发布来源、基线及发布方独立提供的 SHA-256。仅 root 可以登记受信任的 ROS21 hotfix 归档。登记赋予包内脚本在本机执行的权限。当前支持含 update.sh 和 manifest.json 的标准 hotfix，不支持任意 ZIP 或自定义脚本。
2. 运行 `ros21 stage /实际路径/runtime-os-ros21-hotfix-1.4.0-9fcbf6ff4.tar.gz 发布方提供的64位SHA256`。此版本要求 df151ada6 已成功应用。登记只暂存更新包，不执行包内代码。
3. 从页面核对版本和校验值，执行「更新预检」。查看结果并在 30 分钟内选择「应用更新」。CLI 对应 `ros21 check` 和 `ros21 apply`。更新脚本自带停启、数据库备份及健康检查，执行前不要手工停止 Worker。
4. 验收首页、监控、MCP 管理页、授权任务及结果归档。启用 HTTPS 的版本按更新包说明确认访问地址与证书。出现失败先核对是否已自动回退。需要手动回退时选择「版本回退」或执行 `ros21 rollback`，仅限当前登记包上次成功升级产生的备份。回退不恢复数据库。保留旧镜像与 .runtime-updates 备份。
5. 页面显示最近任务。系统审计记录请求和受理状态，主机 /var/lib/ros21-ops 下按任务 ID 保存 JSON 终态，更新脚本输出及命令错误保存在对应 .log 文件。主机日志可能包含敏感信息。检查 socket 使用 `journalctl -u 'ros21-ops@*'`。现场故障时可直接运行相同的 ros21 命令，无需启动控制台。
