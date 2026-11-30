# Cline Session 自主执行闭环夜间验收记录

2026 年 11 月 30 日，北京时间。起始提交 `85ef8e53e`，验证源码提交 `23afd9ba7`。G001、G002 保持开放。正式任务到达 Java 原生规划入口，写入证据时被 Silo 存储容量保护中止。

## 源码与部署

- Java 在隔离开关启用后读取已经过计划合同校验的检查点，核对任务、外部 Session、Core Session、Epoch、轮次、交付版本、大小和 SHA-256。只有活动任务、有效计量和文件校验均通过时才返回计划。Gateway 通过原签名授权提供冻结字节。
- `23afd9ba7` 修改了 `NativeCodingTasks`、`NativeInterpretationPlanEnhancement`、`NativeS3CodingAdapter`、`NativeS3NodeClient` 和 Gateway，补充了冻结计划读取的 HTTP 回归。
- 在服务器使用源码包重新编译并构建镜像，源码包 SHA-256 为 `4ff84afded20b2cd5ef08ce721b129aa6ff7db573b9d3281818f40365338417d`。使用现有运行时底座及已构建的静态前端。两套镜像仅部署到 18477，继续使用原独立 Worker 镜像和隔离 PostgreSQL 数据库。

| 镜像 | 验证时的镜像 ID |
| --- | --- |
| Java API | `sha256:c1a0f22142fc617dc8e0a698966e8b300c1194d31fc145b9f23a55fcd522be9c` |
| Cline Gateway | `sha256:2dfd831a7161d49cb4581fccf91caa50d535380b06176f719ef3983084c7c053` |
| Native Worker | `sha256:2cb421a603550ed9f95a6ba2e0ca8ac66aeecb60c1f03736bf99fc691ede4b81` |

## 正式入口结果

两次均通过 18477 的 `POST /api/v1/agent/tasks` 提交，使用已发布的服务器运维助手和指定的 DEV Docker 只读资产。

| 任务 | 结果 | 现场 |
| --- | --- | --- |
| `86ef260f-8527-3ae2-b4cb-6846b7f3db27` | `PARTIAL`，业务结果 `NO_PRESENTABLE_RESULT` | 23:08:11 必需的资产查询和命令工具尚未注册。23:08:13 MCP 注册表刷新并注册了 39 个工具。 |
| `7608586f-d9f9-3fa6-9dbc-9168c02deb9e` | `FAILED`，Native 规划失败原因为 `EVIDENCE_COMMIT_FAILED` | 工具已注册。Java 启动了 Native 规划任务，在归档 Core 观察事件时收到 Silo HTTP 507。 |

第二次运行 ID 为 `att-1-4ad5c393-abd0-4bd2-b4eb-29b22a88e3bf`。规划子任务为 `native-991adc19dd89e67f4d7eb0b891ed3cf5212a280747cf9d3ebbb2405581ba042c`，Gateway Session 为 `native-80124c8b-7365-44f7-918b-544029a1620a`，Worker 为 `4ef14ecf-0ba3-4027-a422-ce1fe0157647`。Worker 日志有 `worker.ready`，停止证明显示容器已退出。本轮未取得规划完成轮次、计划检查点或已验证的 Epoch。供应商侧观测日志仅有 `skills.discovered`，模型请求数为零。

Silo 数据目录挂载于 `/opt` 的 180 GiB 文件系统，失败时可用空间约 1.8 GiB。MinIO 原始错误为 `Storage backend has reached its minimum free drive threshold`。根卷剩余约 714 MiB，`/mnt/disk01` 剩余约 1.1 GiB，LVM 无可扩展空闲区。运行中的对象、原始快照、旧镜像和回滚版本均保留。

## 回归及强制验收状态

| 验收项 | 结果 |
| --- | --- |
| 服务器源码编译打包 | 通过。API 与 Gateway 镜像构建完成。 |
| Node 回归 | 188 项通过，1 项依赖独立 Cline 环境的测试跳过。 |
| Java 业务生成式模型调用 | 严格边界扫描通过，待治理入口为 0。 |
| Maven 全量 | 未通过。数据迁移模块 4 项测试报错，MySQL 与 PostgreSQL 初始化表清单不同。继续执行其他模块后，Agent 测试编译仍引用已删除的 `InterpretationPlanRewriter` 等类。 |
| 正式 Java 阶段封存 | 进入正式规划入口，Silo 507 中止。Java 读取并接受真实检查点仍未验收。 |
| MCP 回执、原 Session 和真实供应商续跑 | 待验收。部署的候选版仍缺少正式 MCP 执行与原生 Tool Call ID 的持久绑定和回传。 |
| Worker 重启恢复及动态分支 | 待验收。 |
| Docker / InnoDB | 本轮无通过证据门禁的完整报告，没有新增可核验的报告 SHA-256。此前冻结快照和失败证据已保留。 |
| G001 / G002 与发布门禁 | 开放。当前不具备生产发布条件。 |

## 证据与恢复条件

原始日志和部署记录位于 `/mnt/disk01/cline-night-23afd9ba7.pyDSmy`。首轮与复测的授权入口事件分别位于 `acceptance` 和 `registry-ready-docker/acceptance`，两轮请求具有独立的任务与幂等标识。

| 原始文件 | SHA-256 |
| --- | --- |
| `build.log` | `1a0b52bc5374ed5bff2edc90c13833f24696c187f410b28c069b369bbcc645a1` |
| `node-regression.log` | `59c1d4cf4cbb6693a41813528251be4c48cfdb42eb3e0eef0eae05e780e5d4ff` |
| `mcp-admission-order.log` | `f0449cc964e551a3e854c652b1b68448d0a4376eb7263e4de3c1de966d57a8d4` |
| `storage-capacity.log` | `4efdab814b29e05866704519f35ff0a4f72821504c5348c59dac41bf901e157b` |
| `registry-ready-docker/storage-error.log` | `ad41c3e12762e4da96c25c9b28df21c1e936b6c71f1dfcfca3e6fba1fa964f4c` |
| 复测正式任务 `events.json` | `1799a51c5b6be20f6cf3191b7417a9929145f459821ada002aa58e68b6b2bddf` |
| `registry-ready-docker/native-worker-evidence.json` | `f91848a1048bdde21c5aa733da14af29eed785008adb195d8218ac55e27d09cb` |
| `rollback-health.log` | `0713f05da84a175795a46fcff8d3537d06131c6ccd24499ce98eb27e2472a7c3` |

验收恢复需要先扩充 Silo 数据盘或提供可持久化的隔离对象存储，使用隔离环境现有授权验证实际写入和读取，再等待 MCP 工具注册完成。复测需要记录计划字节哈希和原 Core 身份，继续取得实际工具调用、原始回执及供应商请求和响应的同一链路证据。失败任务已终结，恢复后使用独立的新任务标识，并保留既有失败记录。

## 隔离回滚

两次正式任务终结，且第二轮的 Executor 停止证明显示 Worker 已退出后，停用了本轮 18477 候选容器并启动原 `606e3e89a` 容器。原 API、Gateway 和恢复服务的容器身份均已核对，候选容器和镜像完整保留。18100 的生产容器身份和部署前相同。回滚后 18100 和 18477 的入口分别返回 HTTP 200，18477 Gateway 健康路由也已核验。
