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

## 真实 Cline Core 的同 Session 续跑

在服务器隔离容器中使用固定的 Cline Core `8075d2e35cf5cad67c24f180c80a05d311b74a3e` 和本地模拟模型端点。预置 Worker 镜像在旧 Epoch 探测中返回 HTTP 202。以 `b2c9f73a1` 的完整 Node 源码目录构建验证镜像，镜像 ID 为 `sha256:c3845b7d10e2d3f8d418ac96dc0823471627ec00c940fbbde8103ba311cc47ef`。

新镜像的真实 Core 执行 `read_files`，模型输入记录到 16,562 字符的工具结果。后续消息从同一 Core Session 继续，Epoch 保持一致，第二轮拥有独立轮次 ID。模型端收到原工具结果的内容标记。以同一幂等键重发返回原回执，模型端只收到一次后续请求。旧 Epoch 和已过期的完成轮次都返回 HTTP 409。

原始日志位于 `/mnt/disk01/cline-native-turn-proof.pAKzS0`。`packaged-before.log` 保留旧 Epoch 被接纳的失败，`two-file-build-failure.log` 保留新服务入口和旧依赖不匹配的构建结果，`built-worker-final.log` 保留成功的 Session、Epoch 和两轮身份。

同镜像的 `analysis`、`coding` 和 `python` 冒烟回归全部通过。续跑日志 SHA-256 为 `93327f6dc863dc60ab0a897db6d221fc5fcf857cbb314d74c2fa72efc0bb5574`。

隔离端口 18477 返回 HTTP 200，宿主 Docker 镜像库当时未找到配置引用的 Worker 和原构建配方指定的基础镜像。验证镜像在独立容器中运行。正式入口的 MCP 回传、Worker 重启恢复和动态分支仍待验收。

## 18477 的 Worker 镜像核验与恢复

以 `606e3e89a` 为部署基线，以 `3f53089c5` 为 Core 续跑证据基线。隔离 Executor 使用独立 Docker 守护进程 `0ce03f53-cc85-4230-b461-0e0a6002bd54`。独立镜像库仍保留从源码构建的 `runtime-os-native-worker:fusion-d813e0658`，镜像 ID 为 `sha256:2cb421a603550ed9f95a6ba2e0ca8ac66aeecb60c1f03736bf99fc691ede4b81`。宿主 Docker 镜像库与 Executor 镜像库独立。

绑定宿主验证镜像的对照任务 `b6bd195f-103d-3ac5-836d-595d674bfd0a` 在分配阶段收到 `WORKER_IMAGE_MISSING`，无真实派发，已通过正式接口取消。恢复 Node 与 Executor 的原始绑定后，正式任务 `070667f6-43f7-3cab-9835-40e3fefa8f16` 成功分配原始镜像，Worker `b21edeb5-664a-4935-8b97-7631678e646d` 收到实际供应商回执。隔离对象存储用合成 CSV 写入验证通过。生产端口 18100 与验证端口 18477 均返回 HTTP 200。

独立恢复服务在隔离 API 网络命名空间监听本地端口 18362。合成任务测试确认错误 Session 返回 HTTP 403，匹配的 Session 返回来自独立 Executor 的 `neverAllocated=true`、`allocationFenced=true` 和 `running=false`。该证据覆盖恢复命令的身份校验和未分配任务封锁。原始配置备份、对照任务日志、正式复验日志和恢复探测保留在 `/mnt/disk01/runtime-worker-restore.TlvkWr`。

正式复验在 `att-1-dc655bee-958c-4a9a-94f2-d3a942a744b7` 完成 Cline 计划交付、授权资产及模板查询、参数准入和只读命令采集。8 份冻结输入共 9 行，每份的大小、SHA-256 和行数与 Runtime 清单一致。`docker info` 原始输出记录 `Containers: 11`。冻结记录中 `docker.service` 为 `09:04:09 CST` 和 `1.2G`，`containerd.service` 为 `16:54:24 CST` 和 `92.6M`。

Worker 的已封存规划先于首个 MCP 查询。报告任务在另一个 Native Session 收到封存前反馈，同 Session 执行修订。该运行验证了恢复镜像后的正式分配、取数和报告校验反馈。原计划 Session 的 MCP 回执回传、执行中途重启和动态分支仍待验收。

### 正式终态和原规划 Session 探测

