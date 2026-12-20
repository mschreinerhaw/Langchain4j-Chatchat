# 221 的 API 镜像构建与定期清理

18100 环境的发布入口位于 `/opt/ros21/api-release`。用服务器源码构建产出的 JAR 发布。禁止在上一版 chatchat-api 镜像上继续追加 app.jar。首次迁移以服务器现有 JAR 做等价验证，旧版镜像与回滚容器仍然保留。

## 运行层

首次安装或 JRE、字体、SQL 工具链升级时，在仅含 Dockerfile.api 和 sql-toolchain-requirements.txt 的临时目录中执行以下命令。基础 JRE 须已在本机。更新版本时同时调整发布 Dockerfile 和构建脚本里的运行层标签，并验证旧版本仍可回滚。

```bash
export http_proxy=http://192.168.195.225:18118 https_proxy=http://192.168.195.225:18118
export HTTP_PROXY="$http_proxy" HTTPS_PROXY="$https_proxy"
docker build --pull=false --target api-runtime -f Dockerfile.api \
  --build-arg http_proxy --build-arg https_proxy --build-arg HTTP_PROXY --build-arg HTTPS_PROXY \
  --build-arg JAVA_RUNTIME_IMAGE=eclipse-temurin:17.0.18_8-jre-jammy \
  -t runtime-os-api-runtime:17.0.18-sql30 .
```

## 业务版本

在 221 的源码根目录执行。第二个参数必须是未使用的版本标签。

```bash
/opt/ros21/api-release/build-api-release.sh \
  chatchat-api/target/chatchat-api-1.0.0-SNAPSHOT.jar "$(git rev-parse --short=12 HEAD)-dev"
```

发布脚本使用独立临时目录和离线构建，核对运行层前缀、层数和容器内 JAR 摘要后打标签。记录输出的镜像 ID、字节数和源码版本。镜像构建不会切换服务。

部署前确认平台无在途任务，保留现有 API 容器和启动配置副本。同步更新 ros18100.json 和 explicit/start-runtime-os.sh 内的 API 镜像 ID。使用原启动参数和网络启动新版，检查健康状态、登录接口和工作台。若失败则恢复两份配置及旧容器。镜像共享历史层，仍有任何回滚镜像引用时不会释放对应空间。

## 每天清理

将本目录的 build-api-release.sh、Dockerfile.api-release 及仓库 scripts/cleanup_docker_images.sh 安装到发布入口目录。将 chatchat-api-cleanup.service 和 chatchat-api-cleanup.timer 安装到 /etc/systemd/system。按主机本地时间每天 03:30 执行，错过的调度会在恢复后补跑。

```bash
systemctl daemon-reload
systemctl enable --now chatchat-api-cleanup.timer
systemctl list-timers chatchat-api-cleanup.timer
journalctl -u chatchat-api-cleanup.service -n 20
```

仅处理默认 Docker 引擎的 chatchat-api 仓库中带 com.chatchat.release=api-v1 标签的过期镜像。保留最近三份托管镜像、七天内构建的版本、所有容器引用、部署配置引用、保护标签和 /opt/cleanup_docker_images.keep 中的例外。配置缺失或读取失败时停止。另清理超过七天未使用的悬空构建缓存。所有容器、卷、网络、历史非托管镜像和其他 Docker 引擎都不会被定时删除。长期保留的停止容器会继续占用对应镜像，需要单独审核。

预览时将服务中第一条 ExecStart 命令的 --execute 换成 --dry-run。暂停定时任务可执行 `systemctl disable --now chatchat-api-cleanup.timer`。
