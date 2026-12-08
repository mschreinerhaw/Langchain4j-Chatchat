# Runtime OS 双引擎第六阶段验收记录

2026-12-08。工作树 `work/runtime-p0-efficiency-20261207`，基线 `650a24e48`。生命周期修复在原候选环境 `/mnt/disk01/ros5` 部署，复用候选数据库和版本化 Silo。18100 和 18101 均未更新。

## 生命周期与交付

| 场景 | Web 任务及原生 Session | 结果 |
| --- | --- | --- |
| OpenCode 执行中取消 | `native-6bf56155eba4464c267dd56a75b87e54d603b96574c98dfb78dce4f557632ca2`，`ses_f4efce48431116a5c9cd20b934301e1a` | Web 取消 HTTP 200。受控 Python 已启动。Executor 确认退出并封锁原分配。执行状态 `CANCELLED`，交付状态 `PARTIALLY_ARCHIVED`。Python 和 JSON 均从 Web 下载并核对 SHA-256。 |
| OpenCode 到期停止 | `native-64cfd2e7bf14f5397dfa22f6a79512dc057301d2379e5c6ead0c72b633076870`，`ses_97e5987e581a530e2f69171fe357b1be` | 正式 Web 提交使用 45 秒任务期限。观察到受控 Python 执行。执行状态 `BUDGET_EXCEEDED / DEADLINE_EXCEEDED`，交付状态 `PARTIALLY_ARCHIVED`。Silo 收录 `timed_task.py` 和 `output/result/start_record.json`。 |
| OpenCode 运行中断恢复 | `native-037c80067e370677f3ea99f6957ff74e0d8903af57d8bdac148dc04e7244e530`，`ses_5d163086a9341861b4f0abdf1e15364b` | 实际受控 Python 进程运行时终止 Worker。进程退出后 PID 为 0。新 Worker 保留原生 Session、用户作用域、旧消息及冻结输入，Web 任务最终 `COMPLETED / ARCHIVED`。 |
| 候选模型网关额度不足 | `native-6cc4927d38bc031e655157a9cfa8193c627c2914de3d2c3f3e18772f4e68df77` | 实际收到多次 HTTP 429。Executor 确认停止，归档清单为空。该次任务无已完成文件，无法证明网关异常后的部分交付。 |

W08 的 Web 下载和超时任务的 Silo 登记哈希如下。取消发生在 PNG 生成之前。

| 文件 | 字节 | SHA-256 |
| --- | ---: | --- |
| `w08_task.py` | 2691 | `f16532a52f28c560ac0d3080bedac77b7653a222c7a9048b5aacb974852ca468` |
| `w08_status.json` | 213 | `af7715d58ab6987b089cb80208da4f1a21c7b73d72c80c86ba5aa472afa25c14` |
| `timed_task.py` | 3048 | `0a4f546b968b8e9d7c77f0759a8a3c2c7c02f2b5c4fb336bd19bb02ef887233b` |
| `start_record.json` | 159 | `25af01163da0726367dd8cf2df8e56f8b3baf0f59ce79d94515b4a1d1cc1a257` |

W06 Worker 从 `e27b8364-3c27-4e7d-a4ab-ca2f343371c8` 切到 `8e35e6ab-48f9-4888-ba14-2c5a6eb9f9df`。SQLite 中原用户消息 ID 和内容 SHA-256 一致，原有 1 条用户消息保留，恢复后共 2 条。两侧 `wait_timer.py` SHA-256 均为 `1443fdc82c4cd981c0b1d9529989b7bdcf9d6ba6d476fb5763df5dafcef74e87`。Silo 清单哈希为 `3dca2231dd3e3dc578762a5732effefbe147a66fbca4681f2349b1e60d93fe44`。原 Worker 的中断调用通过停机证据归并，恢复范围是已持久化上下文。证据位于候选私有目录 `proof/phase6-worker-retest.json` 和 `proof/phase6-native-interrupted-lineage.json`。

异常收集只处理已封锁分配的原 Worker。当前检查完整 JSON、PNG 和有写入或执行证据的 Python，单件上限 4 MiB，每任务最多 32 件，共 16 MiB。业务验证状态独立保存。第五阶段双方历史冻结快照的六项数值核验及真实 PNG 下载见[第五阶段验收](runtime-dual-engine-phase5-20261208.md)。

