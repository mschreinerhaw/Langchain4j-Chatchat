# Runtime OS 双引擎第五阶段候选验收

日期 2026-12-08。工作树 `work/runtime-p0-efficiency-20261207`，基线 `650a24e48`。真实 Web 验收在独立候选环境执行。发布状态以本文最后一节为准。

## 候选环境

- `/mnt/disk01/ros5` 承载独立 Docker Daemon、PostgreSQL、Worker 后备文件系统及 Silo。HTTP 验收入口经 SSH 转发访问。候选容器使用 `ros5-` 名前缀。
- 原候选镜像 `runtime-os-native-opencode:phase4-bounded`（`sha256:8886fb0f8a79365a01fc94ec457259d7bb65ef10f84daf63717e90cd02742a34`）已导入独立 Docker Daemon。从该镜像补充文字回执和 Python 监控回执后的镜像为 `runtime-os-native-opencode:phase5-python-receipts`（`sha256:e020657fc942ee3c3b7dcdf0fbf2ab4c01a090273a3b3c31225c0847541d7d80`）。OpenCode 原生版本为 2.4.5。
- 归档迁移保留 Silo 版本 ID。对隔离数据卷的 20,481 个文件在复制前后及候选目标上核对 SHA-256。候选归档目录为 `/mnt/disk01/ros5/archive-versions`。迁移后 W04 历史文件通过真实浏览器再次预览和下载，SHA-256 相同。
- W02 两次使用旧隔离模型中转的任务各收到 12 次 HTTP 429，均无 Python 回执。根据已有中转脚本和受保护配置，为候选环境恢复同一真实 qwen3.7-plus 上游，保留有限请求预算。通过网页发布候选模型连接后，成功取得真实上游 HTTP 200 和供应商用量回执。

## OpenCode Web 任务

| 场景 | 平台任务 ID | 原生 Session ID | 结果 |
| --- | --- | --- | --- |
| W01 问答 | `native-01f3c67f399bb976bc9d4753a201c12e158f10ae45b24f576ade61a71b627ea4` | `ses_d865552f1bc023441fc7b1d2e90db15e` | 完成。成功供应商回执为输入 1,672 Token、输出 294 Token。另一次请求收到 HTTP 429，用量未知 |
| W02 自主编写并运行 Python | `native-2100dedaecdfbf7e1d633939d614a6ef6f84f7f1e4f6fb227a193db9f41a928d` | `ses_04fdaef5f34cc517e5f580e34599aac4` | 模型生成并执行 `calculate_factorial.py`，原生工具记录退出码 0、stdout 包含 40320、stderr 为空。Silo 接受源码 |
| W03 Java 授权及冻结输入 | `native-00ad925bcfc02727f99130a39bf83e53caf3a863f113ec32fa0611f19aaccc9f` | `ses_05a0ed621e255d20d4646f8e4ff05ece` | 从网页选择已授权的测试资产 `events.csv`。Java 冻结输入后由 Worker 读取，完成文字回复 |
| W04 Python、JSON、PNG 和文字结论 | `native-d68f9972c8232e8d9894588f560f30ffe7b18094e4fb6358bfb4e26554c04071` | `ses_9b35894fd58a8040ecc970cd2caac4bf` | 模型运行 `analysis.py` 并交付两份源码、两张 PNG、JSON 和文字结论。主程序、JSON 和 PNG 经 Web 逐项验证 |
| W05 第二轮 | `native-6e2a3485e5a17f523d9cafe11a6b90882428a75ea9300fd3ef89f71ba5986809` | `ses_9b35894fd58a8040ecc970cd2caac4bf` | 新 Worker 恢复同一原生 Session，修改并运行 `analysis.py`，交付已归档。监控记录 Python 1 次、退出码 0 和独立 stdout、stderr 资产 |
| W05 第三轮 | `native-651aa6187a4192d2a8307388a4ebeba43b68a7a48f2905c8d5186a6c7cf65dcf` | `ses_9b35894fd58a8040ecc970cd2caac4bf` | 再换 Worker，沿用同一原生 Session 和数据，修改源码、JSON、PNG 后归档。监控记录 Python 1 次、退出码 0 |

W01 首次任务 `native-21286f97f37a347f3e24b34161d7edb882350cf168789aa2484083f04bc9bffc` 已取得模型文字，原生完成事件的文字字段为空，Java 以 `OUTPUT_CONTRACT_VIOLATION` 拒绝交付。同一受控 Session 的原生实时事件补齐回执后，W01 重试通过。W02 两个限流任务分别是 `native-36a6b5aeff4e3cdb68aeeb3ad09fb1ec7c283624b742223975eaaf0805fd0d3c` 和 `native-830831a2083e98e82ff9d327e816e6cb14115b49138fb525c33c743963b6dcef`。