- 正式任务 `070667f6-43f7-3cab-9835-40e3fefa8f16` 的 Runtime 事件显示，规划子任务于 20:59:50（北京时间）结束，首个授权 MCP 查询于 20:59:52 记录，实际只读命令于 21:01:30 执行。采集证据归属于父运行 `att-1-dc655bee-958c-4a9a-94f2-d3a942a744b7` 的第 3 步。公开运行投影包含执行范围和证据 ID，未提供与原 Core Session、Epoch、原生 Tool Call ID 三者的关联证明。
- 对同一正式运行的已封存规划 Session `native-6df3f13d-00de-4d21-aad1-2de245491ecd` 使用原轮次及 Epoch 进行受控续跑探测。Gateway 返回 HTTP 409 和 `Native worker unavailable`。Worker 已停止，探测前后供应商事件日志 SHA-256 一致。该探测使用合成消息，证明封存后当前入口无法派发续跑。
- 四次报告修订在同一个报告 Session 内执行。经授权入口读取并核对了 v1 至 v5 的退回回执，原因均为 `REPORT_EVIDENCE_UNVERIFIED`。v4 样本仍将容器总数写为 0，并将时长填入 CPU 核心数字段。Native 报告最终为 `FAILED`，原因 `OUTPUT_CONTRACT_VIOLATION`。业务终态 `PARTIAL_SUCCESS`，声明校验为 `FAIL`，70 条实质声明中没有通过核验的声明，67 条关键声明缺少绑定。
- 正式交付包包含 Runtime 基础报告 JSON 和 Markdown，文件的大小和 SHA-256 均已核验。包 SHA-256 为 `ae1016b4f5b5ba5794a7dfad02f9ed728d3cbe86e49d0c305b64b040c5daa0d5`。本次无通过验收的 HTML 或完整报告。
- 正式任务与导出均结束后，隔离 Java 配置接入 `http://127.0.0.1:18362` 并完成协调重启。宿主配置和容器挂载的配置 SHA-256 相同。Gateway 健康路由返回 200，恢复服务根路径返回 404，生产 18100 和隔离 18477 均返回 200。恢复服务当前提供受控停止及分配封锁，尚无将 MCP 回执送回已封存原 Session 的接口。

## 原规划 Session 的阶段封存

正式运行的 HTTP 409 来自实体 Worker 已停止。Java 在读取计划前等待子任务 `COMPLETED`，而旧交付路径要先封存 Core，再验证 Worker 已停止，才允许上传并完成交付。因此，第一次 MCP 查询开始时，续跑请求已经无法到达原 Core。

Gateway 新增 `POST /v1/sessions/{sessionId}/plan-checkpoint`。已授权的 Runtime 在当前完成轮次校验计划后，可以按交付版本和 SHA-256 封存计划。Gateway 核对外部 Session、原 Core Session、Epoch、完成轮次、提交哈希和 Worker 提供的原始字节，再将计划内容和回执持久化。成功后状态为 `PLAN_COMPLETED`，Core 与 Worker 仍可等待后续受控回执。状态接口只返回检查点元数据。普通消息入口会拒绝此阶段的自由文本续跑。最终封存、撤销、租约失效和 Worker 停止继续使用原有校验。已停止的实体 Worker 尚无同 Session 恢复能力。

以 `19005c777` Gateway 运行同一个 HTTP 用例时，新路由返回 404。改动后的隔离 Linux 容器使用相同的测试契约验证旧 Epoch、旧轮次、文件被篡改和版本冲突均被拒绝，10 次相同检查点请求均返回同一持久化回执。还验证了最终封存后不能重新提交检查点。Node 回归 188 项通过，1 项依赖独立 Cline 环境的测试跳过。Java 生成边界门禁通过。原始日志位于服务器隔离目录 `/mnt/disk01/cline-plan-checkpoint.2HSZJx`。

正式 Java 入口尚未采用阶段封存。当前 MCP 回执能关联父运行和执行步，但缺少绑定原 Core Session、Epoch、轮次及 Tool Call ID 的可信记录。正式验收需要在实际工具分派和回执持久化时建立绑定，随后由受控入口将原始结果注入原 Core，并以供应商日志中的下一轮请求及响应核验。G001/G002 继续开放。本轮隔离容器未接管候选服务，18100 与 18477 的入口均响应 HTTP 200。
