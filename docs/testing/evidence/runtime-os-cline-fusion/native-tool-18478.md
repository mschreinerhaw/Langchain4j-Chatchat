# 18478 原生 Tool Call 正式复测

以 `0e988cce7` 作为 Java 候选源码，以 `8e4ea0423` 作为 Gateway 候选源码。G001/G002 保持开放。

## 隔离与版本

18478 绑定宿主机环回地址，18477 原 Session 与 18100 生产保持运行。18478 使用数据库 `runtime_os_g001_18478` 和原生分配目录 `/opt/runtime-os/p18-d736e9f/g18478`，拥有独立 Executor、状态目录、租户签名及工作区。该次业务验证采用本地调度，配置了独立 Temporal 命名空间及队列名称，未向生产 Temporal 队列提交本次任务。导入候选库时备份并清理了 71 条活动投影，候选自身仍从导入的持久日志重建了部分旧任务投影。未观察到这些旧任务占用新任务的 Worker。

| 镜像 | 镜像 ID |
| --- | --- |
| Java API | `sha256:5a42b0480c16a3be3117c115901fc73f9cc3ecd46a69162a4f6169fed84e47fb` |
| Gateway | `sha256:16b98e70c692e2ab3f22e9e2d0d7947af92a97fbe8798ce388c66513ebc0c62d` |
| Worker / Executor | `sha256:46039386d158a218a009f1477ba97981876a9c5be24ac166e5d97e21807071f5` |

Linux Node 回归 190 项通过，1 项依赖独立环境的测试跳过。

## 真实运行与首个断点

- 业务任务 `9aef9304-7062-39b9-aedf-001dda12d7a8`，运行 `att-1-c25a1772-b5d8-41ae-8551-b7c22e117c5f`。隔离 PostgreSQL 检查点查到 Native Task、Gateway Session、Worker、Core、Epoch、轮次和 Fence 登记。正式业务 Task ID 取自该任务的正式入口响应。
- 原 Core `1796092505775_5n04p` 收到 6 次实际供应商 HTTP 200 响应，完成 `PLAN_COMPLETED`。计划 SHA-256 为 `44fe31d9961516a805b0c42000f144c7c5f7457c5838fcf6df6725aa64250880`。
- 10:35:57 Java 运行了授权的只读 MCP 模板查询，结果为成功。Core 原始工具开始事件仅包括 `skills`、`read_files`、`editor` 和 `submit_and_exit`。Runtime 的这次 MCP 调用没有对应的 Core Tool Call ID。10:35:58 正式任务返回 `CLINE_PLAN_REFINEMENT_UNAVAILABLE`，取数后没有同 Session 的后续模型响应。
- Gateway 在启用既有 governed operations 的调用路径上要求真实 `tool.started`，校验 Core、Epoch、轮次、工具名和规范化参数哈希。它记录派发和收到 Runtime MCP JSON 响应两个阶段，并保留响应哈希。当前正式规划链路没有进入这一分支。本轮尚无该分支在正式任务中的真实投递或 Core 接收确认。
- 已将实际 Core 会话元数据、消息历史和计划保存到 Worker 目录以外的服务器私有证据路径，并逐文件核验。消息历史 SHA-256 为 `2c548151b4f1c2757dc6cca9fe31d51b6eea2bf83807ec84808ed8b62662e162`。本次复制只保全了上下文证据，恢复过程尚未测试。Core SDK 的历史选择能够查找原会话，活动的待办 Tool Call 由运行中的 Agent 状态持有，Host 需要为中断点建立可核验的恢复协议。

服务器证据位于 `/mnt/disk01/source-restore-82064d396/g001-18478`。正式事件 `stage-events.json` SHA-256 为 `17fd5542bfeab994834741a4a3e8b1692d02b14887ca5c7b7b4217a7f10095cc`，`core-checkpoint.private/identity-and-hashes.json` 为 `f106cba398dcb3f3b2d0096c15b1b6fc44616c390ba6419e4028269f17aaee46`。18477 原供应商日志哈希未变。原生 Tool Call 接管、Core 回执确认、Worker 重启恢复、动态分支和完整报告均未验收。
