# Runtime OS 第二阶段后续验收记录

## 已实现的变更

- `4a2ebf596` 让独立 SQL 和纯文件请求进入 Cline。带已选能力的独立 SQL 仍由 Runtime 约束可用工具，原始 SQL 文本由 Cline 解读。无工具的 SQL 会进入上下文分析，Runtime 不授予外部执行权。
- 同一提交将父任务截止时间和模型调用上限传给 Native 业务分析。重新接入已有任务时检查冻结预算是否越过当前上限。取消回调抛异常和等待线程中断都会持久化 Native 停止请求。
- `2d61e3da4` 删除在线 Google ADK 适配器、Skill 源适配器和 SDK 依赖。新的 Skill 发布使用 `CLINE_NATIVE`。旧引擎标识仍能读取，经带权限的同一 Runtime 入口运行。
- `cbf92d166` 为有 Token 上限的 Native 任务，根据任务总 Token 和最大调用数计算单次输出上限，并受发布的模型上限、上下文窗口约束。模型 Broker 使用相同上限发送请求和预留输出 Token。
- `699f6e9c9` 由 Executor 为已签名的解释计划任务预选固定产物。Cline 生成计划并提交，Java 继续核对封存文件的类型、大小、哈希和内容。
- `a1d2da9ab` 将模型请求的可见工具目录约束为计划任务的签名授权范围。Worker 仍逐次验权。
- `a1b8d1904` 将冻结上下文写为多行 JSON，保留原始结构供 Java 复核，支持 Cline 按行读取。
- `1d40d2211` 在合法 JSON 边界折行。实测同一冻结输入由 22,605 字节、604 行降至 13,003 字节、10 行。测试核对了引号、转义字符和结构的无损回读。
- `5f9bb953c` 删除无生产调用者的 Java 任务分类入口、提示词、配置项和分类失败投影。文件和外部工具混合场景的 `ProblemAnalysisPlanner` 仍待迁移。
- `84aec5750` 为已签名的解释计划任务启用 Cline 原生 `submit_and_exit`。Gateway 校验当前 Worker Session、任务、epoch 和真实工具调用，绑定提交文件哈希；封存时核对同一哈希，再由 Java 做计划合同及权限验收。
- `8d8f7cb69` 补齐 Linux HTTP 回归，验证错误凭据、旧 epoch、缺少真实工具事件及缺少计划文件时拒绝提交，验证正常提交的哈希和封存文件一致。
- `af9a9ae94` 在模型协议中说明计划提交是 Java 校验的入口，保留官方工具输入合同。避免通用工具说明要求运行命令或测试而与计划任务权限冲突。
- `dda5ff93a` 将 Cline 真正执行的 6,000 字符编辑上限公布到模型工具 Schema，复用已有的编辑约束投影。保留较小的已声明字段上限，并允许多次有界编辑。
- `d360bcc20` 只在计划草稿已经写入后缩减先前冻结上下文的回读记录。草稿、编辑回执、新读取及校验反馈继续传给 Cline，原始冻结输入仍可按需读取。
- `d7f550275` 对同一冻结文件、相同行号范围、内容一致的重复读取仅保留最近一份原文。不同区间、其他工具结果和新校验反馈继续完整传递。

## 运行证据

候选 `4a2ebf596` 从源码在验证服务器构建，证据位于 `/mnt/disk01/validation-cline-acceptance.jHSxQKcT`。首次任务在 MCP 必需工具完成注册前提交，Runtime 拒绝执行。在工具注册后重测，Qwen 和 DeepSeek 均从正式入口直接创建了 `INTERPRETATION_PLANNING` Session，记录 `CLINE_NATIVE`，未触发旧 Java 前置规划。

Qwen 任务 `b6fbb7df-8174-39fa-8624-6317093cc0f6` 有两次真实 HTTP 200，共 8321 个由供应商回报的 Token，第三次在发送前被任务预算拦截。DeepSeek 任务 `1438599c-17dd-3fef-994b-ad44c7e4013f` 的首次模型调用在发送前被模型准入拦截。两条模型发布配置均无有效的输出上限，Qwen 采用完整上下文窗口作为输出预留，DeepSeek 没有窗口可用于回退预留。两个 Worker 均拿到了实际停止证明，退出码为 0。

