# 18478 原生 Session 恢复与 MCP Temporal 验收记录

2026-12-01，G001/G002 均保持开放。

| 验收项 | 本轮结果 | 证据范围 |
| --- | --- | --- |
| 三项模板合法发布 | 待审核 | 三项完整修订缺少生效的执行发布。审核材料包含命令或 SQL、资产绑定、参数和指定 Agent。[模板发布审核材料](template-release-review-18478.md) |
| 新 Epoch 恢复原 Core | 隔离通过 | 终止原宿主和 Core，重启后通过 Cline 4.1.27 的 `showTaskWithId` 加载磁盘历史。逻辑 Session 与原生 Core ID 一致，新 Epoch 生效，旧 Epoch 被拒绝。仅一次后续请求携带原工具结果。模型使用本地协议夹具。 |
| 正式 Gateway 替换 Worker | 待验收 | Standalone 启动恢复状态为 `recoverable`，普通续轮要求 `turn_completed`。Gateway 发现 Worker 或 Core 丢失时停止原执行。正式历史加载、租约/Fence 接管和进行中回执恢复仍待接入及验证。 |
| Java Native MCP 接入 Temporal | 18478 已部署 | 正式候选 API 的已发布模板 `execute` 分支调度到 `runtime-g001-18478.mcp`，Workflow 与 Activity 均有活跃轮询。 |
| Temporal 执行、幂等、重放 | 隔离通过 | Temporal 1.29.7 的独立测试命名空间完成两条 Workflow。成功场景重复提交复用原回执。结果不确定场景停止重复派发。两条服务端历史均经相同 Workflow 实现重放。实际工具使用夹具。 |
| Docker SSH、InnoDB SQL、供应商续跑 | 待验收 | 未对缺少发布的三个修订提交业务任务。实际业务取数、原 Core 回执和下一轮真实供应商请求仍需核验。 |
| 动态分支、完整报告、双 CSV | 待验收 | 仍需通过正式入口补齐业务证据。 |
| 全量 Maven | 未通过 | 在 `chatchat-agents:testCompile` 停止。当前首轮编译报 12 条诊断，涉及下面 8 个测试文件。 |
| Java 生成式调用与发布门禁 | 生成式边界回归通过，正式发布待验收 | `JavaGenerationBoundaryTest` 通过，新增 Java 分支只调度已发布模板和处理回执。 |

## 编排和恢复边界

提交 `94627ea1a` 接线，`1d90b9ee1` 和 `3cbe4c13a` 加入共享 Schema 校验。提交前校验业务授权、原生 Tool Call、发布版本和参数。Temporal 只保存租户、用户、运行、任务、回执与请求哈希等引用。Activity 重新校验活跃身份和执行租约，以 CAS 写入 `DISPATCHING`，成功后持久化原响应及 SHA-256，再写入 `COMPLETED`。如果重试时仅能证明派发已开始，则以 `NATIVE_MCP_OUTCOME_UNKNOWN` 结束重试。Gateway 意图已落盘、Java 已完成而 Gateway 回执文件缺失的情况，还需要正式的只读核对和回传协议。

18478 API 镜像从服务器源码构建，使用部署代理，源码版本 `3cbe4c13a`，镜像 `sha256:e7234ef221515b7f8df193306b4cef779b282fc40932eb3ea4aeada4ae1a67c2`。18478 MCP、Gateway、Executor 当前分别为 `b819cb1b9`、`003cd1ea9` 和 `5e41c4716`。启动参数显式启用 Temporal 调度与 Worker。启动及探测期间，18100、18477、18478 均返回 HTTP 200，前两个环境本轮未切换。

## 回归与取证

- API 定向测试 7 项通过，覆盖租户隔离、须发布的工具目录、Schema、重复提交、不确定结果及历史重放。
- 已迁移的回答交付和业务中立性测试 11 项通过。数据迁移模块 14 项通过。
- 上一轮同一 Node 源码基线 195 项通过。当前 MCP 和 Cline 业务端到端仍需发布后核验。
- Maven 首轮编译阻塞涉及 `AgentOrchestratorTest`、`RuntimeOsBusinessAnalysisGoldenTest`、`AgentAnswerFinalizerEvidenceAnswerTest`、`AnswerQualityEvaluatorTest`、`HarnessCodingIntegrationTest`、`HarnessProtocolBoundaryTest`、`ModelNativeAnalysisHarnessTest`、`ModelSovereigntyReleaseProbe`。诊断指向已移除的 Java 审查器、评分器和模型分析 Harness。

服务器主证据目录为 `/mnt/disk01/source-restore-82064d396/g001-epoch-temporal`。部署日志和轮询快照位于同级 `g001-3cbe4c13a`。

| 证据 | SHA-256 |
| --- | --- |
| `standalone-history-load-retry.log` | `c3382c1954cc4021df1bf26ba523efb97bf038c8d5a6ae0777a53110b5642c55` |
| `native-mcp-external-executions.json` | `13e3b09c581643a2763a2ed56c01652fa9c771eeeb3a98142a9ae06d47cac611` |
| 成功 Workflow 历史 `native-mcp-v1-e1a75dd84a77e71f675690c2ed055e2ed9532559782ccb592179392cf999d9c0.json` | `d700444d71d3d2e75e997894e384e83c05242a7914ef2c2a45e38b9d3ce8ee9c` |
| 不确定结果 Workflow 历史 `native-mcp-v1-ffe51d1c36645902715d29e8ec695f77292654ea6b774e1a3851c236d0c6f32c.json` | `7ab79eccb5d4c408c964e0629f9386efc5a23c2626f340543de6be89fe98ae18` |
| `native-mcp-replay.log` | `a71c889b6c35df0cbc9310f4165f88e47fccdcc25d11339886bf23dafa97ae3a` |
| `stage-native-mcp-pollers.json` | `ee5ca1a434d87fbfb9e7653daddbef35fbb1e2678dd9b1b71734e03a1a478eeb` |
