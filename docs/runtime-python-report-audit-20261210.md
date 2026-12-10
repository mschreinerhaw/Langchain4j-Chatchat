# 18100 OpenCode Worker Python 与报告生成专项审查

验收日期为 2026-12-10（北京时间）。环境为 18100，OpenCode 为 2.5.1。测试只使用四行合成 CSV，计算并核对记录数 4、总和 42、均值 10.5。测试读取已发布模型 qwen3.8-27b 的真实供应商回执。

## 运行链路与根因

OpenCode 把模型编写的工作区 Python 文件交给原生工具 `runtime_python_execute`。该工具在当前隔离 Worker 内以 UID 10001 调用 `/usr/local/bin/python3 -I -B`，真实解释器为 `/usr/local/bin/python3.11`，版本为 3.11.18。`python` 也解析到 `/usr/local/bin` 下的同一解释器系列。任务工具的环境不包含用户安装路径，审查中未发现模型走到另一套 Python 来执行报告。

| 依赖 | 整改前 OpenCode Worker | 整改后 |
| --- | --- | --- |
| pandas | 2.3.3 | 2.3.3 |
| numpy | 2.3.5 | 2.3.5 |
| polars | 2.1.0 | 2.1.0 |
| pyarrow | 26.0.0 | 26.0.0 |
| duckdb | 2.0.0 | 2.0.0 |
| scipy | 1.16.3 | 1.16.3 |
| matplotlib | 3.10.0 | 3.10.0 |
| seaborn | 0.13.2 | 0.13.2 |
| tabulate | 缺失 | 0.9.0 |
| Markdown | 缺失 | 3.10.2 |
| markdown-it-py | 4.2.0 | 4.2.0 |
| Jinja2 | 3.1.6 | 3.1.6 |
| openpyxl | 3.1.5 | 3.1.5 |
| xlsxwriter | 3.3.1 | 3.3.1 |
| Pillow | 13.0.0 | 13.0.0 |