候选 `cbf92d166` 的源码构建和隔离部署证据位于 `/mnt/disk01/validation-cline-acceptance.gsPNistA`。首次部署时根分区耗尽，PostgreSQL 无法创建隔离库，并在恢复阶段因 checkpoint 写入失败而退出。经授权迁移三个旧的验收目录，校验 485 个目录项并保留原路径入口。随后 PostgreSQL 恢复，候选复用确认无活动连接的隔离数据库，在 18471 启动。原服务使用 18100。

| 模型 | 正式接口探针任务 | 源码版本 | 实际模型响应 | 供应商报告 Token | 父任务耗时 | 终态 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| Qwen | `047b39d7-2d76-3031-816d-bae6a65a3f92` | `cbf92d166` | 6 | 41,096 | 49.12 秒 | 第七次调用发送前被任务预算拦截 |
| DeepSeek | `d824c9f0-a15a-32d2-80ce-6c322844c5dd` | `cbf92d166` | 6 | 34,956 | 27.60 秒 | 第七次调用发送前被任务预算拦截 |

复核发现前两轮探针的中文问题在上传时被替换为问号。以上运行只作为正式接口路由、Worker、真实模型请求和预算门禁证据。业务验收使用经 Unicode 验证的中文问题和完整授权工作流。

使用已校验的中文问题复测 `699f6e9c9`。Qwen 的探针任务 `9114e0e0-bec7-3d7c-aa7d-d8bfecaf16a0` 在 70.57 秒内得到 8 次真实响应，供应商报告 47,294 Token。模型写出计划草稿，但未提交。DeepSeek 的探针任务 `9884cfd5-c2f0-34ec-9fad-3746ff905860` 用时 24.61 秒，6 次真实响应，供应商报告 38,934 Token。两项均由预算门禁终止，两枚 Worker 均持有退出码 0 的停止证明。

Qwen 在写草稿前连续四次尝试调用未授权执行命令。过滤工具目录之后，`a1d2da9ab` 的正式接口探针仍未完成，Qwen 8 次调用、43.25 秒，DeepSeek 5 次调用、39.74 秒。原生回执证明两者读取同一份约 13 KB 的单行上下文时发生截断，随后搜索或尝试生成辅助脚本。模型工具授权及执行限制持续生效。

多行上下文使 Cline 能完整读取冻结合同。候选 `a1b8d1904` 的 Qwen 探针 `821954b9-d159-3350-9573-8466369680c9` 读取后写出 7,537 字节的正式形状计划，下一次调用被预算门禁阻止。候选 `1d40d2211` 的 Qwen 探针 `f1c7ec32-541c-363e-b749-b88483062736` 用时 112.97 秒、5 次真实调用，再次写出正式形状计划后未能提交。该候选的 DeepSeek 探针 `14ff19f1-d67b-35ad-886e-50fe5e0d0506` 用时 48.81 秒、4 次真实调用，任务因预算拦截结束。

对真实请求做仅工具名的记录后确认，旧 Worker 只暴露了 `skills`、`read_files`、`search_codebase` 和 `editor`。原版执行器统一关闭了所有版本 2 合同的 `requireSubmitAndExit`，因而 Skill 要求使用的提交工具没有出现在模型协议里。

服务器源码构建的候选 `84aec5750` 已在 18471 启动。真实请求的工具目录包含 `submit_and_exit`。Qwen 探针 `599bb402-94a9-33b8-a0ca-792f1cc6dec6` 获得 4 次真实响应，37,554 Token，100.80 秒。DeepSeek 探针 `f5057eee-62a4-3236-802c-ba1c97c8ed11` 获得 4 次真实响应，34,585 Token，42.86 秒。两项在提交前因预算结束，Worker 均确认停止，退出码 0。证据位于 `/mnt/disk01/validation-cline-acceptance.keGbHPOW`。