W04 和 W05 两个续问使用的 Worker 分别为 `bc76bc01-8925-45c2-9ab4-ed7c88726252`、`a800352e-a228-4e8c-928d-a1cc73deadf2`、`838aa974-f5cd-468a-a0f2-7003f7b1902d`。三份真实原生库保留相同 Session ID，用户历史分别为 1、2、3 条。按任务读取的冻结输入 `events.csv` SHA-256 均为 `ef4066032c5bcaabdaaae624f9de0b0152e05c4eb2ad464c96b24f20893a4340`。历史 W04 正式文件在续问及 Silo 切换后仍可用。这个结果覆盖已停止的前序 Worker 向新 Worker 接续，运行中断点恢复单独验收。

W06 重启候选 Node Broker 后，从 W10 的完成态 OpenCode Session 提交新一轮 `native-a1093bdef239aa7017f245d47d3433d805ad6c476991b29d127e6fdc3f7bf872`。新 Worker 保留原生 ID `ses_6b09b540364298201e3887ab25de9615`，实际运行修改后的 `analysis.py`，Python 退出码 0，交付归档。

W06 运行中断测试 `native-b4dce8d737f9def27b68786944250da2ac4c1070a04f34eeb669050c3293e787` 在容器内确认受控 Python 子进程正在运行后，终止候选 Worker `015e5d6c-7848-48f2-b167-58f229f84f0a`。容器 PID 归零，平台状态为 `FAILED / EXECUTION_FAILED`。使用同一任务显式请求恢复返回 HTTP 409，注册表只有原 Worker，原生 Session `ses_ccf54267de6aff1e65e6733b6692eb43` 未恢复。证据为 `/mnt/disk01/ros5/proof/worker-interruption.json` 和 `worker-resume-attempt.json`。

### Silo 回执和浏览器文件校验

W02 Silo 清单 SHA-256 为 `acf28def15a5585f152645a8f5a86f72561caa3d1feb1b01bbb6d7d98cb4266f`。接收状态为 `PASSED`。W04 清单 SHA-256 为 `c4e2d0de12214813a9c49fc2b37ae64bfd18569bf85e1f194082da8c665a25aa`，接收状态为 `PASSED`。

| 核验文件 | 字节 | SHA-256 |
| --- | ---: | --- |
| W02 `calculate_factorial.py` | 434 | `276811c4875f90c3d204e6b1e951919a5bd9a97f0470ee969b5148e081f310bd` |
| W04 `analysis.py` | 7,086 | `d6f1f9bfe9d97e234ab2e63982d9ec49525f3ec35749726ba9501803d3b07dc7` |
| W04 `group_frequencies.json` | 657 | `779724fbf1a217b3c5e2871a0bb7815a04d97febbb5547824b5d4bcea441b870` |
| W04 `group_frequencies.png` | 30,268 | `9e26f6f21ee1e6b3294e69d43db3086b7947ee02ba8f1370ebe78aa67f32c825` |

W04 是候选数据及技术交付验收，业务结论标为未经独立验证。旧隔离 MCP 中心的调用日志仍有凭证解密 `Tag mismatch`，新鲜业务取数未验收。

## 隔离与资源证据

- 正式 Native Silo Web 任务 `native-cc0abe93cfe95e80865482519d3db9fb67147a87423bb1c38e19d72bc6c2f140` 使用 Worker `be2810e8-25d4-4258-8999-da81747d4d69`。容器内部 UID 10001 在实际工作区写入 999,084,032 字节后收到内核 `ENOSPC`（errno 28）。文件系统容量为 1,020,702,720 字节，撤掉测试文件后恢复了可用空间。证据文件为服务器 `/mnt/disk01/ros5/proof/disk-worker.json`。
- 临时移除候选 Executor 受限存储配置后，真实网页提交 `native-27260b69c642f5a27c55f2a5895325bad0ed05309ee842a98a9b98a0fbf52928`。Broker 启动状态为 `START_FAILED`，没有分配容器。验收后恢复候选配置。并发上限为 1。
- W07 使用两个真实候选平台账户，给测试账户配置候选独有的接口访问权限。资产拥有者能读取快照、会话、监控和产物。另一账户的跨用户快照返回 404，会话、监控、预览和下载返回 403。另一账户上传自己的资产成功，HTTP 200。
- 正式 OpenCode Worker 启用只读根文件系统、只读授权输入、禁用容器网络，实测内存上限 3 GiB、CPU 上限 2 核、PID 上限 256。进程及 Workspace 回收状态需结合取消测试记录。
- 在已分配的正式 Worker 内以 UID 10001 核对操作系统权限。Supervisor 配置及进程环境不可读，宿主候选目录不可见，授权输入禁止写入。路径穿越、符号链接和子进程均无法读取受保护配置。业务 MCP 网络地址不可达，本地桥的 MCP 请求返回 403。证据位于 `/mnt/disk01/ros5/proof/worker-isolation.json`。

