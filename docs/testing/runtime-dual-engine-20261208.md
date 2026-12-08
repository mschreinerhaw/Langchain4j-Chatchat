# Runtime OS 双 Coding Agent 开发与验收记录

日期 2026-12-08。开发基线为 `650a24e48`。本次改动位于 `work/runtime-p0-efficiency-20261207` 工作树。

## 1. 本地与隔离环境测试报告

本地完成了 `coding-agent-node` 的引擎注册与路由、Cline SDK 包装、OpenCode v2.4.5 原生 Server API 客户端、模型管理中的引擎配置、共享 Skill 包分发和 Node 监控中的引擎与模型筛选。旧模型和旧任务未声明引擎时仍解析为 Cline。模型草稿通过现有发布操作生效，同一实际模型 ID 可以关联多个配置名。

OpenCode Adapter 要求由 Runtime OS 提供隔离执行器，取得任务作用域内的原生连接、Session 绑定和归档能力。18100 的 Cline 原生隔离 Executor 尚无 OpenCode Worker 实现。显式选择 OpenCode 时，现有生产入口返回引擎不可用。跨引擎检查点会被拒绝。

| 验证项 | 结果 |
| --- | --- |
| Node 自动化套件 | 269 项通过，覆盖默认 Cline、显式引擎不可用、检查点引擎不匹配、原生事件 Session 过滤和既有 Cline 流程 |
| Web 前端 | Vue 结构检查和 Vite 构建通过 |
| Java 模型、配置快照及输入捕获 | 23 项通过 |
| Java Cline Native S3 适配器 | 46 项中 43 项通过，1 项跳过，2 项失败。失败涉及未知输入快照的交付判定和归档重试前的 Core 重放。两项均在未修改的 `650a24e48` 基线用相同断言复现 |
| OpenCode v2.4.5 原生 Server API | 本地带认证验证 Session 创建、重复 Session 和消息 ID、SSE、历史查询、空闲中断、共享 `python-data-analysis` Skill 发现及激活、同一数据目录重启后读取同一 Session |
| Runtime OS 隔离环境端到端 | 待验收。供应商推理、模型驱动的 Skill 调用、受控 Python、跨用户访问拒绝、跨 Worker 恢复、运行中取消、部分产物归档、Token 遥测及下载需要在现有隔离 Executor 接入后验证 |

本地原生探针通过 `resume: false` 验证相同消息 ID 两次提交和 Skill 激活接口。通过同一数据目录重启验证原生 Session 持久性。正式的 Session 归属持久化、跨 Worker 迁移、任务级使用量与归档仍需贯通隔离 Executor。模型级任务超时、并发和 HTML 开关尚未接入模型管理。

可从代码工作树根目录复跑原生探针。

```powershell
node coding-agent-node/scripts/verify-opencode-native.mjs ..\opencode-windows-x64\opencode.exe
```

## 2. 18100 环境检查与部署状态

| 检查项 | 结果 |
| --- | --- |
| SSH | 使用提供的 SSH 入口连接成功 |
| 18100 | 首页、管理员登录与账号查询均返回 HTTP 200 |
| MCP 网关 18101 | 管理员登录与账号查询均返回 HTTP 200 |
| 8080、8090 | 提供地址的直连端口拒绝连接 |
| 隔离环境内部端口 | 18180 返回 200。18190 返回 302 |
| 磁盘 | 清理未使用的 Docker 构建缓存。Docker 报告 11.01 GB，`/opt` 实际可用空间从 8.9 GiB 升至 9.8 GiB，使用率从 96% 降至 95%。根分区仍有约 4.2 GiB |
| 发布 | 本次代码未推送，隔离环境与 18100 未部署本次版本。完整生命周期和授权隔离验收尚未通过 |

磁盘清理保留了业务卷和回滚镜像。18100 继续运行现有版本。

## 3. 独立业务分析准确率

本次没有产生可由原 T10 对两个已接入 Runtime OS 的引擎进行同条件评分的新业务结果。本次业务验证状态为**未经独立验证**。原生协议成功、Skill 激活、产物存在和 T10 业务通过分别记录。

同工作区前期桌面对照记录位于 `Langchain4j-Chatchat.release-20261206/docs/audits/opencode-cline-desktop-ab.md`。其中 OpenCode 的 Qwen3.8 有 4 项核心指标通过，共 5 项，任务自然结束。历史 Cline 的 Qwen3.8 有 5 项核心指标通过，任务超时。两次运行属于不同批次和工具环境，无法得出双引擎准确率差异。完整对照需使用同一冻结输入、模型配置和独立判分器，并分别记录执行终态、交付状态和业务验证状态。

原生接口依据 [OpenCode v2 API](https://opencode.ai/docs/build/api)、[v2.4.5 发布](https://github.com/anomalyco/opencode/releases/tag/v2.4.5) 和 [Skills 加载规范](https://opencode.ai/docs/skills/)。