候选 `af9a9ae94` 移除模型工具描述中的业务执行前置条件。Qwen 探针 `0aef6879-b2a0-3954-870c-277fd2d871ce` 共 3 次供应商响应，28,151 Token，103.94 秒。DeepSeek 探针 `4154d1c2-5607-3af3-9be9-31310a43c2bf` 共 4 次供应商响应，30,961 Token，45.73 秒。两项分别产生了 6,156 和 10,129 字符的编辑参数，官方编辑器按 6,000 字符上限拒绝，随后预算门禁终止任务。证据位于 `/mnt/disk01/validation-cline-acceptance.SPwbTRS0`。

候选 `dda5ff93a` 的 Qwen 探针 `d4b01b4c-19e4-325e-ad3b-4c0e06070805` 有 3 次供应商响应，30,919 Token，125.00 秒，成功写入 7,481 字节的计划草稿。DeepSeek 探针 `9f470aeb-c1f3-3e2d-9134-a4704cc691c7` 有 3 次供应商响应，26,557 Token，39.78 秒。DeepSeek 的补充只读目录合同解释探针 `3c661c28-b344-33aa-815b-74870eb55541` 有 4 次响应，33,753 Token，33.69 秒。三项在正式提交前达到预算，Worker 均退出并获得真实停止证明。证据位于 `/mnt/disk01/validation-cline-acceptance.ZrMxAkBn`。

候选 `d360bcc20` 的 Qwen 探针在草稿写入前重复读取冻结上下文，第三次真实请求中工具结果达到 31,635 字符，下一次调用被预算门禁拦截。DeepSeek 探针也在三次响应后终止。证据位于 `/mnt/disk01/validation-cline-acceptance.X2dYNFWq`。

最终候选 `d7f550275` 使用指定代理配置从源码构建，部署在隔离端口 18471。API 与 Executor 的源码和镜像内容沿用本轮已编译的对应版本。真实探针结果如下。

| 模型 | 任务 | 供应商响应 | 供应商报告 Token | 父任务耗时 | 结果 |
| --- | --- | ---: | ---: | ---: | --- |
| Qwen | `609c0d25-64d8-3b4a-969e-7c8ff3fa64de` | 4 | 37,072 | 113.09 秒 | 写入 6,479 字节的计划，正式提交前预算终止 |
| DeepSeek | `7fb4e5f2-daf8-351f-b4fb-f9ec60efffeb` | 4 | 43,061 | 67.18 秒 | 正式提交前预算终止 |

Qwen 写入草稿后的请求中，工具结果从 17,634 字符降至 4,069 字符。两枚 Worker 均确认停止，退出码 0。真实计划门禁失败，完整报告重跑未触发。构建、部署、回执与耗时记录位于 `/mnt/disk01/validation-cline-acceptance.zbadffVf`。校验结束时 18471 和原服务 18100 的首页均返回 HTTP 200。

## 正式报告验收

使用 `a1b8d1904` 在 18471 验收。InnoDB 和 Docker 使用发布助手的工作流。多数据集使用经正式接口上传的两份合成 CSV，独立预期为每份 2 行、A 账户 32、B 账户 78、合计 110。

| 场景 | 任务 | 状态 | 证据 |
| --- | --- | --- | --- |
| InnoDB | `b52d3101-04ff-3799-940b-8db61f66e821` | FAILED | 176.30 秒，Native 规划预算终止 |
| Docker | `d8c1012b-db49-370f-bb3c-1adf42e6d45a` | FAILED | 182.46 秒，Native 规划达到期限 |
| 多数据集 | `5744212b-e3d4-30a4-82a2-dc7190be45dd` | PARTIAL_SUCCESS | 48.78 秒，页面收到基础报告，完整跨文件计算报告未获验收 |

完整的隔离验收记录位于 `/mnt/disk01/validation-cline-acceptance.IpByVBYU`。折行后的候选构建、模型回执和部署记录位于 `/mnt/disk01/validation-cline-acceptance.IxSzbD78`。

## 回归和发布门禁

