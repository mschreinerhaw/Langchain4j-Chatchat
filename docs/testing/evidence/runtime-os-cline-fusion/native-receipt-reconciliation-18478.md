# 18478 原生 MCP 回执核对与业务复测

2026-12-01。G001/G002 保持开放。三项模板的正式审批及绑定已经通过[上一轮发布验收](reviewed-template-publication-18478.md)。本轮经 18478 只读回读，三项发布仍为 `RUNNING`。本轮未再次发布或增加授权。

## 已持久化回执的只读恢复

Gateway 发现原生工具调用的派发意图已落盘且本地回执缺失时，核对参数指纹，并对同一有效调用访问 Java 的独立回执接口。原请求签名、业务任务、租户、用户、发布修订、Core、Epoch、Round 和 Fence 继续按原约束核验。读取前后核对回执绑定，校验原始响应 SHA-256。Runtime 仅在已有 `COMPLETED` 记录时返回回执。没有记录或状态仍为 `DISPATCHING` 时返回冲突，恢复请求不会启动 Temporal 或重新派发工具。Gateway 用独立事件记录查询和恢复回执。

当前回执协议要求同一有效调用、Epoch 和 Fence。正式 Worker 被替换后的历史加载、独占接管、旧 Worker 写入拒绝和八种故障注入仍待开发与验收。在测试命名空间真实执行了重复提交、未知结果及历史重放，MCP 执行使用测试夹具。实际 Gateway 缺失回执的故障注入仍待验收。

| 环境与产物 | 已核对结果 |
| --- | --- |
| 18478 Gateway `bb7a9e564` | `sha256:b54d9cdce6f2e2b2189c94854a3d50d576034a4a34a28f3a4a37f1b7d2e37904` |
| 18478 API `8126aa477` | `sha256:1f327dba9b3ed6542412ddd585ef8e8dea196595d6e75ce2ebc615c85edc0b41` |
| 18478 入口及轮询 | HTTP 200，Temporal Workflow 和 Activity 轮询。回执接口在缺少或伪造任务凭据时均返回 401。 |
| 18100 与 18477 | 环境未切换，复查均 HTTP 200。 |

从部署服务器源码编译并使用配置的镜像代理构建。服务器目录分别为 `/mnt/disk01/source-restore-82064d396/g001-bb7a9e564` 与同级 `g001-8126aa477`。前一完整候选的私有 Compose 保存在同级 `g001-3cbe4c13a/stage-compose.private.json`。如需回滚，先核对无运行中的隔离 Worker，再仅选择 18478 的 `stage-api` 与 `stage-native-node` 使用已保留的原镜像执行 Compose 切换。

## 正式业务证据

- Docker 复测业务任务 `6ff14b0f-e58a-3a07-bbd8-38e5143fca28`。候选收到 15 次真实模型响应，Cline 调用 `submit_and_exit` 并提交计划。第 3 个步骤把发布工具名写为 `tpl_becedff58a7803102908f79f04119dc1c`，与冻结目录的 `tpl_becdff58a7803102908f79f04119dc1c` 不匹配。正式 Temporal 活动以不可重试的授权或合约错误终止，未形成检查点，业务 MCP 和 SSH 派发均为 0。任务请求使用备用模型名，实际 Agent 记录仍为已绑定的 `qwen3.6-35b-a3b`。未通过更改 Agent 绑定强制切换。
- InnoDB 沿用前一轮真实证据，两条只读查询分别返回 1 行和 0 行，保留原 Core 的 `tool_result` 并各收到后续供应商 HTTP 200，两条业务 Temporal 历史重放通过。本轮从原 Core 历史补证，执行轮多次为 `submit_and_exit.verified` 传入字符串，Core 返回 `expected boolean, received string`，之后中止，未产出完整报告。
- 18478 兼容预览共 623 条资产绑定，涉及 300 个模板和 623 个绑定指纹。当前 API 分类为 `ELIGIBLE` 5 条、`REVIEW_REQUIRED` 177 条、`NO_PUBLICATION` 441 条。该查询为只读，未批量补录或扩大资产与 Agent 授权。

Docker 复测证据在服务器 `g001-reviewed-publication/native-receipt-candidate`。

| 文件 | SHA-256 |
| --- | --- |
| `docker-analysis-history.json` | `0eb0d37b439be0e30e3704cbc2c0e66dedfe3ca10fb289ca231c9700edde9549` |
| `docker-history-replay.log` | `6ac64cdab64db832b9d1211d1965ff10eda5d1fa2647db5f25721510b3aa5348` |
| `test-summary.json` | `5e97cecad9c76c48515e9654d8a83a6869ba662bea9f09b5d2cae4e7a48ffc04` |
| `compatibility-counts.json` | `cb34b2a374e87ed7dc1855efe5846919a593e8b2d018455a2f8a306d3b4c09aa` |
| 服务器构建目录 `g001-bb7a9e564/node-suite.log` | `5f520d0421ff4a63d25188167671d3ef6eb646ba7dc8b1ac4f573c3853e8f771` |

## 测试与验收清单

- Linux Node 全量 195 项通过，跳过 0。API 定向 7 项通过，并使用实际隔离 Temporal 服务复测。Java 生成式调用边界回归通过。
- 将四项业务 Golden 测试迁到现行 Cline Coding Port，验证失败后无 Java 模型重试、完整输入覆盖、报告引用与授权隔离。定向 4 项通过。
- 完整 Maven 仍停在 `chatchat-agents:testCompile`。首轮剩余引用涉及 `AgentAnswerFinalizerEvidenceAnswerTest`、`AnswerQualityEvaluatorTest`、`HarnessCodingIntegrationTest`、`HarnessProtocolBoundaryTest`、`ModelNativeAnalysisHarnessTest`、`ModelSovereigntyReleaseProbe`。单独展开 `AgentOrchestratorTest` 编译仍发现旧审查与计划方法引用。
- G001 原业务回执及后续模型的 SQL 场景已取证，跨新 Epoch 的正式恢复待验收。G002 正式动态分支待验收。G003 仍缺完整缺口恢复证据。G005 两类完整报告未交付。G007、G008、G010 本轮未新增验收证据。G004、G006、G009、G011、G012 沿用[现有清单](../../../runtime-os-cline-migration-gaps.tsv)状态，本轮未重新签核。双 CSV 和正式发布门禁仍待全量验证。
