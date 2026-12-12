# OpenCode 第六阶段候选验收

候选分支为 `candidate/opencode-phase6`，冻结提交 `3b2f1bd63135da3b2c445577eaf3ac6736581a08`。源码取自已冻结的 `60607685dbaca5388d5dc98dd65bb549a5d5a49a` 源码包，叠加该提交生成的差异归档。两份归档 SHA-256 分别为 `fca4b25968336f092fbff1fe9ed44772048d3f2f4dc706bd83c80b978beedc80` 和 `b55703310bd8b9f9c557cbfb3131cba64e9df43bb247defa7856d49ef45fdcba`。Web 复用已核验的同源构建产物。第五阶段数据保留在 [第五阶段验收记录](opencode-phase5-20261212.md)。

## MCP 资产确认与审批

生产发布中 `db_ops_assistant` 第 10 版状态为 `PUBLISHED`。通过只读查询留存原始发布快照 `phase6-db-ops-release10.private.json`，SHA-256 为 `ccc05a80e44315325ae2b4bd7b6ab5a79375bfaf79d4ab4950db815c8b76b31b`。MySQL 监控模板发现工具为启用且在线。候选仍需要只读数据源、模板绑定和审批身份。

18100 的登录接口拒绝了提供的测试身份。浏览器没有提交新任务，真实审批、SQL 执行、非空快照和最终图文均无新增通过证据。候选和生产之间的业务凭据与审批记录未迁移。

| 状态 | 实际执行路径 |
| --- | --- |
| `CLINE_CONFIRMATION_FAILED` | Java 共享编排对资产提案失败的兼容状态。OpenCode 走原生提案 Worker。 |
| `DAG_REWRITE_REQUESTED` | Java 的依赖失败或有界模板检索续页策略，可重新安排取数计划。 |
| `INVALID_SELECTION` | Worker 结构校验失败。资产选择细化为额外字段、缺失字段、列表结构错误或目录 ID 无效。 |
| `NO_EVIDENCE` | 任务没有进入可用于业务分析的证据状态。 |
| `PARTIAL_SUCCESS` | Java 投影部分已完成操作或可交付的部分证据，业务完整性独立判定。 |

资产后置的完整只读操作约束被排除在资产名称判定之外，原始请求和审批策略保持完整。排除目标、对比多个对象、目录截断或身份冲突仍由原有校验处理。失败的 OpenCode 资产提案在 Broker 私有任务账本中保存原始字节、目录版本、冻结输入清单、原生 Session、结构错误和后续动作。事件只携带路径、结构和哈希等诊断信息。私有失败提案的跨节点 Silo 持久化仍待验收。

## 图文产物保护

第五阶段图文失败的真实 Worker 仍有完备停止和围栏证明，任务中却没有产物基线。该路径属于普通原生图文任务，授权没有传入适用的产物发现范围。第六阶段在可信任务契约单独声明图文回收范围，复用既有运行前基线、路径和文件校验、停止围栏及 Silo 归档。图文产物可回收与正式分析是否完成继续独立记录。

Java 定向回归通过 98 项，跳过 1 项。Linux 上的 Node 定向回归 19 项通过，覆盖真实文件系统里的原件发现、输入副本排除、PNG 完整性和符号链接拒绝。候选切换曾因容器入口和运行用户配置复制不完整自动回滚，保留原有设置后切换成功。API 镜像为 `sha256:6b302265014137e75075b47294f56c9ff76643cea83e4719df044f0d8f48aaea`，Broker 镜像为 `sha256:a4a73b38c124044463e932f2e36042592c9fef467c0152e37a49503ea4c46f31`。部署回执 `phase6-deployment.json` 的 SHA-256 为 `6098b7ea6b97718714d281336d956a059c2eaf882731fc5aa0767b2c0caab5d8`。

真实 `qwen3.8-27b` 任务 `native-6f3887c5d4e5a9b970195bd8e914c42780621051f1b6e27c7c09a80cb02f3546` 使用 OpenCode 2.5.1，原生 Session 为 `ses_f0b444155f5ff95ed545beabb465477d`。模型写出 Markdown 后通过任务取消接口停止，61.51 秒内查到 `CANCELLED` 和原生停止证明。执行围栏生效，停止后 0 次新模型请求。授权接口下载的文件与工作区原件 SHA-256 同为 `37e9bbdb1a695261ba9eb97b5ac176d1e3ce808cb1d7748957a63b5492f576ea`。收到 9 条 Worker 事件，3 次模型请求累计 11,581 Token。证据 `phase6-native-cancel-artifacts.json` 的 SHA-256 为 `b8477a02c24c84292ea30e13dad54abe393fd33a599c7afec2855485b3beb2c8`，`phase6-native-regression-receipts.json` 的 SHA-256 为 `b7d2a3514067effde83b01dd60481aec042266952b2f5013d0a2480ed3b193c4`。此用例覆盖取消后的原件回收。

同一候选的真实 Chromium 验证了会话内连续两轮和刷新后读取历史。Java 任务分别为 `a82d239e-8fff-466e-882e-755814ca1613` 和 `9a937569-34ae-4ea3-a05e-97acbc872c95`。浏览器受控回执 `phase6-browser-two-turn.json` 的 SHA-256 为 `fbe57e196f4fc3018e6f0cf2ca4ace0162e305c0f16ddb4320d012ee3e037e02`。

## 待验收发布项

- 18100 的生产 API 镜像继续为 `sha256:ce44228cfc5da5add0a3057aa54e37aa869e56a63fcfa5f1e8e12756dcaa4bc7`，Shell 策略保持禁用。
- 当前候选使用单台 Worker 主机，独立 OCI Shell 正式集成和 Silo 跨主机原生续接仍待完成。
- 已从实际生产镜像核对旧读组件。其 Java 持久化类与候选不同，且缺少候选的原子执行检查点接口。还须用升级后记录实测旧版读取和下载，再决定兼容读取适配范围。
- 原样运行 T01–T25 门禁脚本，退出码 1。第六阶段缺少 25 项正式逐项通过证据和真实 60 分钟回执。受控门禁结果 `phase6-release-gate.json` SHA-256 为 `e8216443fa56ecea9e8127af2a91dfe6e5a74f77430bc16c84ade0748bd22d48`。