- Native 生命周期、入口路由与模型准入定向回归共 90 项，89 项通过，1 项跳过。此轮结果对应预算输出修复之前的本地源码。
- Skill 引擎迁移定向回归 49 项通过，前端 Skill 发布视图 28 项通过。另一次扩展 API 架构回归有两项失败，涉及公共 POM 的测试依赖及 MCP Kernel 调用边界。
- Agents 全量回归 1906 项，91 项失败、37 项错误、2 项跳过。严格架构发布门禁仍拦截 48 个 Java 生成式调用待审查位置。没有修改门禁通过条件。
- Agents 对照基线为 1909 项，90 项失败、38 项错误、2 项跳过。按用例标识对比，两次记录均涉及同一组 126 个失败或错误用例名。基线中的交付、安全、生命周期与预算失败仍需整改。
- 候选 `cbf92d166` 在服务器完成 38 项定向 Maven 测试与 34 项 Native Node 测试，均通过。前端生产构建完成。
- 候选 `699f6e9c9` 在 Linux 完整执行 Native Node 测试 183 项，182 项通过，1 项跳过。两项 Linux UID 测试重跑时使用对目标 UID 可执行的 Node 路径。随后模型工具目录修复的 13 项定向回归通过。
- 删除 Java 分类后的定向 Maven 回归在 Agents、Chat 两个模块共通过 62 项。严格门禁复跑明确返回退出码 1，仍有 48 项待处理。业务硬编码扫描结果为 0 条。
- 保留发布模型配置、传输与用量治理，以及非生成式的 Embedding、模型索引绑定及检索排序。Embedding 响应和 OpenSearch 客户端定向回归 13 项通过。
- 候选 `84aec5750` 的服务器 Maven 定向回归通过 91 项。Linux Node 185 项中通过 184 项。跳过的固定版本 Cline 传输测试另行用固定提交和上游锁定依赖跑通。新增的计划提交与封存 HTTP 回归也已通过。
- 最终候选 `d7f550275` 的 Linux Native 回归共 187 项，186 项通过、1 项跳过。跳过项是前述另行通过的固定版本 Cline 传输测试。

### 历史分类用例迁移

以下测试专门验证已删除的前置分类 API、提示词或配置，随接口移除。现有入口回归继续验证正式任务直接调用受控 Runtime，保留权限拒绝、无前置模型推理、文件与业务能力组合、超时等待及忽略客户端工作流提示。

| 移除的测试 | 原断言 |
| --- | --- |
| `exactLabelsAreRecoveredWithoutAcceptingAmbiguousOrDuplicateOutput` | 旧二分类标签解析 |
| `classificationDoesNotRepeatExecutionDescriptionsOrSchemas` | 旧分类提示排除工具详细 Schema |
| `classificationReplyBudgetIsConfigurableForTheSelectedModel` | 已删除的 Java 分类输出上限配置 |
| `maintainedWorkflowClassificationIsNotAnotherExecutionPlan` | 旧模型的独立分类提示 |
| `classificationUsesTheModelEvenWhenQuestionContainsAnalysisWords` | 始终调用已删除的二分类器 |
| `malformedClassificationHasNoKeywordFallback` | 旧分类响应解析失败行为 |

未发布模型用例已转移到仍在运行的文件与外部数据混合入口，继续验证配置拒绝、无供应商请求和任务失败事件。

## 发布阻断项

- 解释计划 Native Session 仍在计划封存时结束。后续受控执行和 Native 分析使用另一段生命周期，尚无同一 Session 从计划校验、取数到报告归档的证据。
- 文件与工具混合入口仍调用 `ProblemAnalysisPlanner`。Java DAG 决策、工具结果语义审查和部分答复生成仍待迁移。逐项状态见 [Java 调用清单](runtime-os-java-generation-inventory.tsv)。
- InnoDB、Docker、多数据集的正式报告、安全隔离全量回归、Java 生成式业务调用归零及严格发布门禁均为强制项。Worker 启动异常的原始证据见 [Native Worker 根因记录](runtime-os-native-worker-phase2.md)。
