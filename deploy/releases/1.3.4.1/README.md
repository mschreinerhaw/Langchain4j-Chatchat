# Runtime OS 1.3.4.1

## 补丁内容

- Cline 解释计划与 Runtime 执行使用独立成果契约。授权目录、模板参数提取和 Java 工作流组装按节点推进，前端可查看计划与检索进度。
- SQL 和 API 等已授权模板在执行前解析未绑定或仍使用默认值的参数。缺少必填参数时记录该模板的数据缺口，继续处理可执行模板。
- MCP 知识检索使用 Cline 生成的检索词。需要金融数据时，先查本地金融索引并读取实际观测，再根据证据覆盖决定是否调用外部搜索。
- 提问灵感复用同一输入的在途生成任务，减少重复执行和模型开销。

## 发布包和启动

GitHub Release 提供标签对应的源码、Compose 配置包和 SHA-256 校验文件。通过[生产源码构建流程](../../docker/production/README.md)构建应用镜像。API、MCP、News 和 Cline 组件应使用同一发布版本。

```sh
python3 scripts/build-production-images.py --tag 1.3.4.1 --proxy https://your-build-proxy:8443
```

根据[生产 Compose 私有配置清单](../../docker/production/README.md#私有配置)准备应用配置、模型配置、密钥和证书。将 [release.env.example](release.env.example) 安装为 `/opt/runtime-os/releases/1.3.4.1/private/release.env` 并填写 `HUB_TOKEN`。

```sh
release_compose() {
  docker compose -p runtime-os-release \
    --env-file /opt/runtime-os/releases/1.3.4.1/private/release.env \
    -f deploy/releases/1.3.4.1/docker-compose.yml "$@"
}
release_compose config --quiet
release_compose config --images
release_compose up -d --no-build --pull never --wait --wait-timeout 360
curl -fsS http://127.0.0.1:18100/version.json
```

已有部署沿用原 Compose 项目、数据卷和私有配置，并保留切换前的镜像 ID 与配置。组件级启停和回滚见[容器运维手册](../../SINGLE-CONTAINER-OPERATIONS.zh-CN.md)。

## 验证范围

补丁代码的候选版本已在 `18100` 验证登录、任务事件回放和 SSE。直接调用 `web_search` 已验证跳过金融取数和返回真实本地金融观测两条分支。完整的 Cline 业务问题到报告交付流程尚待端到端验收。
