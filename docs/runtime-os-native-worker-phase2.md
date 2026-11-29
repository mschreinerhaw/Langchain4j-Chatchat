# Native Worker 第二阶段验证

## Worker 为什么退出

历史 Qwen 任务 `85ee94d5-1ee3-3277-b9e0-15c9f559a807` 的 Worker `983cefc1e5da` 在 19:30:56.424 启动，19:30:57.007 以退出码 1 结束，未被 OOM Killer 终止。stderr 指向 `server.mjs:17` 读取 `CLINE_SERVER_CONFIG` 时抛出 `EISDIR`。首个缺失回执是 Worker API 就绪，之后没有 Session 或模型请求。

Executor 写入配置的位置在宿主机上是普通文件。同一路径在专用 Docker daemon 的挂载命名空间中位于另一设备上，其 `config.json` 是目录。原 Docker `Binds` 在源路径不可见时会创建目录。治理服务当时继续等待健康探针满约 90 秒，才记录启动失败。

提交 `1ae1b58a3` 改用禁止自动建目录的 bind mounts。挂载源不可见时返回 `WORKER_MOUNT_SOURCE_MISSING`。Worker 在就绪前退出时直接记录 `WORKER_EXITED_BEFORE_READY` 和退出码。变更沿用既有资源限制、授权和停止确认。验证 daemon 拒绝了缺失的挂载源，且没有创建宿主目录。

## 验证范围

候选 Node 与 Executor 在服务器从变更源码构建，使用指定代理配置。候选 API 沿用 `1759f1333` 的正式任务入口用于复现。候选 Worker 目录位于 daemon 已可见的专用挂载树下，宿主和 daemon 视角的目录设备与 inode 一致。

第一次复测在 Worker 分配前被 OpenSearch 聊天详情写入 HTTP 429 阻断。隔离候选改用本地内存详情存储，之后重载候选 Executor，使其读取重新签发的候选凭据。现有服务配置由原部署保管。

Windows 定向 Node 测试 38 项通过，2 项需 Linux root 环境。服务器定向测试 40 项通过，包含缺失挂载拒绝及分配撤销校验。

严格 Java 架构发布门禁仍失败。最新源码扫描为 52 个待审查位置，Java 正式入口仍保留旧规划流程。旧的 Interpretation Plan 增强适配器会等待并封存独立计划产物，后续需要在同一连续 Native Session 中增加计划校验、受控取数及报告提交的交互。

## 正式入口复测结果

证据位于服务器 `/mnt/disk01/validation-native-phase2.3aQx6kTn`。Node 和 Executor 候选镜像标签为 `native-worker-1ae1b58a3b5f`，API 为 `plan-enhancement-1759f1333c24`。

| 场景 | Worker 与模型 | 正式任务结果 |
| --- | --- | --- |
| Qwen 故障注入，任务 `883016e2-de26-33d6-a392-da42a898d8ce` | Worker 就绪，创建 Session，发现解释计划 Skill。2 次真实模型响应均为 HTTP 200。下一次请求被 `RUNTIME_TASK_MODEL_BUDGET_EXHAUSTED` 拦截 | 约 30.53 秒，正式任务 FAILED。Native 规划耗时约 19.986 秒，预算耗尽前未生成可验收计划。Worker 已停止，退出码 0 |
| DeepSeek，任务 `8dde4f23-dc63-3ad1-b73b-2a318d47a578` | Worker 就绪，创建 Session，发现 19 项 Skills，记录 52 条真实 HTTP 200 模型回执。候选运行合同未携带分析模型预算标志 | 超出验收脚本时限后主任务取消。随后仍需通过授权的 Native Session 取消接口收拢 Worker，取得退出码 0 的停止证明。报告未交付 |

Scratch 候选的三个服务容器已关闭。原 API 容器 ID 校验一致，18100 返回 HTTP 200。

## 尚未通过的验收项

Worker 启动至真实模型响应已经复现通过。正式入口直连 Cline、计划与报告连续 Session、端到端取消传播、分析模型预算、InnoDB／Docker／多数据集报告、Java 推理归零与全量回归仍待验收。当前结论仅覆盖 Worker 修复和上述隔离候选测试范围。
