# Runtime OS 图文报告改造与验收记录

## 配置与执行

会话的「图文报告 → 报告排版 → 图表输出」复用现有报告排版草稿。提交时通过 `reportPresentation.chartOutputMode` 进入 Native 任务配置快照。合法值为 `MARKDOWN_PNG`、`HTML_PNG` 和 `HTML_JS`。旧请求缺省使用 `MARKDOWN_PNG`。旧的显式 `renderer: composable` 设置继续选择 HTML 渲染器。正在执行的历史任务继续使用已签名的交付格式。

| 选择 | Agent 与交付要求 |
| --- | --- |
| Markdown + PNG | Markdown 正文和按需生成的静态 PNG。签名规则允许 Markdown 单独交付，也允许同目录下的 PNG。 |
| HTML + PNG | HTML 正文和按需生成的静态 PNG。预览沿用现有 HTML 隔离容器。 |
| HTML + JS | HTML 正文和所需的本地资源，保留原有交互式图表与可组合渲染能力。 |
| 关闭图文报告 | Native 分析通过既有 RESULT 行交付文本和结构化结果。普通问答路径使用文本交付。 |

报告模式指令同时作用于 Java 编译的 Native 分析目标和 Worker Skills 选择。静态模式提供现有 Python 数据分析 Skill 和可复用的 Matplotlib 画布及 PNG 导出方法。分析框架的可选交付检查可显式选择静态格式，只有签名任务声明 RESULT 时才需要提供结构化文件。静态图表使用沙箱配置的字体，图表类型按实际数据选择。自动图表和自动配图分别控制可选内容。通用 Coding 路径继续使用现有项目交付规则。

Markdown 模式下可选图表失败时，保留文字及可用图片并解释缺失。Agent 对明确要求但仍失败的图表在 Markdown 首行标记 `<!-- runtime-report-status: partial -->`，Runtime 将该产物按 `PARTIAL` 归档。完成门禁能校验已引用的文件，对模型遗漏且未声明的用户要求依赖上线验收发现。

## 归档与展示

例如 `![趋势](charts/trend.png)` 会解析为报告所在目录中的 `charts/trend.png`。交付校验检查 UTF-8 正文、相对路径、归档清单和 PNG 像素可读性。Markdown 报告图片采用 ASCII 文件名及子目录，无论图中文字使用哪种语言。支持文件名相同的不同任务或交付版本，投影匹配同一任务、运行与交付版本。图片通过现有授权资产接口读取，以浏览器本地 Blob 渲染。

会话和数据探索使用 Markdown 图文预览。正文、表格、公式、代码块和内嵌 PNG 由平台渲染。图像可等比预览、单张下载、放大及全屏。下载图文 ZIP 使用鉴权接口 `GET /api/v1/interactions/user-assets/{id}/markdown-zip`，包含 Markdown 及已引用图片，保持相对目录。现有 HTML 在历史会话中仍按 HTML 识别。运行时报告复用 Silo 的现有资产、对象版本和权限模型，无数据库迁移或额外存储租户。

任务监控展示报告模式、已校验的 PNG 数、产物校验与归档状态，并复用现有请求次数、Token 和总耗时。候选分支也直接读取任务的 Agent 引擎。缺少独立数据分析、绘图和报告撰写计时的任务显示「未记录」。

## 验证与发布门禁

| 验证 | 结果 |
| --- | --- |
| Web 单测 | 79 项通过，涵盖会话配置、历史报告渲染、双图内嵌、公式和数据探索。 |
| Web 构建 | 通过。 |
| Chrome 组件烟测 | 真实 Chrome 展示两张本地 Matplotlib 生成的 PNG，验证位置、宽高比、放大、全屏、单图下载及公式。图片请求在测试中拦截并返回本地文件。 |
| Cline 基线 Java 定向回归 | API 模块 64 项，62 通过、1 失败、1 跳过。另有公共模块 6 项通过。归档、路径隔离、ZIP、模式验证和未知证据引用拒绝通过。 |
| 双引擎候选 Java 定向测试 | API 模块 18 项及公共模块 6 项通过。 |
| Cline Node 定向回归 | 30 通过、2 跳过。 |
| 双引擎候选 Node 定向回归 | 23 通过、2 跳过，包含 OpenCode 原生事件、Session 转录和回环鉴权。 |

Cline 基线剩余失败为 `validatedAnalysisRetriesUploadBeforeReplayingCoreWithoutResubmission`。原始提交 `7e48d13a9` 也出现相同失败。平台在该用例中于上传前读取了 Core 日志，测试要求为零。基线中同时失败的未知证据引用校验在当前 Cline 代码中通过。

浏览器烟测、PNG 样例和日志位于开发工作区的 `target/report-mode-smoke/`、`target/report-mode-web-build.log`、`target/report-mode-maven-final.log` 和 `target/report-mode-opencode-maven.log`。这些样例为本地测试数据。

候选服务器 SSH 非交互认证被拒，本地 Docker Engine 不可用。真实 Web 提交、Cline/OpenCode 各自的 MCP 授权与上传文件回归、跨 Worker 恢复、三种模式的多模型对照、真实模型报告样例、HTML 离线回归和镜像构建尚待验收。独立工作台文件详情暂沿用 Markdown 源文件预览。Markdown 图文 ZIP 已定向验证，图文 PDF/Word 与已有 HTML/PDF 导出尚待真实回归。当前候选分支用于隔离验证。18100 本次未部署，也没有本次发布的镜像或生产验收记录。
