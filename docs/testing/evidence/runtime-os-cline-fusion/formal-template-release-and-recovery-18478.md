# 18478 正式发布准备与恢复验证

## 发布状态

[三项模板审核材料](template-release-review-18478.md)记录了完整的实际命令和 SQL、资产绑定、参数 Schema、完整修订和指定 Agent。最后一次只读核验发现，三项修订的生效执行发布仍为 0。当前历史记录只证明目录发布，未取得完整执行修订的审核结果。本轮没有提交缺少发布的业务任务。Docker 取数、InnoDB 取数和正式报告仍待验收。

18478 的 Gateway 已从提交 `003cd1ea9` 构建，镜像为 `sha256:6f5aadc2ae167f1235b08e45a512f6a4a4e92e013eb279bc99029da5b14956a2`。隔离 Gateway 更新前核对了活动 Worker 数为 0。API `7a70c2e4e`、MCP `b819cb1b9` 和原 Executor 继续运行。18100、18477 和 18478 均返回 HTTP 200。

## Worker 与 Temporal

Gateway 在外部 MCP 派发前同步调用意图文件及目录。在原派发结果不确定时，已存在的意图仍阻止同一调用再次派发。原生调用身份、已保存回执校验和权限准入保持有效。

| 验证 | 实际结果 |
| --- | --- |
| 固定版本 Cline SDK 历史加载 | 把原历史写入文件，在独立进程校验 SHA-256 并加载。该进程的首个后续模型请求保留原工具证据引用。本项使用本地模型协议夹具。 |
| 独立容器里的原生 Standalone Core 故障注入 | 故障前真实 Core 同 Session 续跑携带第一次工具回执。停止 Core 和宿主进程后重启，逻辑 Session 和 Core ID 可查，旧 Epoch 被拒绝。新 Epoch 仍返回 `CONTINUATION_TURN_MISMATCH`，状态为 `recoverable`，尚无法自动加载和继续原业务轮次。 |
| 独立 Temporal 1.29.7 Worker 进程故障注入 | 第一次 Activity 写入夹具回执后进程退出。新 Worker 在第 2 次尝试读取同一持久化回执。服务端历史记录 1 次 Activity 调度和最终完成状态，导出的历史通过 SDK 重放。 |

实际故障注入使用隔离容器和本地专用 Temporal 实例。18478 的业务工具入口目前仍直接调用 `ToolRuntimeService.execute`，原生 MCP Tool Call 到 Temporal Activity 的生产接线、本地化原生历史升级为正式 Worker 恢复、真实后续供应商请求、完整报告，以及双 CSV 正式入口均待验收。

核心证据保存在部署服务器 `/mnt/disk01/source-restore-82064d396/g001-formal-release`。

| 文件 | SHA-256 |
| --- | --- |
| `standalone-restart.log` | `ece9643fe17ef103f9ea0327f933db25d91ef874e02b578ff1b5a33591472872` |
| `g001-worker-crash-1796104759.history.json` | `887363ad6bdd488a78c0efe68cf51ab11b8606ad5a3626e917c65ba42ca21d50` |
| `g001-worker-crash-1796104759.receipt` | `9ae89c175ac03e015bfd9591a93ca7603396dfbdfae6be57dbb70de52175d2ee` |
| `temporal-replay-final.log` | `f47f7cbcecd60947f0a3aca51bd4f69637247b0b3e9fa332e0589baedae757ee` |
| `node-final.log` | `36821e1f68489ddc837485232e91c1de1e5d5de0af4a0dbed55b45d37b5f812a` |

## 测试与验收

Linux Node 套件通过 195 项，跳过 0 项。Java 定向测试合计通过 31 项，包含现行分析分支、报告证据、恢复约束、Temporal 及 Java 生成式调用边界。Maven 全量在 `chatchat-agents` 遇到剩余历史测试对旧生成式组件和旧方法签名的引用。报告证据门禁和 Java 生成式调用边界保持有效。G001/G002 尚未通过正式验收。
