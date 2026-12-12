# 18100 财经 Agent 联网搜索验收

## 问题复现

| 版本 | 任务 | 现场回执 |
| --- | --- | --- |
| 原生产版本 | `e34ad690-d368-37d4-b1f7-ad038ad19cc6` | `CHAT / ANSWERED_WITHOUT_TOOLS`，没有搜索回执 |
| 路由修复初版 | `aef24bfc-c55f-3d80-aafe-2aea544287a7` | 原生 OpenCode 记录 `web_search` 的 `TOOL_STARTED` 和 `tool.failed`。现有 Worker 注册本地 Python MCP，平台搜索未接入该原生工具目录 |
| 接入现有平台搜索后 | `8ee18a0c-924a-3bc5-98f1-75793ad70879` | 腾讯搜索真实返回 6 条结果，交付被通用证据状态规则误判为 `NO_PRESENTABLE_RESULT` |

财经 Agent 绑定的 `qwen3.6-plus` 原先关闭联网搜索。18100 已为该模型绑定现有 `tencent-wsa`。公开查询由路由模型生成公开关键词，Java 复用现有 Agent、用户、模型及供应商授权检查执行 `web_search`。模型根据实际搜索回执生成答案，原会话保存答复和来源。搜索结果为公开网页摘要，具体日期、网页全文和业务结论各自有证据边界。

## 最终版本验收

| 入口 | 18100 任务 ID | 真实搜索回执 |
| --- | --- | --- |
| 显式开启联网 | `19324877-0d03-3a38-a557-6d359a868704` | `SUCCESS`，一次 `web_search`，6 条美国财政部来源 |
| 自然语言要求联网，搜索开关关闭 | `a9f2e586-38f9-34fb-9360-69e6c2cbeccf` | `SUCCESS`，一次 `web_search`，6 条来源。腾讯该次搜索未返回央行官网直链，答复说明了来源限制 |

两个任务各有一次最终答复和一个助手历史消息。两个原会话均在 Chrome 刷新后重新打开，原答复可见。27 项定向 Java 测试通过。

脱敏回执保存在 [finance-web-search-18100.safe.json](evidence/runtime-analysis-availability-20261210/finance-web-search-18100.safe.json)，文件 SHA-256 为 `78172bd2b74945df546d8c01369d9c196299bf30b113c4c19a0f1f2cc2a32915`。

## 部署与回滚

- 生产 API 镜像 `sha256:bc6b4804ffb3bb07c737494b475270e3458349a8a09eaa5ebd603d89e9f96dcc` 从服务器端源码构建，沿用现有网关、Compose 挂载和服务配置。运行中的 JAR SHA-256 为 `cecc883bec310eb5e1f99813f70122d795750ea61ef2f868344d7e891f761073`。PostgreSQL 迁移增加两个可空的分析时间列。
- 发布前生产镜像保留为 `runtime-os-api:finance-18100-base`。在部署主机运行 `python3 /opt/analysis-answer-fallback.vvKd1JwO/finance-rollout.py rollback` 可恢复本轮开始前的 API 镜像。数据库新增列和已保存产物可随原库保留。
- 如需恢复此次调整前的联网模型配置，使用同目录的 `finance-enable-search.py rollback`，由授权管理员通过标准输入提供登录凭据。重新核对 18100 登录和会话回读。

## 业务可用性复测

18100 在最终路由提示词调整前重放原仓储业务，任务 `89471906-0e47-39ca-b481-105ee915e13a` 的分析账本时限为 3,600 秒。原链路仍以 `BUSINESS_DATA_UNAVAILABLE` 结束，默认模型在原会话交付有限回答，任务为 `PARTIAL_SUCCESS`。事件 SHA-256 为 `39c9f28eda3f42acf73f2a2c85b419538d54f4eabdf23bdd34dc49401a328747`。

该仓储复测在取数阶段结束，无法进入以真实业务快照为输入的 60 分钟分析。T01–T25 仍缺同版本完整证据。未将这些结果填为长时门禁通过项。
