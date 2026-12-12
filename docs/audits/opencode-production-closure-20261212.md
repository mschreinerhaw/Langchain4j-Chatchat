# OpenCode 2.5.1 生产闭环验收进度

基线提交 `45acd4f7fb8fae8998d06ddddc740cc9f658b2b0`。以下结果来自该提交上的工作树。生产 18100 未切换，生产通用 Shell 仍处于禁用状态。

| 项目 | 已取得的证据 | 发布状态 |
| --- | --- | --- |
| 平台执行账本 | JDBC 同一租户、用户和运行分区内，将历史事件页、观测回执与活跃状态在同一事务提交。H2 重建服务实例后顺序读回 8,202 条事件，重复回执保持幂等。通过同一持久化路径写入并读回 75 条回执，正文合计 67,500,000 字节。旧会话超过 64 项后可查询原任务。 | 已通过数据库集成测试。累计回执容量与活跃控制快照分离。活跃控制账本仍有 64 MiB 保护，PostgreSQL 和真实模型大任务待验收。 |
| 原生文本 | Node 保留完整原生最终文本。40,000 字符测试覆盖结尾并验证跨页顺序。普通问答继承已发布模型连接的输出上限，显式设置的分析预算仍生效。 | 已通过定向测试。未声明模型窗口时仍使用兼容默认窗口。 |
| 独立 Shell | 已有真实 OpenCode 2.5.1 和 Linux 4.18 同机隔离原型证据。 | 可信控制面、任务生命周期回收、资源总量核算和真实模型组合测试待完成。 |
| 跨节点恢复 | 复跑真实 OpenCode 2.5.1，使用合成供应商。测试移除源卷后从 SQLite 检查点在另一容器续接原 Session `ses_cold_recovery_probe`，读回先前回合。检查点大小 417,792 字节，SHA-256 为 `89dbf5779433ffcec7439297e0262dce1b733b58aa8f2c48fbb56c7f99d408ea`。阶段性产物 SHA-256 为 `bb4693ec0d970b6fb846127fb64f043ccd2c8906ccfcc6dade2ac03ef6ec607e`。 | 同一主机的隔离验证。私有 Silo 原子发布、永久卷丢失后的跨主机调度及围栏验收仍待完成。 |
| 发布门禁 | 用现有核验脚本复核历史短时限证据，候选版本身份、T01–T25 的逐项证据和独立环境真实 60 分钟任务均未满足。 | 未通过。 |

回滚验证需要包含旧版读取新产生的独立事件页和回执。原有账本格式无需迁移即可读取。旧二进制只理解旧存储布局，因此需要在候选环境验证向后兼容方案，或保留新版本作为历史账本读取服务。直接恢复升级前的数据库快照会漏掉升级后新增的记录。

## 独立候选栈

- 候选运行目录为 `/mnt/disk01/opencode-p0-candidate.SmolVNRR`。使用 `analysis-round3-acceptance` 的独立数据库和 Silo。候选数据目录读取到 1 个已启用 H2 数据源、90 个模板和 0 项模板绑定，真实业务 MCP 尚无验收回执。
- 上传的工作树源码包 SHA-256 为 `86c720ecdd5d9f0706f8443aaedb0785ca224883f9b0533ea331b39c02b6778b`，另补齐原提交中的构建模块和前端校验源文件。服务器用已有依赖缓存编译 API 和 Web。API 镜像摘要为 `sha256:9b768a5d28b1955a476e42e4010fbb9386177192c8c9f729489ade82753ec809`，JAR SHA-256 为 `e1e3e3a6c320efbc632b519016df29d3c0182dbf07a0661f5217318a105f13be`。
- Worker 在独立 Docker daemon 内由源码构建，镜像摘要为 `sha256:5424372db29140a759ba0f419633db71f7e7e5e902ac0a86476fea770e159bb8`。构建验证实际调用 OpenCode Python 工具并检查集成的解释器、分析 SDK、报告生成和中文字体。
- 候选 API 首页与认证接口返回 HTTP 200。真实 Chromium 渲染登录页，页面脚本无异常。首轮接口探针发现历史候选栈的 Java OpenCode 开关未启用，503 已保留。候选配置随后显式启用该开关，生产 18100 未调整。
- 切换前已在候选目录留存数据库备份。API 库归档 SHA-256 为 `b868a87ac1af5e8d1faf4718b6ca74b45f16acaeaa5fcae27ffa8b041d919c45`，MCP 库归档 SHA-256 为 `72ebd4da46fa207049b59a76d741a5ad62a7535ab158441528ff6b22fa5d1cb2`。候选运行时验证和发布验收在此目录独立留证。