W08 任务 `native-3b416ae68146cc02170830cfdabe39766dbfd4e029f6b34ef7176e16c30a9b69` 在收到受控 Python 调用事件后通过 Web 取消。平台返回 `CANCELLED / CANCEL_REQUESTED`，原生 Session 为 `ses_ac11eea3c15c55bc770a616adcfb9f5e`。Worker `8eac1853-5863-4492-8aeb-c79540d94bc3` 的容器退出，PID 为 0。Workspace 仍有 `w08_task.py` 和 `output/result/w08_status.json`，平台状态为 `NOT_ARCHIVED`，Silo 无归档回执。取消后部分产物交付未通过，服务器证据为 `/mnt/disk01/ros5/proof/cancel.json`。

## 引擎路由和 Cline 回归

W09 在模型管理页发布独立 Cline 配置，和之前发布的 OpenCode 配置共同使用真实 qwen3.7-plus。Cline 问答任务 `native-b35c7d255a1b38b8fddaaaca53b599f109b2c1a6184bc53a0dcd095178a7cc2d` 成功，同一请求 ID 重发返回原任务 ID。Web 追问任务 `native-4e239444afb8f9df6893ed118359be55668c205589e28a0404329670555fa679` 成功。两个任务使用不同 Worker 和相同的 Cline Session `1796711894984_wnky3`。OpenCode 和 Cline 分别由签发任务的引擎配置路由。

## W10 真实历史业务冻结快照

通过 Web 选择同一份授权 MySQL 表容量历史快照 `MYSQL_TOP_TABLES_SIZE` 及其来源说明。50 条真实快照记录的 SHA-256 为 `9eef16f6cc022ac18149edc5612b8e62eb7158226aa3ef95c4cd3681db748e04`。两种引擎自主编写并执行 Python，完成文字、JSON 和 PNG 交付。两套制品在本阶段独立 Silo 上逐项浏览器预览及下载，下载哈希与平台登记一致。

| 引擎 | 平台任务 | 原生 Session | 执行 | Silo 清单 SHA-256 | 独立业务核验 |
| --- | --- | --- | --- | --- | --- |
| Cline | `native-d5e0af2ee30fa2a399966a47320bc5c633e6b4d7c7a5c7daa4d0a85ed07cec38` | `1796712090503_u236w` | 完成，6 条 Python 执行回执 | `c3e26e72f2a938a531b24a99fcbd0b69e09fa1311b82deabd7cabb5fd7cafa29` | 50 条排名及 6 项汇总通过 |
| OpenCode | `native-8904ca6fe38e21223466191900c88913e21fc6bb089d0c6bfb0703943714d860` | `ses_6b09b540364298201e3887ab25de9615` | 完成，1 条 Python 执行回执 | `a7dc13cac5c83c269562081e5f9e144316d1fe17507985fd86eee3f81892d084` | 已交付的 20 条排名及 6 项汇总通过 |

独立检查在任务归档后读取同一份授权原始快照，对照排名顺序、表和库计数、容量及行数。文字研判、异常解释和图表解读未经独立验证。核验结果保存在 `/mnt/disk01/ros5/proof/business-numerical-check.json`。W10 使用已冻结的真实历史业务快照，实时 MCP 授权取数链路需要单独验收。

## 服务器资源

现场采样显示根分区可用 4.2 GiB、`/opt` 可用约 33 GiB、`/mnt/disk01` 可用约 57 GiB。候选独立 Daemon 持久数据约 4.2 GiB，版本化 Silo 约 143 MiB，候选 PostgreSQL 约 297 MiB。清理本阶段废弃的逻辑复制和临时基础包，释放 458,698,752 字节。现有生产卷和可用回滚镜像没有参与清理。数值来自现场采样，生产部署与完整回滚所需峰值仍需在发布前核验。

## 自动化及发布

- SDK Node 套件 271 项通过。Cline 原生 Node 套件 266 项中 229 项通过、32 项跳过、5 项历史基线失败。失败文件及原断言保持。五项名称与[第四阶段基线记录](runtime-dual-engine-phase4-20261208.md)一致。
- Java 最终针对模型目录、授权分析桥、Silo 交付和 Native 能力执行 71 项，70 项通过、1 项原有跳过。Web 生产构建通过，业务硬编码检查为 0。
- 取消后的部分归档缺口和运行中断后的同 Session 恢复失败均触发发布门槛。当前尚无第五阶段发布提交。未推送，未更新 18100 或 18101。只读巡检结果为 18100 首页 HTTP 200、18101 根路径 HTTP 302。候选数据库和历史留存用于继续验收。
