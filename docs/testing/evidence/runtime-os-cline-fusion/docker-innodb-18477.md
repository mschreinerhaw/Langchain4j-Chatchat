# 18477 Docker 与 InnoDB 回归验收

2026-12-01 更新历史验收入口 18477，复用部署服务器已从源码构建的 API `8126aa477`、Gateway `4a7a5aaf1`、Executor `5e41c4716`、Worker `ab84fa8ca` 和 MCP `b819cb1b9`。旧 18477 的 PostgreSQL 数据库先备份并还原到独立数据库，已审核模板来自验收 MCP 库的独立副本。新 MCP 使用原历史环境相同的已签名许可证，三条原有模板绑定通过正式接口恢复并检查修订指纹。未改模板正文或执行规则。

原 18477 的 Gateway、Executor、Worker 文件、数据库和历史会话保留。旧 API 容器保留用于回滚。新 18477 有独立的 Worker 根目录、两个数据库和 Temporal 队列 `runtime-g001-18477-r1`、`runtime-g001-18477-r1.mcp`。实际工作流位于隔离 Temporal 服务的 `default` 命名空间，队列与 18478 分开。切换后 18100、18477、18478 均返回 HTTP 200，18100、18478 和旧 Worker 的组件标识未变化。

服务器验收目录为 `/mnt/disk01/source-restore-82064d396/g001-18477-refresh-4a7a5aaf1`。目录保留原数据库归档、前置授权核验、原会话归档、回滚配置、任务事件和原始回执。

## Docker 首轮

正式任务 `594237f7-d32a-3c1a-bcba-54944ccce056`。计划第四次提交形成检查点。发布工具名与冻结目录完全匹配，原 Core 启动执行阶段。授权和参数门禁拒绝了此前的无效请求。合法参数进入已审核模板 `CHECK_DOCKER_PS_ALL`，通过 Temporal Workflow 和 Activity 发出真实只读 SSH 查询，业务结果完整，退出码为 0。

原始输出确认 **11 个容器，4 个运行、7 个退出**。原始结果 SHA-256 为 `c54cd276da6ebaefb81f9ebbf4328e64a2b9a6a8515ba07288726ad54204412d`。Gateway 原生 Tool Call、Session、Core、Epoch、Round 和 Receipt 绑定一致，原 Core 历史含对应 `tool_result` 和数据哈希，下一轮供应商请求 `c9fdee68-cb19-4bed-9cc5-f02a9295898b` 返回 HTTP 200。业务 Temporal 历史 `native-mcp-v1-d67ecf13560df15d06319ba3c7b3bcc0b11de3456d3a95ee0660ae1107b6ea5b` 含 Activity 启动和完成。

整单终态为 `FAILED`。草稿把状态汇总写成 3 运行、8 退出，原生提交多次缺失参数，最后一次被 `expected boolean, received string → at verified` 拒绝。草稿未通过正式交付。保留草稿 SHA-256 `aa6983c2e6cf68c9e3ddcc655e95a4511b8310502c965a6b8697773884ce7424`、原始计数和提交失败证据。随后使用同一批准模板启动定向复测，明确要求逐行对账和传入布尔类型的提交字段。

第一条定向复测 `305ea7a2-517c-31c4-8d67-074b6e0d3de2` 在等待 Worker 后于启动期间收到取消请求，模型派发和真实取数均为 0。两条在先的任务结束后，另行提交独占 Worker 的定向复测。

## InnoDB

正式任务 `20b862c9-b5e9-3660-9edc-5144ea0f8dff`。计划第二次提交形成检查点。第一次提交尝试将两条能力装入不支持的批次，Runtime 返回计划合同校验反馈，原会话修正后进入执行。正式发出两条已审核的只读 SQL。两项 Temporal Activity 均完成，回执数据完整、未截断。原生 Tool Call 与 Session、Core、Epoch、Round、Receipt 和结果哈希匹配，原 Core 历史保留两条 `tool_result`，随后的供应商请求 `3a61e8b7-08f4-4c6c-a74b-047c2df583fb` 返回 HTTP 200。

| 模板 | SQL 结果 | 数据 SHA-256 |
| --- | --- | --- |
| `MYSQL_INNODB_STATUS` | 成功，1 行状态 | `a82348e7fee3941863f98210145097bd836da0f564d4050c88a4e05df2aca67a` |
| `MYSQL_INNODB_TRX` | 成功，当前事务查询返回 0 行 | `2cf32f535fd1c3008297475a43bfafbc0bf3cc149609ee9e67eed495025f76f9` |

InnoDB 在取数并续跑后收到 Runtime 取消请求。Native 任务记录为 `CANCELLED / CANCEL_REQUESTED`，外层任务为 `FAILED`。本次没有完整报告。