- 候选默认模型 `deepseek-v4-pro` 缺少上游凭据，模型绑定阶段返回 HTTP 400。候选 `qwen3.7-plus` 首次启动受 Unix socket 路径长度限制，缩短挂载路径后通过分配、Silo 输入校验和启动。
- 后续任务 `native-24f928b91338af0a4eca4145e60b0ce8050187cdb3d82c603526a77bd78a94d6` 在真实 Worker 上创建原生 OpenCode Session `ses_408b1e55396b4764532874b6f1a6728f`。历史模型转发返回 11 次 HTTP 429，Token 用量未获上游回执，92.15 秒后客户端收到错误。已核实候选容器退出并完成围栏，网络为 `none`，根文件系统只读，非特权，PID 上限为 256。该回合未取得有效回答。受控汇总 `candidate-model-runtime-results.json` SHA-256 为 `c97526b14ee24aa84bc593603c1f647f53fc5da00378215b7c6c39a311792215`。

## 18100 现行版本对照验证

经授权使用 18100 已部署的版本做只读业务探针与普通会话探针。API 镜像摘要为 `sha256:ce44228cfc5da5add0a3057aa54e37aa869e56a63fcfa5f1e8e12756dcaa4bc7`。测试未切换生产镜像。

| 探针 | 回执 |
| --- | --- |
| 普通问答第一轮 | 模型 `qwen3.8-27b`。Java Task `temporal-native-bc6c02fe48af0ba42573075f385fd98f8ec5ad57a6e21c3ee84119ab748b4521`，执行引擎为 OpenCode，Java 状态为 `COMPLETED`，21.19 秒收到 SSE `done`。原始 SSE SHA-256 为 `35a0f94ee1e8c967fda34855d12b8d32b481e2e81eb5dce7c65c952e72c36f44`。 |
| 同一会话第二轮 | 同模型，成功按前一轮内容复述校验码。Java Task `temporal-native-2bba3bcde97612225be69a5d1092106d77b6f72ebf6f4e03d2054fe6625d38c8`，状态为 `COMPLETED`，20.30 秒收到 SSE `done`。原始 SSE SHA-256 为 `8b3447ac8a11b48f523ef7b6ff55d487c2d3b0747c58c4012699f0bb77eb3b0e`。两轮使用不同的 Worker 服务会话，未从生产检查点核实是否续接同一 OpenCode 原生 Session。 |
| InnoDB 只读 MCP 探针 | 任务 `77ba0358-dd89-4685-88ac-06dfe95aad52`，100.27 秒结束，SSE 实际收到 162 条事件。解释计划路由为 `AGENT_MCP_BINDING_REQUIRES_INTERPRETATION`，`database_capability_query` 成功。数据分析记录为 `NO_EVIDENCE`，最终用户回执为 `PARTIAL_SUCCESS`。未观察到 InnoDB SQL 诊断或指标结果。原始 SSE SHA-256 为 `baa01541eceb5caa13ba5903b92bf461be5604da2a076a1eb9530a1deae5ab55`。 |

InnoDB 探针的 MCP 检索输入包含 `LiveData`，未包含实例后缀 `223`。能力发现返回 9 个资产，结果中含 `223` 标识。后续未产生模板搜索或实际诊断查询回执。该问题仍需通过解释计划、资产选择到模板执行的完整链路复测。

生产对照验证用于区分真实模型、MCP 能力发现与真实数据输出。发布门禁继续以同一候选版本在独立栈中的回执为准。

历史隔离取证和原型边界见 [原生能力集成审查](opencode-native-integration-20261212.md)。
