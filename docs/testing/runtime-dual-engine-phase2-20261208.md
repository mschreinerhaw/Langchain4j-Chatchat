# Runtime OS 双引擎正式集成与发布验收记录

日期 2026-12-08。开发工作树为 `work/runtime-p0-efficiency-20261207`，对照基线为 `650a24e48`。当前状态为开发与隔离预检，正式平台端到端验收未完成。

## Cline 交付基线与修复

| 原断言 | 原因和影响 | 修复和结果 |
| --- | --- | --- |
| `nativeAnalysisCannotPublishAReportWithAnUnknownSnapshot` | Native 分析的候选报告预览未接入已有快照引用校验。Markdown 或 HTML 可以带不可归属的显式快照引用完成交付 | 从授权冻结输入及附带的哈希校验索引建立允许的引用清单。对已核验文件哈希的候选报告执行现有证据准入。原断言通过 |
| `validatedAnalysisRetriesUploadBeforeReplayingCoreWithoutResubmission` | 已有可信节点校验的旧分析任务被排除在交付优先路径之外，Silo 暂时不可用时仍会在产物接收前读取 Core 事件。封存日志中的非 Python 进程记录还会重复进入单事件归档 | 已校验的分析交付先重试上传和文件完整性核查，再回放需要计量或展示的事件。保留封存日志和 Python 执行计量。重复上传前无额外 Core 回放，原断言通过 |

两项未修改基线复现证据保留于本工作区 `.codex-tmp/runtime-dual-engine-baseline/chatchat-api/target/surefire-reports/`。相关 Java 回归 59 项，58 项通过、1 项按原有条件跳过。Cline 原生执行循环与上下文管理源码未修改。

Cline 原生 Node 套件共 263 项，227 项通过、31 项跳过、5 项失败。原基线共 262 项，226 项通过、31 项跳过，并复现同样的 5 项失败。失败覆盖 evidence MCP 测试文件、旧业务适配器中三个断言及缺失的专业报告审查模块。增加的一项签名授权边界测试通过。业务硬编码审查候选 0 项。

## OpenCode 适配器与环境预检

- 原生启动器验证 OpenCode 版本，使用仅限回环的随机端口和私有任务 Profile，凭据保留在控制进程内存中。进程环境采用显式字段，启动日志中的口令不出现在测试输出。启动器需由隔离 Worker 提供可信挂载与生命周期。
- OpenCode 当前任务需在原生 Session 的记录中出现相同消息 ID。恢复要求原生 Session ID 匹配，并由执行器提供原 Profile。Node 停机的分离只退出观察。用户取消或失败需确认容器停止后才能归档和结算。
- Native Node 与 Executor 验证签名授权时拒绝把显式 OpenCode 任务分配到 Cline。现有 Native Silo 的 OpenCode Worker 适配、Python 调度、供应商回执及归档尚未贯通。
- `coding-agent-node` 271 项测试通过。Windows 原生探针通过了 Session 幂等、SSE、Skill 激活和同一 Profile 内的进程重启。此探针排队消息而不触发模型推理。
- Linux 二进制归档通过官方 SHA-256 校验。第一次在独立无网络容器运行探针时，受限身份的 Python 成功读取只读输入并生成 JSON，确认仅有回环接口、有效 capabilities 为零且启用 no-new-privileges。JSON 的 SHA-256 为 `420c5756d42ff797279777699843c67e7cd292bcc1168bcbb4c797ea24c0d1f0`。直接运行 OpenCode 版本命令时尝试在只读的默认 HOME 写日志，启动失败。后续探针通过私有 Profile 启动器为版本检查和原生服务同时配置可写目录。 [OpenCode v2.4.5 发布](https://github.com/anomalyco/opencode/releases/tag/v2.4.5)
- 服务器下载官方发布文件时，在下载命令中显式设置 `--proxy <release-download-proxy> --noproxy ''`。代理请求返回 HTTP 200。首次经代理传输在约 80 MB 时遇到 75 秒超时。以 300 秒总时限重试后，完整下载 133,365,866 字节，官方 SHA-256 `51a439e5522d4dd05c2ac8e97cf3cfddeffdc3d4116f644acb901741d940fdff` 校验通过。此设置仅作用于发布文件下载。
- 使用已校验的 Linux 二进制和私有 Profile，在无网络、只读根文件系统、非 root 且无 Linux capabilities 的临时容器中，通过原生 Session、Session 级 SSE、平台 Skill 激活、消息幂等和原生服务重启后读取同一 Session 的探针。本次结果覆盖容器预检。正式 Executor 调度和模型驱动的 Python 作业仍待验收。

## T1–T14 端到端状态

| 场景 | 当前证据 | 发布验收 |
| --- | --- | --- |
| T1–T4 问答、Python、JSON、PNG | OpenCode 原生协议和容器 Python 分别有局部证据 | 待真实模型驱动的正式任务 |
| T5–T6 连续追问、复用程序 | 原生消息幂等和同一 Profile 重启 | 待三轮具备真实上下文的任务 |
| T7–T8 主动取消、隔离 Worker 恢复 | 取消和观察分离的适配器自动化回归 | 待正式 Executor 停止和跨 Worker 持久化 |
| T9 跨用户权限 | 签名绑定单测和受限容器预检 | 待两位平台用户的快照、Session、产物与 MCP 验收 |
| T10 模型管理切换 | 模型配置与现有发布流程的本地测试 | 待正式调度与历史 Session 验收 |
| T11–T13 产物、网关异常、用量 | Cline 基线修复已通过回归 | 待 OpenCode 真实归档、错误路径和供应商计量 |
| T14 真实业务分析 | 无本次正式双引擎对照结果 | 业务准确率未经独立验证 |

## 18100 和回滚基线

18100 未部署候选版本。SSH 读取到生产入口和相关服务均为 running。生产镜像记录用于发布前复核，未复制远端凭据或改写 Compose 配置。

| 组件 | 线上镜像 ID |
| --- | --- |
| Gateway | `sha256:dc73b49f5124cf2ee538dfbdfbd121f0b4ccdcb20fea30f3a81bd477c02e2bb5` |
| API | `sha256:8ab9283c4e0f34a850d435f0b4fb17e254f6ae84d523f40a203777abf14383c5` |
| MCP | `sha256:4a5d8945b60594dbe63838bc95418dcc34880010f61656967d6cb56aedd00ea6` |
| 集成 Node 与 Executor | `sha256:d46dc6712e44197ad75e0f2bbd0887b9e1b3cf648e4257aa1141a5f57f70397d` |

回滚触发条件为隔离、生命周期、交付或业务可用性回归。候选版本部署前需要保留当时的 Compose 和环境引用，并确认上述线上镜像和数据卷可用。若候选回滚，先停用 OpenCode 配置并处理该引擎的活动 Session，再按保留的 Compose 配置与镜像恢复服务，核对网关及 Cline 历史任务下载。当前无候选变更需要回滚。

本次检查时 `/opt` 可用约 9.3 GiB，根分区约 4.2 GiB。临时容器预检使用独立目录及容器名称。生产卷和回滚镜像保留。