在实际固定的 Worker 镜像运行 `DataFrame.to_markdown()`，稳定复现 pandas 缺少可选依赖 `tabulate`。镜像中的 `markdown-it-py` 提供 `markdown_it` 模块，无法满足 `import markdown`。补齐的两个纯 Python wheel 通过构建代理下载，在镜像构建阶段离线安装。新增层使 Worker 镜像增加 1,002,272 字节。全量基础镜像与后续 Worker 源码构建共用同一依赖锁和报告自检。[tabulate 0.9.0](https://pypi.org/project/tabulate/0.9.0/) · [Markdown 3.10.2](https://pypi.org/project/Markdown/3.10.2/)

独立 MCP Managed Python Sandbox 经实际环境接口列出两条已发布的旧验收环境，均引用 `chatchat-python-runtime:3.11-v1.1`。MCP 服务连接的 Docker daemon 没有这个镜像，所以无法取得该 Sandbox 的真实依赖版本，本次保留原有 Workspace 和 Sandbox 配置。OpenCode 本轮执行和验收走的是已有全量 Python Worker。新版 Sandbox 的依赖锁已修复，旧环境换镜像及发布记录仍需独立验收。

宿主机上的 Fontconfig 能发现 Noto Sans CJK SC，当前 Worker 的 Matplotlib 只能直接枚举同一 TTC 的 JP face。SDK 沿用已内置字体，选择 Matplotlib 实际可用的 SC 或 JP face，导出时将缺字警告视为失败。

## 技能与报告配置

保留原 `report-generation` 的 Catalog 描述符渲染入口，以及原 Analysis SDK 的纯表格 `AnalysisContext.write_report`。在同一 Skill 中加入 `analysis_sdk.reporting`，支持 DataFrame 表格、图文分节、离线 Jinja2 模板、Matplotlib 中文 PNG、相对图表路径和 PNG 完整性检查。模型继续编写并执行自己的分析程序，报告模块只接收它计算好的结果。

原 Skill 分发同时按静态模式和普通 DATA_ANALYSIS 过滤原报告工具，导致任务拿不到确定性报告 Skill。修复后 OpenCode 的三种报告模式都能按原生方式发现该 Skill，Broker 只在首轮指出已选格式和 Skill 元数据。现有 Java 提示按 mode 分支，未发现同时命令生成 HTML 和 Markdown。Java 签名清单同时兼容保存任一种合格原报告，Node 的交付规则要求恰好一个正文。中间复测实际看到模型在默认模式同时写出 `report.md` 和 `report.html`，因此把单格式说明和 Skill 入口放进首轮任务。原有归档准入、授权和原文件读取规则继续适用。[OpenCode Skills 原生发现](https://opencode.ai/docs/skills)

默认 `MARKDOWN_PNG` 生成一个 `report.md` 和所需 PNG。用户明确选择 `HTML_PNG` 或 `HTML_JS` 时才生成一个 HTML 入口。SDK 的 HTML 模板本身是静态的，已有任务权限和交互交付方式适用于明确选择交互 HTML 的任务。

## 真实模型对照

各行使用同一份合成输入。qwen3.8-27b 对照与 qwen3.7-plus 的同题项使用原问题；两项能力验收补充了按原生 Skill 列表选择报告能力的说明。请求次数为实际发出数，Token 汇总供应商返回的用量。任务耗时取任务账本的开始及结束时间。超时样本包含已发出但未获得用量的请求。

| 环节 | 模型 | 请求 | 已计量 Token | Python 执行 | 任务耗时 | 结果 |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| 整改前，同题 | qwen3.8-27b | 18 | 321,374 | 5 | 198.3 秒 | 报告交付规则失败 |
| 仅补齐依赖，同题 | qwen3.8-27b | 25 | 367,745 | 5 | 189.3 秒 | 报告交付规则失败 |
| 补齐依赖并分发报告 Skill，同题 | qwen3.8-27b | 28 | 568,329 | 7 | 454.1 秒 | 工作区同时出现 Markdown 和 HTML，超时后取消 |
| 补齐依赖、Skill 与单格式提示，同题 | qwen3.8-27b | 32 | 642,010 | 5 | 459.3 秒 | 用 SDK 生成单一 Markdown 入口和 PNG，任务超时后取消 |
| 默认 Markdown + PNG，能力验收 | qwen3.7-plus | 8 | 58,499 | 1 | 58.6 秒 | 完成，Markdown、中文 PNG、浏览器放大及全屏、ZIP 下载和字节校验通过 |
| 显式 HTML + PNG，能力验收 | qwen3.7-plus | 10 | 77,633 | 1 | 64.6 秒 | 完成，只生成 HTML 入口，归档包及 iframe 中文图表解码通过 |
| 默认 Markdown + PNG，同题 | qwen3.7-plus | 32 | 346,130 | 2 | 212.7 秒 | 完成，Markdown、PNG、浏览器预览和 ZIP 下载通过 |

真实任务中 `run_report.py`、`run_analysis.py` 和同题验收中的 `main.py` 报告执行的工具耗时分别为 2.897 秒、2.859 秒和 2.972 秒，包含 Python 导入、分析和报告生成。在同一 Worker 内另行计时，以四行数据重复绘制图表、渲染并校验，热运行中位数为 PNG 144.7 毫秒、模板渲染及完整性校验 4.3 毫秒。整改前没有独立报告渲染计时，任务总耗时不能当成渲染耗时对比。本次同题对照未证明 qwen3.8-27b 的请求或 Token 减少。

Markdown 报告下载的 ZIP 只有 `report.md` 和 `charts/monthly_trend.png`，两份内容与授权读取结果逐字节一致。匿名读取 PNG 被拒绝。HTML 静态预览重开报告后验证了 iframe 内的数值及 PNG 解码。Markdown 图表标题、Y 轴标签和月份显示正常。

## 部署与验证记录

Worker 和 Broker 从生产运行的镜像按源码增量构建，在 18100 切换。Worker 保留 2.5.1 原生二进制和原 Python 工具接入。定向 Node 回归 76 项通过，Linux Skill 分发与权限测试 17 项通过，Analysis SDK 回归 11 项通过。Worker 的依赖、两种模板、中文 PNG 和损坏图片校验分别在构建以及无网络、只读、UID 10001 容器中通过。

- 源码提交为 `f2d9738e3`、`f9d78fb48`。
- Worker 摘要为 `sha256:4c5754c86660791042199a459b750eb62139c083d5e6a243c61f9bcbef546cf9`。
- Broker 摘要为 `sha256:10689596f6c46e06c96f718dd669ea0e96095304b6f14634813d4ff897bcfe03`。
- 服务器审计目录为 `/mnt/disk01/python-report-audit.8rubjZ/`，各次切换的回退入口及原镜像映射分别保存在该目录下的部署回执。测试产物、截图、用量和归档校验记录在开发工作区 `target/python-report-audit/`。
