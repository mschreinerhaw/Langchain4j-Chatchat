# Runtime OS 1.4.0 源码发布

发布日期为 2026 年 12 月 11 日。此版本覆盖自 `v1.3.4.1` 以来的变化。OpenCode Worker 版本为 **2.5.1**，国都智策 Windows 客户端源码版本为 **0.1.10**。

## 更新内容

- **OpenCode 原生执行**。将 OpenCode Worker 升级到 2.5.1，完善原生 Session 续接、子会话归属、转录分页和停止对账。模型的终止帧已送达时，保留完成回执，准确记录后续连接中断。
- **实时分析展示**。业务会话、数据探索、Python 复用等入口实时展示模型输出、工具进度和阶段性分析。运行日志滚动显示，历史会话保留已交付成果。同一最终答复只展示一次。
- **Java 授权取数**。批量模板执行复用已确认的缺参结果，快照按实际交付记录核对行数。恢复财经 Agent 经授权调用 `web_search` 的路径。
- **可复用报告生成**。OpenCode 可使用共享 Python 运行环境和报告 Skill 生成 Markdown、表格和 PNG。分析默认采用 Markdown 加 PNG，并支持显式选择 HTML。交付可归档多份合法文件，优先展示可用 HTML，必要时回退到 Markdown。预览异常时保留授权下载原件的能力。
- **60 分钟收尾与统一降级**。执行到期后确认 Worker 停止，优先复用已核验的报告。缺少可交付结果时，可由默认模型在原会话提供有限答复。后台保留原始失败原因和执行状态。用户主动取消及权限拒绝沿用原有控制。
- **Windows 业务工作空间**。支持工作账号登录、企业 HTTPS CA 自动下载和校验、与 Web 共用的业务界面，以及 Windows 安装与卸载。顶部「关于」菜单展示 ApexSoft 版权信息和官网入口。

## 升级说明

- 从 `v1.4.0` 源码按现有[生产源码构建流程](../deploy/docker/production/README.md)构建。GitHub Release 提供源码 ZIP 和 tar.gz，Windows 安装包和生产镜像按各自的发布流程交付。
- 升级已有数据库时，按数据库类型应用 `V20261210_01__agent_analysis_deadline.sql`，确认任务账本已有 `analysis_started_at` 和 `analysis_deadline_at` 字段。迁移脚本位于 [PostgreSQL](../database/migration/postgresql/V20261210_01__agent_analysis_deadline.sql)、[MySQL](../database/migration/mysql/V20261210_01__agent_analysis_deadline.sql)和 [H2](../database/migration/h2/V20261210_01__agent_analysis_deadline.sql) 目录。
- OpenCode 版本以实际执行任务的 Worker 镜像为准。生产切换前核对 Worker 固定镜像及 `opencode --version`，保留切换前的镜像 ID、部署配置和数据卷。

## 验证范围

- 已完成 OpenCode 2.5.1 的原生 Session、SSE、Shell、Skill 及重启续接验证。18100 的联机验证覆盖真实 OpenCode 任务、Python 计算、会话回读与 Web / Windows 最终答复一致性。
- 统一收尾已通过 18100 的 100 秒真实 OpenCode 缩短时限验收，覆盖原报告复用、默认模型兜底和会话刷新。完整 60 分钟及 T01–T25 正式发布门禁仍待补齐。详见[缩短时限验收记录](testing/runtime-analysis-closeout-short-18100-20261211.md)。
- Windows 0.1.10 已实测点击顶部「关于」打开版权窗口。部署镜像、安装包与源码标签有各自的发布记录。
