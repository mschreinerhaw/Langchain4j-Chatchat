# Runtime OS 双引擎第三阶段验收记录

日期 2026-12-08。开发工作树为 `work/runtime-p0-efficiency-20261207`。当前状态为候选实现与本地验证。18100 保持原有 Cline 服务。代码尚未提交或推送。

## 当前实现

- Java Native Silo 可在开发开关启用时签发绑定 OpenCode 的任务授权。已有 Cline 配置保持默认选型。治理入口和 Executor 必须分别启用对应候选配置，OpenCode Worker 须使用单独的固定镜像 ID。
- Worker 复用现有 Native Silo 授权工作空间、只读输入挂载、共享 Skills、模型请求代理和产物审查接口。OpenCode 使用独立 Profile、原生 Server 和受认证的本地控制链路。OpenCode 的代理权限仅允许该任务的模型请求。Python 由 Worker 内部的本地 stdio 工具提供，不授予业务 MCP 能力。
- OpenCode 原生文本与工具事件可以进入现有 Native Silo 事件投影。模型用量仍由既有供应商回执链路结算。候选版本没有新增估算 Token。
- 对已封存的完成轮实现了基于原生 Session ID 的续问恢复路径。旧 Worker 必须有停止证明，所有者、授权输入、模型路由和会话绑定均需匹配。只恢复 OpenCode 数据库与 WAL 和经校验工作空间。新 Worker 读取旧原生 Session 状态。
- 中断执行中的 OpenCode 原生任务恢复、运行失败后的部分产物发布、真实 Worker 下的磁盘硬限额和双用户安全隔离仍待实现或验收。当前候选能力限于本地工具任务和已完成轮的续问路径。

## 构建与验证

| 检查 | 结果 |
| --- | --- |
| Native Worker 镜像 | `runtime-os-native-opencode:phase3-executor` 构建成功，镜像 ID `sha256:6a8b7e4e54a2697c9f1c8d821a65e4d7823d0b08960cc999332ea966e71b1bcf`，镜像总计 4,211,796,480 字节 |
| 官方 OpenCode 发布包 | v2.4.5 Linux x64，经指定代理下载，构建时校验固定 SHA-256 `51a439e5522d4dd05c2ac8e97cf3cfddeffdc3d4116f644acb901741d940fdff` |
| Linux 授权与恢复单测 | 16 项通过，包括固定 Worker 镜像选择、只读输入挂载、跨引擎拒绝、原数据库保留及拒绝不同所有者或模型路由 |
| Java 自动化 | Native Silo、交付投影、模型目录和 Cline 回归共 63 项，62 项通过、1 项原有跳过。两项修复后的 Cline 交付原断言通过 |
| Java 包 | 本地 Maven 包构建通过 |
| Node SDK Worker | 271 项测试通过 |
| 业务硬编码审查 | 0 项候选 |

可复现安装脚本为 `scripts/build-native-opencode-worker.sh`。它按指定的既有 Python Worker 镜像 ID 和官方 OpenCode 归档构建候选。发布文件可经 `OPENCODE_RELEASE_PROXY=<release-download-proxy>` 下载，镜像构建阶段禁用构建网络。没有修改服务器全局代理配置。此次没有重复独立 OpenCode 原生协议探针。 [OpenCode v2.4.5 官方发布](https://github.com/anomalyco/opencode/releases/tag/v2.4.5)

## Cline 历史五项失败

原基线复现证据位于独立 `.codex-tmp/runtime-dual-engine-baseline` 工作树。现有生产进程入口为 `governance-server.mjs` 和 `worker-executor.mjs`。

- 三个失败来自早期 `business` 实现的业务验收、初始工具目录和部分交付断言。该服务有单独入口，当前生产 Native Silo 入口没有加载这些实现。
- `analysis-evidence-mcp.test.mjs` 导入已不存在的 `catalogSearchToolName`，测试在收集阶段失败。生产使用该模块的现有证据工具和回执解析，未发现调用已移除的符号。保留原断言，现有证据工具的正式环境回归仍需补做。
- `professional-report-review.test.mjs` 导入不存在的审查模块。仓库检索未发现生产入口导入该模块。相关历史图文报告能力仍需实测。
- 五项失败均保留，不能据此确认 Cline 的完整功能已经回归通过。

## 正式隔离环境与发布

- 服务器外层 Docker 数据目录在 `/opt/docker`。隔离 Native Daemon 数据目录位于 `/opt/analysis-round3-20261205/native-daemon/data`。隔离 Daemon 的内存、进程数、CPU 配额能力为真。Worker 存储挂载使用 XFS `noquota`，目前没有单任务磁盘硬限额的通过证据。
- 首次构建前根分区可用约 4.2 GiB，`/opt` 约 9.3 GiB，`/mnt/disk01` 约 32 GiB。基于已有 Worker 基础层的单次候选构建完成后，`/opt` 约 8.9 GiB。该测量不覆盖把整张候选镜像导入隔离 Docker Daemon、API 候选上线及完整生产回滚的叠加峰值。
- 正式隔离环境没有启用本次候选。真实 Web 模型任务、模型驱动 Python 与 JSON、PNG 交付、三轮追问、跨 Worker 真正接续、双用户安全隔离、网关失败下的归档和监控均未通过验收。这些项目和现有 Cline 实际任务回归属于发布门槛。
- 本次没有新增同条件真实业务结果。Cline 和 OpenCode 的本次业务准确率均记录为未经独立验证。
- 18100 与 18101 没有部署本次版本。生产回滚镜像和业务卷保留。本次无生产变更需要回滚。
