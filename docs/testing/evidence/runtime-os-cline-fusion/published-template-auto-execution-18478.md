# 18478 模板自动执行整改与验收

源码候选为 `1eec0a6be`，整改基线为 `5e5f632e9`。API、Gateway 和 MCP 均在部署服务器构建，镜像构建使用指定代理。18478 使用独立 MCP 服务和数据库。部署后 18100、18477、18478 均返回 HTTP 200。

## 自动执行依据

原 SSH 模板初始化、保存和刷新均写入 `confirm_required`。运行库和 18478 的隔离 MCP 库均有 56 个启用的 SSH 模板，56 个都保留该历史值。该字段属于原模板配置。自动执行依据来自独立发布记录，其中包含有效版本、模板修订和发布校验证据。

Native 执行轮次可见的发布项取自正式任务绑定并授权的 MCP 能力。Cline 选择工具、发布 ID 和结构化参数，Runtime 校验工具注册版本和 Agent 权限。MCP 再核验当前发布、资产权限、审核修订及入参 Schema，最后交给原执行器。成功后保存原始工具结果及 SHA-256，并通过既有 Native 回执链返回原 Core。审核后的新发布默认自动执行。SSH、SQL、API、HTTP、JMX 等模板共享发布准入，具体执行约束仍由各执行器负责。

## 历史记录与回滚

| 18478 隔离 MCP 库记录 | 数量及结论 |
| --- | --- |
| 启用 SSH 原始模板 | 56 个，全部 `confirm_required` |
| 生效的版本化模板执行发布 | 6 个，都是 MySQL 上的 SQL Studio 仓库、库存或销售查询 |
| 离线的模板执行发布 | 24 个 SQL、7 个 HTTP |
| 生效的固定范围模板目录发布 | 9 个，包含经过目录合同测试的 Docker 与 MySQL 目录 |

Docker 与 MySQL 历史记录的合同测试覆盖模板标识、参数 Schema 和目录绑定。通过历史记录无法证明当前命令或 SQL 内容的修订已审核。此次没有修改模板记录或批量提升权限。18478 的发布管理页面已返回可供审核的当前模板修订，包括目标 Docker 资产的容器清单模板，以及三个候选数据库资产的 InnoDB 状态和事务模板。候选清单保存为 `publication-review-candidates.private.json`，SHA-256 为 `88cb5ce7467999901ab9efd576b055019d6077102789a1eab29a1b0c81b6f204`。

隔离 MCP 库从原库备份恢复。备份 `mcp-baseline.private.dump` 的 SHA-256 为 `af3f3f99c534402fb8428c28a1000c8756145ef26cae9d44271a2fcf50d96850`。隔离 API 原 MCP 路由保存在 `api-route-before.private.txt`。如需撤回候选，使用 [18478 路由回滚脚本](rollback-template-route-18478.sql) 恢复隔离 API 路由，并使用上一候选的 Compose 配置恢复 18478 API 和 Gateway。回滚脚本已在隔离数据库的临时表中验证。备份和原始现场位于部署服务器 `/mnt/disk01/source-restore-82064d396/g001-1eec0a6be`。

| 18478 组件 | 镜像 ID |
| --- | --- |
| API | `sha256:68b21dcf31254df9dc1107d748f9fc4d03d26a914f0c5b8123c3ad89cb9eed6b` |
| Gateway | `sha256:40aa28947852d18dc80d29840e8f9efe8ecc5f703c8f7d04816f347fa513f76c` |
| MCP | `sha256:9b4257e94bce19351cc07b8705a1accb4905ef1760f3a1d953ab4e38fe9746a9` |

## 正式入口证据

Docker 任务 `1cf7bf0a-9fe3-3ca4-99a9-122452c5932a` 创建了计划检查点，原 Core `1796100856089_vmdc1` 进入执行轮次 `41ab6eed-223b-4c89-9da0-8eeb5f908e20`。目录列出 1 个发现能力和 0 个可执行发布。4 条 Native 目录回执均关联到同一轮次携带原 Tool Result 的供应商 HTTP 200。SSH 业务执行为 0，任务终态为 `FAILED`。正式运行证据摘要在 `formal-docker/verification.json`，SHA-256 为 `11c2e1b06d97326ac7257d4332dc7cbcdbc9451c36d3ee3d46d8ed3ac8202f3a`。

| Docker Native Tool Call | 携带该结果的首次供应商响应 |
| --- | --- |
| `call_ff71cceda16848ba848b7f33` | `33d4683a-0b8d-4d00-9acf-9c29bc2ba528` |
| `call_6a71a6cc8dc44551983082a1` | `148232cd-dce4-4754-b3c2-58fdcac53a9d` |
| `call_05ac9f2710ec473aa91bb569` | `e6981fc1-e624-45ce-be1e-d771016163a5` |
| `call_9595a8a8d9f041818cf0b2fb` | `a6bf3a7a-a72f-4959-ae08-fff37471a897` |

Docker 共取得 7 条规划供应商响应和 11 条执行供应商响应，供应商分别报告 76,359 和 236,930 Token。执行轮次的 4 条目录回执均未产生业务数据。预算与任务时限沿用候选原有配置。

InnoDB 任务 `54ff30b0-302f-3a93-a8b8-615f15e895e7` 通过正式入口启动，原 Core `1796101074679_dd3ci` 进入执行轮次 `3fc1dd46-b193-4b72-a06f-796d8c7b6151`。3 条 Native 目录回执均进入了后续供应商 HTTP 200；目录中可执行发布为 0，实际 SQL 执行为 0。已通过应用的正式取消入口终止该隔离探针，终态 `CANCELLED`，Worker `STOPPED`。取消前供应商完成 21 条规划响应和 11 条执行响应，分别报告 747,728 和 810,515 Token。正式运行证据摘要在 `formal-innodb/verification.json`，SHA-256 为 `9c7d8232e6ec3bc1fcf5d607d808b4297b91c3a06c5d0c6d008e650115b84566`。

Docker 和 InnoDB 的 7 个原生目录回执均在 Gateway 中按存储的 SHA-256 重新核验通过。两次运行都需要先取得包含实际执行修订的审核发布，并通过现有分配入口绑定给对应 Agent，才能验证业务取数。

## 回归与发布状态

- Java 源码编译通过。发布版本、授权、参数和 Native 目录相关定向用例 76 项通过。Java 生成式调用边界测试通过，业务硬编码扫描候选为 0。
- Linux Node 套件 193 项通过，1 项缺少固定的独立 Cline 测试环境而跳过。
- Maven 全量运行在 `chatchat-data-migration` 停止。4 项测试发现 API 和 MCP 的 MySQL 初始化表集合与 PostgreSQL 不一致。另有基线证据记录旧 Java Agent 测试仍引用已删除类。
- G001/G002 保持开放。真实业务回执、动态分支、Worker 故障恢复、Temporal 执行与重放、Docker 与 InnoDB 报告交付、双 CSV 正式回归及完整发布门禁仍需验收。
