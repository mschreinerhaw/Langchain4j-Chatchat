# OpenCode 分析交付 P0 现场复盘与候选验证

## 原始任务

- 2026-12-10，任务后缀 `…d2c31`，OpenCode 2.5.1，模型 qwen3.8-27b，报告配置 MARKDOWN_PNG。Runtime 任务从北京时间 16:04:09.402 至 16:43:34.523，77 次模型请求。
- 原生 SQLite `idle_outcome=succeeded`，Worker journal 于 16:42:38.151 写入 `turn.completed`。最终回答提及 Markdown 和 HTML，输出目录实存两份报告和四张 PNG。16:43:30.369 的 `delivery.selection.invalid` 记录拒绝，任务终态为 FAILED，Silo 无正式交付和已注册的报告文件。
- 十四份模型请求回执记录 CORE_DISCONNECTED，发生于 16:10:43 至 16:38:17，早于原生回合完成。Broker 在模型 HTTP 响应连接关闭时给该代理请求设置此错误码。这表示连接因何结束的观测边界，日志未证明关闭由网络、调用方取消或具体代理触发。
- 从停机 Worker 的数据库副本核对原生收到的首轮指令，SHA-256 为 `ca034f30d1f299ef33139336f714eb4c4fdbe9d195ab38618f0cadbe93b0f7ce`，其中只明确要求输出 UTF-8 Markdown 正文并放置关联图片。实际 Node 签名规则接受 md 与 html 两类文件作为 REPORT，同时只允许一个 REPORT。已投递的 Skills 含 Python 分析和绘图，现场目录无 report-generation。原始业务文本、原生指令和答复留在受控服务器，未写入 Git。尚未逐字节对比 Java 发送体与原生保存文本。
- Worker 固定镜像为 2.5.1 当时的生产镜像，`/usr/local/bin/python3` 为 3.11.18，pandas 2.3.3、Jinja2 3.1.6、Matplotlib 3.10.0、markdown-it-py 4.2.0。实际缺少 `markdown` 和 `tabulate`。这两项在后续已部署的 Worker 镜像中补齐。此次候选改动复用该镜像与报告 Skill。

## 保全与重放

在服务器受限目录 `/mnt/disk01/p0-delivery-replay.KD8UqK/` 保全了 13 份输出原件、逐文件大小和 SHA-256、SQLite/WAL 副本、原生任务指令及旧校验回执。只读原始 Worker。原件归档包为 `original-output.private.tgz`，SHA-256 为 `fa102cef84382c3fb22d2d631993256c538c9b59518f173dcccd15346f5d0e1a`。原始输出共两份报告、四张 PNG 和七份结果文件。其中结果目录没有纳入此任务的签名交付清单，因此只作为受控原件保全。

在无网络的独立 Linux 容器重放。同一工作区副本和签名规则，旧实现复现 `Deliver exactly one REPORT file in output/report/`。候选实现选出 Markdown 主报告，HTML 标为辅助原件，纳入四张 PNG，六个文件的摘要全部与原件核对一致。重放未调用模型或 MCP。此次重放验证了真实文件的发现、分类和摘要，还未把历史任务重新登记进平台 Silo 和用户资产库。

## 候选整改

按签名报告模式选择主报告，同一格式优先 `output/report/report.md` 或 `report.html`，其余路径按字典序决定。报告原件和主报告类型分别登记，现有路径、权限及摘要校验继续生效。Markdown 预览只显示实际引用且可用的 PNG，缺图标记部分完成。通过停止围栏独立保全报告和图表。通过已经授权、复核任务归属的原件下载接口读取 HTML，响应仍为附件与 octet-stream。原生完成回执和资产交付状态各自持久化。简单的候选报告数量冲突在确定性程序内处理。

Linux 定向回归通过 14 项，包含原件完整性、目录与链接限制、封存和归档阶段中断重试。Java 定向测试 73 项，72 通过、1 跳过，包含所有者校验、授权附件下载和报告选择。

## 发布门禁

18100 保持原运行配置。隔离候选 ROS5 可访问，现有测试身份认证失败，未完成该候选服务的真实模型和全链路 Silo 验收。生产历史任务的原件回挂、跨进程故障注入及完整状态矩阵仍待验收。按要求保留本地候选修改，未提交或推送。

## 后续展示规则

按用户修订的规则，原始任务重新离线重放。HTML 为优先入口，Markdown 和四张 PNG 保留，六项 SHA-256 与原件一致。聊天和数据探索优先预览 HTML，失败时使用已归档 Markdown。Java 保留授权与完整性校验，报告结论及引用的业务正确性由用户判断。前端定向测试 53 项通过，18100 未切换。


## 18100 部署

用户授权在 18100 部署 HTML 优先版本并自行验证业务任务。版本为 p0-html-first-a7313e00c93c。前端在部署服务器使用哈希一致的锁定依赖构建，Java 增量源码在同一服务器针对当前 API 包编译。OpenCode Broker 和 Worker 镜像均从生产基线重建。切换后，18100 首页、静态文件、登录配置、Broker 和执行器健康检查通过。已构建 Broker 使用原始留存产物离线复核 HTML 主报告及 Markdown 原件分类。

服务器部署回执和回滚入口位于 /mnt/disk01/p0-html-first-release.gPzIV9/。本次上线后未重新运行真实模型任务。
