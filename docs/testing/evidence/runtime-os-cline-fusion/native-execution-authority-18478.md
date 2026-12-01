# 18478 正式入口控制权回归

2026-12-01，隔离 Java 候选版本为 `4a831b635`，Gateway 版本为 `8e4ea0423`。部署服务器使用 JDK 17 和 Maven 从源码生成 Java 应用包，构建镜像时传入指定代理。Java 镜像 ID 为 `sha256:82648b6f6b34d955f58609d6a3d82d283287c70f084804aabe60032c8365bcef`。本次仅更换了 18478 的 Java 容器，保留原先的隔离数据库、Gateway 和 Executor。切换前核验了上一轮 18478 的私有会话快照，再经 Gateway 取消其已结束业务任务所占用的 Worker 槽。18100 和 18477 的根路径均返回 HTTP 200。

## 根因与整改

旧链路将仍保留原 Core 的 `PLAN_COMPLETED` 映射成最终交付状态，随后由 Java DAG 推进业务 MCP。实际调用时没有对应的 Core `tool.started`。本次将阶段检查点单独标记为 `PLAN_COMPLETED`，由正式编排入口在进入 Java DAG 前核对控制权。保留原 Core 的计划走交接检查，防止 Java 发出无法绑定原生调用身份的 MCP 请求。已封存计划的历史执行方式仍由现有配置控制，该兼容路径的移除属于正式迁移待办。

当前正式规划合约限定本地工具，Gateway 也对该合约拒绝业务 MCP。现有原生 Runtime 模板工具适用于已授权 SQL 发布，Docker 验收依赖的授权 SSH 模板未接入该工具。阶段检查点之后需要为原 Core 提供正式授权过的工具目录和执行阶段入口，并保留 Gateway 的 Core、Epoch、轮次、原生 Tool Call ID、参数哈希校验。Core 自身应接收 MCP 客户端的实际响应并产生后续模型请求。Worker 恢复还需要能够核对持久化待处理调用及实际回执的状态。

## 正式入口复测

首个请求 `0504490b-5eb3-3d60-9e4b-eb9f3abbf9c9` 早于 MCP 注册完成，以 `NO_PRESENTABLE_RESULT` 结束。注册完成后，用新的幂等键提交相同中文请求。

- 正式任务 `73ea323b-f173-367e-a046-2c335ade66e0`，运行 `att-1-4c2822ea-2841-4b3c-bfd2-6e76ce928e13`。
- Gateway 记录了 22 个供应商请求和 22 个 HTTP 200 响应。Core `1796094014483_067ar` 完成通过 Runtime 合同校验的 `PLAN_COMPLETED`。计划 SHA-256 为 `91bfec7ac6487dc43b6879827a7e97db844b8dada62b4a1e3162064b995649c5`。
- 正式任务在派发业务工具前以 `CLINE_NATIVE_EXECUTION_HANDOFF_REQUIRED` 结束。正式结果工具轨迹为 0。检查点仍在，Core 仍为 `turn_completed`。Core 原始开始事件仅涉及 `skills`、`read_files`、`editor`、`submit_and_exit`，没有业务 MCP 回执和回执后的供应商响应。
- 本地 Java API 及依赖模块编译、24 项定向回归以及现有 Java 生成式调用边界测试通过。完整 Maven 和发布验收尚未通过本次复测覆盖。

服务器证据位于 `/mnt/disk01/source-restore-82064d396/g001-4a831b635/formal-ready`。正式事件、供应商脱敏摘要和 Core 工具核对的 SHA-256 分别为 `2ef76efefcb98c7fbd03a1c5dffcd79395dc2d30c25cc95c629d7a3e6b8f8164`、`06397aca7cfe96f4a5cf1254144b044ea1c5a418d096d749f25a7892b2cef2f9` 和 `68a973b86157d872fbcb4f84ec147fadefb256c34f06227ba4c81bf05dbd6946`。

G001/G002 保持开放。正式同 Session MCP 回执闭环、Worker 中断恢复、动态条件分支及证据化报告尚无验收结果。
