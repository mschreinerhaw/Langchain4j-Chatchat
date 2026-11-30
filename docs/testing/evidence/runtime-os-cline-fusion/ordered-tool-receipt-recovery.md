# G001/G002 回执恢复验证

本轮以 `1e965a1cf` 为整改前源码基线，包含已部署候选 `606e3e89a`。已有正式任务 `24510189-baaa-38a4-91d4-c2ced1ea1242` 在 `PLAN_ACCEPTED` 后返回 `CLINE_PLAN_REFINEMENT_UNAVAILABLE`。该失败保留在 [隔离运行基线](../../../runtime-os-cline-native-baseline.md)。

| 场景 | 整改前 | 整改后 |
| --- | --- | --- |
| Temporal 节点收到同键、不同执行轮次的回执 | v1 按幂等键匹配，测试重现旧回执被接纳 | v2 核对调用前缀、顺序、执行范围和身份。拒绝跨轮次、跨节点、重复、乱序以及多余回执 |
| 原生 Worker 接收同 Session 修订，响应丢失，首次回执补查返回 HTTP 503 | 使用基线适配器重现任务失败 | 保留原 Session 的修订意图，等待补查成功，完成交付 v2。观察到修订仅派发一次 |
| Temporal 工作流历史升级 | 由基线工作流运行生成旧版历史 | 使用新实现重放旧历史，并验证新工作流的并行、重复调用拒绝和历史重放 |

旧版历史来自 Temporal SDK 测试环境，Workflow ID 为 `plan-two-invocations`，子流程标识分别以 `::invocation::1` 和 `::invocation::2` 结尾。原始历史保存在 [回归夹具](../../../../chatchat-runtime-temporal/src/test/resources/temporal/plan-before-ordered-receipts.json)，SHA-256 为 `dd024bc2c12bf9fda1301a94ded087b51324f893c85e7d99df62b042cc2fbda3`。

原生测试使用真实 Runtime 检查点和受控 HTTP Worker，记录在 `target/g001-native-receipt-before.log` 和 `target/g001-native-receipt-after.log`。Temporal 定向回归及严格 Java 生成边界验证记录在 `target/g001-g002-receipt-regression.log`。

本轮 Temporal 与架构测试通过 15 项，Native 适配器通过 36 项。依赖 SQLGlot Python 的独立 Studio 测试容器按既有条件未运行。两处整改完成后再次执行 Java 生成边界扫描，待治理位置为 0。

取数后回到原 Cline Session、实际 Worker 重启、三个真实 MCP 调用及动态分支仍需验收。首份计划当前仍需封存才交给 Runtime，生产流程尚未从这份计划返回原 Session。G001/G002 保持开放。

## 封存前的计划预览

用 `55a0cef88` 的 Gateway 执行同一 HTTP 回归。整改前，未提交计划时 Gateway 返回预览，测试在预期的 `DELIVERY_CONTENT_INVALID` 缺失处失败。整改后，计划提交的 SHA-256 绑定 Core Session、对话 Session、Epoch 和当前轮次，Gateway 在预览前后核对该身份及文件哈希。测试覆盖当前轮次成功预览且 Worker 保持运行、旧轮次被拒绝、同一会话新一轮重新提交通过、提交后文件内容变化被拒绝，以及正常封存。

部署服务器上的独立 Linux 测试容器执行 Node 全套测试，188 项通过，1 项需要独立 Cline 环境的测试跳过。原始对照及回归日志保存在隔离目录 `/mnt/disk01/cline-preview-test.9TfOoT` 的 `planning-preview-baseline.log` 和 `planning-preview-full-linux.log`。测试使用受控 Worker，候选服务尚未切换，真实 MCP 取数回传仍未验证。
