# Runtime OS 1.3.4

## 此版本的改动

- 原生 Cline 升级到 4.1.28，SDK 固定为 `@cline/sdk` 0.2.2。[Cline 源码锁定清单](../../../cline-agent-server/upstream-pin.json)
- Java 接管已授权模板执行，并将冻结 JSONL、数据目录和执行回执交给 Cline 分析。
- 可组合 Report Engine 支持主题、交互图表和锁等待拓扑。PDF 导出可复现归档报告的图表筛选状态，并记录源文件与导出文件摘要。[报告验收记录](../../../docs/report-engine-phase2.md)

## 发布包和启动

GitHub Release 提供标签对应的源码、Compose 配置及 SHA-256 校验文件。应用镜像按[生产源码构建流程](../../docker/production/README.md)单独构建与交付。构建后核对镜像来源和镜像 ID。镜像标签见 [images.compose.yml](images.compose.yml)。

```sh
python3 scripts/build-production-images.py --tag 1.3.4 --proxy https://your-build-proxy:8443
```

根据[生产 Compose 私有配置清单](../../docker/production/README.md#私有配置)准备应用配置、模型配置、密钥和证书。将 [release.env.example](release.env.example) 安装为 `/opt/runtime-os/releases/1.3.4/private/release.env` 并填写 `HUB_TOKEN`。从已校验的 Compose 包或对应源码根目录运行：

```sh
release_compose() {
  docker compose -p runtime-os-release \
    --env-file /opt/runtime-os/releases/1.3.4/private/release.env \
    -f deploy/releases/1.3.4/docker-compose.yml "$@"
}
release_compose config --quiet
release_compose config --images
release_compose up -d --no-build --pull never --wait --wait-timeout 360
curl -fsS http://127.0.0.1:18100/version.json
```

已有部署应保留当前项目、数据卷与私有配置，在切换前保存原镜像 ID、Compose 配置与数据库备份。按当前数据库类型核对[迁移文件](../../../database/migration)和现有 Schema。组件级启停和回滚见[容器运维手册](../../SINGLE-CONTAINER-OPERATIONS.zh-CN.md)。

## 验证范围

冻结样本已验证报告的 Java 归档、离线图表和筛选 PDF。锁等待拓扑已使用合成样本验证，真实时序和锁等待关系的完整业务验收需要授权冻结数据。发行配置包验收检查包含解包、Compose 模型、镜像标签、挂载路径和 SHA-256。已有实例的运行状况以实际部署验收为准。
