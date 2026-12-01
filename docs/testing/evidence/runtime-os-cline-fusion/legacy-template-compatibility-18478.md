# 18478 存量模板兼容与数据库验收

## 模板发布和运行边界

兼容预览使用调用者的租户、角色、模板权限及资产权限。版本化发布必须具备当前修订的审核凭证。仍在运行且修订一致的可信发布继续使用原身份和授权。旧目录发布对应审核链和模板参数发现，目录测试缺少命令或 SQL 指纹时，预览会列出待审核的当前修订和历史来源。兼容预览执行只读查询，无模板状态迁移。

预览使用正式接口 `GET /api/v1/tool-publications/capabilities/compatibility`。具备发布和 Agent 分配权限的管理员可以在原发布请求中明确提供 `agentId`，提交审核通过的模板 `key` 和 `revision`，同时完成该 Agent 的工具绑定。独立绑定也核验模板与当前发布的完整键及修订。运行前复核注册版本、当前授权和发布有效性。

正式任务可以通过 `toolInput.requiresPublishedTemplateExecution=true` 声明必须取数。计划合同中指定的必选版本化工具同样进入检查。若授权目录缺少必要的执行发布，API 在提交 Native Worker 前返回 `AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE`。仅指定目录工具的任务仍可运行。

## 兼容预览和正式前置验证

18478 的验收账号可查看 623 条资产绑定修订。2 条已有可信版本，156 条需要审核，465 条没有可用发布。Docker 容器清单 1 条、InnoDB 状态和事务 6 条都可关联历史目录。当前都没有已审核的执行修订，尚未实施自动历史补录。

| 场景 | 正式任务 ID | 结果 |
| --- | --- | --- |
| Docker | `10a6eb55-e30a-38ad-ae16-4e87b1b20aaa` | 返回 `AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE` |
| InnoDB | `6b7155c3-c172-3dbc-964a-f393015d278f` | 返回 `AUTHORIZED_TEMPLATE_RELEASE_UNAVAILABLE` |

两个运行在 Native 任务投影中合计 0 行，观察到的模型请求和业务派发均为 0。前置验证记录保存在部署服务器 `/mnt/disk01/source-restore-82064d396/g001-7a70c2e4e/preflight-verification.json`，SHA-256 为 `8855190a1a61c2eded5714076046d0b42d514dd2197dda746b2c4b7f25fe2c6d`。

需要有审核权限的人员在隔离环境确认 Docker 数据库模拟服务器的容器清单修订，并为 InnoDB 选定本轮数据库资产，审核对应状态及事务修订。候选资产包括 221 分析应用配置库、248 测试数据库和 LiveData 测试库 223。审核发布后将模板绑定给已有的相应 Agent，再重跑带实际工具执行要求的任务。

| 资产 | 模板 | 最终修订前缀 |
| --- | --- | --- |
| Docker 数据库模拟服务器 | `CHECK_DOCKER_PS_ALL` | `664d8924562c` |
| 221 分析应用配置库 | `MYSQL_INNODB_STATUS`、`MYSQL_INNODB_TRX` | `b5d249e6d0ac`、`494a9614a18f` |
| 248 测试数据库 | `MYSQL_INNODB_STATUS`、`MYSQL_INNODB_TRX` | `ca6691091236`、`c728c3148b1d` |
| LiveData 测试库 223 | `MYSQL_INNODB_STATUS`、`MYSQL_INNODB_TRX` | `044ae7c3177b`、`4404bbeb00ad` |

正式内容接口提取了 3 个模板的当前正文，连同 7 个资产绑定的完整修订、参数 Schema 和历史目录来源保存在部署服务器 `/mnt/disk01/source-restore-82064d396/g001-b819cb1b9/after-restart.private.json`。文件 SHA-256 为 `b5b2b2e1c5b85fe7eb65bc84f4695da598f1839b819222ce3bb07b22eb113991`。已核对旧目录测试的证据范围，未发现可用于重建当时完整命令或 SQL 正文的快照。

## 初始化和升级

MySQL 初始化补齐 API 6 张表、MCP 13 张表及对应的主键、唯一约束和索引。新装脚本将两种数据库已有的增量字段并入建表定义。升级脚本为缺失字段和表执行增量 DDL。

- MySQL 8.4、新装 PostgreSQL 18 均在无网络的独立容器中完成 API 和 MCP 初始化。从前版脚本初始化的数据库分别执行新版升级两次。对比新装和升级结果，MySQL 字段和索引一致，PostgreSQL 字段一致。
- `chatchat-data-migration` 14 项测试通过，保留表集合一致性断言。全量 Maven 继续到了 `chatchat-agents`。四个只覆盖已移除 Java 生成式组件的测试已在 `4d305a50f` 移除，其他历史测试编译问题仍未关闭。
- 最终 Java 源码编译通过，定向测试 84 项通过，Java 生成式调用边界测试通过，业务硬编码扫描候选为 0。Linux Node 通过 193 项，1 项依赖独立固定版本 Cline 环境而跳过。
- 升级脚本没有执行删除。MySQL DDL 可能在中断前提交部分改动，恢复后可重复执行。需要恢复升级前的完整数据库时，应从升级前备份还原。

## 版本与回退

API 源码候选为 `7a70c2e4e`，镜像为 `sha256:d8b886e8a252e41c4b54ad1f0155e1bc1d05e5f4c7c5237feed484edbab05701`。初始部署前保存了隔离 MCP 发布和目录表的快照 `stage-publication-before.private.dump`，SHA-256 为 `3d4bc57fbc5503cf12ea354e8906b4c66664e72523113388ee7d00a881328ac2`。回退候选时恢复上一候选的隔离 Compose 配置和镜像。18100 和 18477 保持运行。

MCP 源码候选为 `b819cb1b9`，镜像为 `sha256:61d8fec59861566c1c7ed7a49c63a5ffaeb0d9f35271a02b7e7f58a9b59bebc5`。前一次重启验证发现默认模板启动刷新重写了 `parameter_schema_json` 的对象属性顺序。最终候选按结构核算参数 Schema 和模板快照，既有 SQL Studio 指纹算法保持一致。重启 18478 的 MCP 后，7 个候选修订的完整指纹逐一相同，18100、18477 和 18478 均返回 HTTP 200。

G001/G002 仍开放。真实业务取数、原 Core 业务结果续跑、动态分支、Worker 恢复、Temporal 调度及重放、报告交付、双 CSV 正式入口和全量发布门禁均待验收。