## 实时取数、兼容性和自动化

- 候选 MCP 中心原配置使用了与隔离密钥不匹配的密文，调用报 `Tag mismatch`。以候选自身授权配置启动同库副本后，Java 端配置指向候选 MCP，Web 中心状态 HTTP 200，发现 23 个工具。候选 MCP 库有 90 个 SQL 模板定义、0 个数据源配置和 0 个模板授权绑定，实际发布模板查询 HTTP 403。依最新要求，实时业务取数留待 18100 验证，目前没有新鲜取数及冻结证据。
- Cline 的历史业务任务由 Web 重新预览并下载 Python、JSON 和 PNG，三项 SHA-256 与登记一致。历史续问首次在恢复阶段报 HTTP 409，原因是比较同一模型快照时依赖 JSON 键顺序。已修复为结构和值比较，测试同时覆盖不同模型继续被拒绝。真实 Web 复测任务 `native-1be4d5e4e5003f74169fdea280e5862342d22d7d7b925b0327e4b45e6d9a7bdc` 保留原生 Cline Session `1796712090503_u236w` 并完成，模型请求 2 次。
- Node SDK 271 项通过。Cline 原生 Windows Node 最终全套为 230 通过、33 跳过、5 项历史失败，原有测试与断言保持。五项涉及分析证据 MCP 模块导入、报告审核模块导入、归档结果缺字段、首轮完成工具目录及部分交付证据。正式 Web 续问和历史交付通过，五项失败的覆盖仍未全部关闭。Linux 停机部分归档回归通过。
- Java 定向共 71 项，70 通过、1 跳过。Web 构建通过。用户取消、超时、Worker 硬中断及归档均有真实候选 Web 证据。
- 原候选的 Broker 和 Executor 均启用 `maxWorkers=1` 和 `maxPerTenant=1`，受限 ext4 backing file 的实际 ENOSPC 见第五阶段记录。两个 OpenCode 任务重叠提交时，第二项于 15:53:25 进入 Java 执行队列，第一项于 15:53:58.489 停止，第二项随后于 15:53:58.657 分配 Worker。Worker 运行时网络为 `none`、根文件系统只读、UID 10001，业务 MCP 路径被拒绝。多 Worker 独立磁盘限额未经验证。
- 两种引擎可在候选通过模型配置路由。OpenCode 候选 Worker SHA-256 为 `e6391e6007a58fadb171e125a5976d5c6345a3108e2c9cb30b46a521a656ec3e`。Broker SHA-256 为 `8491fd069afd81f6515b8b0fc1d947e5567114f4ea5bcd3d477dca70a9cd6943`。Executor SHA-256 为 `589341e7f9cf4db71938abcbcb0b6c62a299fa1a8c8b0508f9a09f4db7a1a941`。上游许可原文及发布来源见[引擎许可清单](../../deploy/docker/production/licenses/README.md)，完整发行镜像的第三方声明核对待完成。

## 18100 部署与回滚

生产只读检查为 18100 HTTP 200、18101 HTTP 302。根分区余 4.2 GiB，`/opt` 余 32 GiB，`/mnt/disk01` 余 57 GiB。生产 Cline 的两个 Worker 槽仍使用 `/opt` XFS，挂载选项为 `noquota`，生产 Executor 配置中没有 `workerStorage`，因此无法在当前配置下启用受限 OpenCode。候选的单 Worker 受限根目录与生产 Cline 共用根目录的布局不同。

已在 `/mnt/disk01/runtime-os-phase6-baseline-20261208-162140` 固定 7 项运行镜像并保留现存 Compose 定义、卷引用及运行配置。运行容器记录的 `production-release-overlay.private.json`、`skill-overlay.private.json`、`candidate.private.json` 原路径已缺失，Compose 回滚基线暂不可重放。生产 API 镜像仍为 `sha256:8ab9283c4e0f34a850d435f0b4fb17e254f6ae84d523f40a203777abf14383c5`。当前未重建生产容器、未改生产挂载、未提交或推送发布版本。
