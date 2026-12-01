# 2026 年 12 月 1 日源码恢复记录

本次恢复基于提交 `82064d396`。上传到服务器的源码包 SHA-256 为 `b73acc31006a8836a4c1fe6481e027707f711e7249faf8b4a9bd217a43f86806`。Java API、MCP、News 在服务器通过 Maven 编译打包，镜像构建使用用户提供的代理。API 和 MCP 打包复用了此前已构建的前端静态文件。模型网关及 Native Worker 从源码构建，Worker 基于固定的 Cline Core 上游提交 `8075d2e35cf5cad67c24f180c80a05d311b74a3e`。

清理后原应用容器已移除，PostgreSQL 数据目录、Silo 数据以及 OpenSearch 索引仍在。恢复沿用两个原应用数据库和生产配置。OpenSearch 数据迁移后的属主导致健康检查无法写入状态文件。已将实际索引和日志目录中恢复后属于 root 的条目改回服务 UID 1000，并保存原属主清单。OpenSearch 恢复加载 204 个索引。Silo 通过应用权限写入单独的验证对象，逐字节回读 SHA-256 为 `308fd5804a4cb65f29f5d8758193207e4ba18e14bf139ad9acc2534464bbb162`。

18100 已恢复，管理员登录返回 HTTP 200 和业务码 200。API 已注册 39 个 MCP 工具。生产 Native 网关返回 `cline-standalone`、协议版本 1、`legacySdkWorker=false`。源码编译通过，Node 回归 188 项通过，1 项跳过。Java 生成边界门禁通过。

生产的合并 Compose 配置位于部署服务器 `/mnt/disk01/source-restore-82064d396/restored-production.private.json`。模型网关使用原站点配置加 `model-gateway.overlay.yaml`。原安装清单留作历史记录，仍引用清理前的镜像。服务器日志目录中保留 `restore-images.log`、`production-login.log`、`node-regression.log`、`silo-proof.log` 和 OpenSearch 修复记录。隔离 API 使用单独数据库和 Native 状态目录，并仅监听本机 18477。生产未开启阶段封存开关。

18477 首轮任务 `65f57a95-658e-36e4-bd16-6bf4c6a092b0` 因原生网关读取了旧的隔离签名配置而返回 401，未分配 Worker。隔离网关载入同一份已核对配置后，原签名从 401 变为合法但未创建 Session 的 404。首轮任务已通过正式接口取消。复测通过正式入口提交 `6a6037b0-d965-3261-9114-389cfcb6acf5`。

## 18477 正式入口复测

- 任务 `6a6037b0-d965-3261-9114-389cfcb6acf5`，运行 `att-1-a7138976-7382-4eda-bd83-498eaa7d2bfd`。真实 Cline 收到 9 次供应商 HTTP 200 响应。Java 于 10:07:13 提交阶段封存，计划 7,849 字节，SHA-256 为 `14517411751375deb31ba63f4409f43e87ba839a76e7455786acd4c377490ec1`，独立复核通过。
- Gateway Session `native-4535441a-1a01-4564-9df6-be2f423872a4`，原 Core Session `1796090769776_owp6l`，Epoch `3930f89e-5aa3-48a8-9b74-584d579a58b6`，轮次 `bf08e6a9-f28d-4c26-a648-27d8f7f9a71d`。原 Worker 留在 `PLAN_COMPLETED`，未撤销。
- 10:07:19 真实只读 MCP 工具 `container_runtime_supply_template_query` 成功返回。Java 此后进入 `NativeTemplateParameterService.runProposal` 并等待另一个 Native 子任务。线程栈和数据库显示两个子任务仍为 `RUNNING`，唯一 Worker 槽被原规划 Session 占用。该 MCP 查询返回后，原规划 Session 的供应商日志 SHA-256 仍为 `465128c321f86748eddbc38bdcb79bbea8f0263fb0d5149ab20115ade59d614f`。没有证据显示该回执进入原 Core，也没有发现该 Core 发起的新供应商请求。
- G001/G002 保持开放。本轮证明了正式 Java 阶段封存、实际模型响应及后续 MCP 查询，仍需将真实回执与模型工具调用 ID 绑定，并让原 Session 完成取数后的继续决策。未取得完整 Docker 或 InnoDB 报告、动态分支或 Worker 重启恢复证据。复测原 Session 保留在隔离环境，生产继续提供服务。

服务器 `stage-key-sync/` 保存运行证据。关键文件 SHA-256 如下。

| 文件 | SHA-256 |
| --- | --- |
| `phase-proof.json` | `808303a5e923f186762ed061c373582ab3fe529ceba7c46212a704222db51b53` |
| `mcp-step.log` | `b22c2649a7ba1b4a8896bedfdde2f5c8885141fe2f7d2893d7df34e27a97652d` |
| `agent-thread.log` | `116646d6fb61f160e772f5745cdaa07ab434b86cf30f60d53f818361ef083cec` |
| `coding-states.log` | `c1b32325a488977f1ab9f6e35b1f21da2b27d9a18a2b2d278fcb3a527f470a47` |

## 参数提议与原 Session 的执行冲突

提交 `e6342af00` 在 Native 参数提议和资产发现入口读取当前运行的已持久化规划检查点。原规划任务仍活动时，入口返回 `CLINE_TOOL_RECEIPT_CONTINUATION_REQUIRED`，在写提议输入和提交第二个 Native 任务之前结束该路径。Runtime 保留 MCP 成功记录和明确的未决原因。执行依据是任务范围和检查点状态。定向回归 12 项通过，Java 生成边界门禁通过。

复核 18477 首个原生规划 Session 的供应商事件日志，SHA-256 与上次记录一致。原 Worker 仍占唯一槽，18100 和 18477 响应 HTTP 200。为保留这次真实运行的原 Session，本轮未切换隔离服务。后续验收仍需让原 Core 发起可跟踪的 MCP Tool Call，将真实执行结果持久化并匹配该调用，再从同 Session 观测下一次真实模型请求与响应。
