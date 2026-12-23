# Langchain4j-Chatchat Analysis SDK

在 Native Cline 任务根目录运行 `python -m analysis_sdk`。使用 `--dataset <数据集引用>` 查看字段、类型、空值数及证据。SDK 使用 Runtime OS 已授权并交付的数据。外层清单绑定对象版本，SDK 核对业务清单和读取的数据文件的摘要、大小及行数。

## OpenCode SQL 计算回执

在同一任务的同一个 MCP 进程内，查询和探索工具可以复用已完成的只读查询。每次仍按当前授权清单解析输入并验证快照。缓存键包含清单摘要、输入摘要、完整查询参数及临时或交付模式。只有受支持的稳定 SQL 且未指定输出路径时才尝试命中，命中前还会核对结果文件大小与 SHA-256。显式输出继续遵循独占写入规则。回执缓存与数据帧共用有界内存，进程结束或条目被逐出后不保证复用。

`computation=computed` 表示已执行计算，`reused` 表示已核验并返回原结果。仅当 `previewComplete=true` 时预览包含所有结果行。状态工具的 `pastQueryReceipts` 最多保留最近三份小摘要，字段名最多展示 12 个。摘要反映生成时的观测，不能用作当前文件可用性或业务正确性的证明。文件访问和跨任务恢复仍须经过原授权路径。

Coding 执行指标按回合内工具调用 ID 去重，汇总成功计算、重复请求复用及已计量输入 Token。未计量请求不会被当作零成本。不同 SQL 的业务等价性、模型复核意图和脚本内的计算次数均不在统计范围。

### 在追问中发现计算成果

- 同一任务的状态工具可以跨 MCP 进程恢复最近三份小型查询摘要。恢复时对照挂载清单和文件身份，再核验结果 SHA-256。输入清单超过 32 个文件、结果文件超过 2 MiB 或摘要超过 1536 字节时不保证可恢复。摘要中的 `outerSelect` 仅描述外层 SELECT 的分组、筛选、截取和可识别的直接聚合。它无法证明内层过滤条件、业务口径或数据范围一致。
- 本轮未上传新附件时，之前的原始附件与当前可用成果均可供模型选择。独立编程任务使用的原始上传文件必须仍归当前用户所有、可用且与冻结摘要一致。
- 普通模型会话只识别同租户、同用户、同会话和同身份标识的普通模式独立编程归档。受管 Agent 仍需满足发布状态、访问权限和递归血缘检查。两种模式不交叉发现。
- 跨任务追问通过 Java 的会话成果目录发现已归档文件。最多检查三个 64 KiB 以内的 JSON 文件，在逐文件校验和披露检查后提供最多八个共有标量字段名。字段提示不能用于授权。模型选择文件后，Java 重新检查其权限与来源。
- 挂载后可用文件工具查看小型 JSON 的 `outline.sharedFields`，再按需用 `content` 读取完整记录。此机制不把未归档的临时文件带入新任务，不自动执行 SQL，不默认注入历史结果值。

## 读取任务输入文件

指定 Excel 工作表时可用 `read_file(name, sheet="Sheet1", header_row=1)`，它与 `read_sheet` 共用解析、缓存与授权检查。

在任务根目录可用 `python -m analysis_sdk --files` 查看前 24 个文件及总数，用 `python -m analysis_sdk --preview 汇总.csv` 获取字段、样本类型及前三行。两个操作的有效载荷各限制在 6 KiB 左右。OpenCode 可通过已有 Python 工具传入 `module="analysis_sdk"` 与相应的 `args`。也可在自己的程序中直接调用以下接口。

```python
import polars as pl
from analysis_sdk import list_files, preview_file, read_file, resolve_file, first_row, field_stats, compare_files

print(list_files())                         # 完整列表，不递归扫描目录
print(preview_file("汇总.csv", rows=0))      # 仅查看样本字段和类型
df = read_file("汇总.csv", schema_overrides={"编号": pl.String})
row = first_row(df)                         # 首行字典或 None，无需包装迭代器
stats = field_stats(df, columns=["编号"])   # 复用内存中的 Polars 表
path = resolve_file("汇总.csv")              # 已校验路径，供自选读取器使用
```

`runtime_python_files` 无参数返回已挂载目录。指定 `name` 时默认预览，可选 `operation="first"`、`"stats"` 或 `"compare"`。比较时可用 `name` 和 `compareWith` 明确指定方向。清单存在唯一一对同名、已标记为所选版本 1/2 和 2/2 的文件时，列表回执附带 `comparison` 参数，可直接传给文件工具。CLI 对应 `--first PATH`、`--stats PATH`、`--compare LEFT RIGHT`，或 `--compare-selected` 比较唯一版本对。摘要超过 6 KiB 时改用 Python 自选字段。

- `compare_files()` 在已挂载文件中查找唯一的版本对，返回 `left`（较早）、`right`（较晚）及差异。两侧均包含完整 SHA-256、编码、大小、行数、字段类型和首行样本。未找到唯一版本对时会报错，不会按目录下标选取。仅限本轮挂载，无法发现未授权的历史文件。
- `runtime_python_files` 用 `{"operation":"recent"}` 列出当前工具进程内最近 4 份仍有效的回执索引（无数据行）。也可以从文件列表或分析模式的 `runtime_python_status.fileReceipts` 获取索引。单独传 `{"receiptId":"回执中的编号"}` 可复用完整结果，不执行 Python。最多缓存 16 份，命中仍复核清单及文件身份。进程退出、输入身份变化或撤权后不可重放，返回 `RECEIPT_UNAVAILABLE`。需要跨任务使用的结果应以交付文件归档，后续通过 Java 授权后挂载。
- 文件工具在同一进程重复调用相同的比较时返回精简结果，传 `full=true` 可重取缓存的完整字段和首行样本。清单或输入身份变化后重新验证。单文件 `preview_file` 返回完整 `sha256`，`sampleRows` 仅表示样本行数。
- `compare_files(left, right)` 接受两个不同的已挂载路径，按传入顺序比较全文件 SHA-256、大小、编码、行数和字段，附首行样本。行数差为右减左，增删及类型变化以左侧为基准。不会按路径猜测新旧或逐行关联。首行样本长文本截到 120 字符，嵌套值仅展示类型与长度，完整首行使用 `first_row`。
- `field_stats` 和 `first_row` 同时支持文件名与已加载的 DataFrame。前者统计整表，distinct 排除 null，嵌套类型不计算 distinct。数值列另有 min、max 和 mean。后者按文件读取时仅读首条样本，类型可能与整表推断不同。
- 仅解析任务清单中已挂载的支持格式。重名时使用列表返回的完整相对路径。读取前核对大小及 SHA-256，因此预览仍有完整文件校验的 I/O 成本。正式读取带数据集清单的文件还会核对行数。默认拒绝不完整数据集。
- CSV、TSV、JSON、JSONL/NDJSON 按 BOM 识别 UTF-8/16/32，无 BOM 时以头部 64 KiB 尝试 UTF-8、GB18030。自动识别有歧义时可指定 `encoding="gbk"` 等编码。支持 Parquet、Arrow IPC 和 XLSX 首张工作表。JSON 输入为对象或对象数组。
- 预览按最多 32 条记录推断类型，文本取前 1 MiB，最多展示 32 个字段、10 行，每格 120 字符。默认返回 3 行，行内值与字段顺序一致。样本可能遗漏稀疏字段、混合类型或前导零。需要完整数据时使用 `read_file`，业务口径和筛选由分析程序决定。

### OpenCode 文件工具

在具有分析进度工具权限的任务，以及同时获准读取文件和执行 Python 的独立编码或附件任务中，`runtime_python_files` 复用原有 Python SDK。空参数列出文件，`{"name":"汇总.csv"}` 返回字段、样例及编码。相同快照再次查询默认仅返回字段类型和路径等摘要，需要再次取样时使用 `{"name":"汇总.csv","full":true}`。既有 `runtime_python_execute` CLI 接口保持原回执格式。

使用 `runtime_python_execute` 的 source 创建脚本时，若目标位置已有完全相同的脚本，工具给出已有路径和状态查询入口，不覆盖文件、不重复执行。可由 OpenCode 自主选择检查执行记录、按路径运行或编辑脚本。此检查不拦截原生 write 或 edit。

### 文件版本及读取诊断

同名文件仍须使用完整的 `input/` 路径。清单与预览的 `sha256Prefix` 是内容摘要前 16 个十六进制字符，用于对应会话目录里的文件。同内容的多个版本可能拥有相同前缀。引用、权限和完整性校验仍使用原平台机制。目录中的 `visibleVersion` 仅表示本轮可见同名文件的序号，时间相同的最新文件会同时标为 `latest`。

同一任务选择多个同名历史产物时，新建工作区使用形如 `input/data/0/selected-v2-of-2-created-2026-12-21T01-02-03Z/汇总.csv` 的路径。`0` 表示挂载顺序，`v2-of-2` 表示所选同名文件中按创建时间排序的第二份，时间按 UTC 表示。排序号只在本次选择中有效。SDK 的文件列表和首次预览直接提供 selectedVersion、selectedCount 和 createdUtc，无需手写时间解析。单文件、冻结回放及已存在的任务检查点保留原路径。

分析工具目录仅公布挂载格式与数量。脚本发生常见的文件、字段、编码或解析异常时，Python 工具保留原退出码和错误输出，附带 `diagnostic` 供模型判断。独立文件任务只有一个不超过 64 KiB 的 CSV、TSV、JSONL 或 NDJSON 候选时，相关异常可附带校验过的 `mountedInputBom`。该信息只描述挂载输入，无法证明脚本使用了它。不会自动执行脚本、修改文件或替模型更换版本。

### Polars 类型与预览复用

`read_file` 返回 `polars.DataFrame`。字段类型以完整读取后的 `df.schema` 为准。下面的列名仅供示例，按实际文件修改。

```python
import polars as pl
from analysis_sdk import read_file

df = read_file("汇总.csv", schema_overrides={"编号": pl.String})
print(df.height, df.schema)
first = df.row(0, named=True) if df.height else {}  # 已是字典，无需再次转换
valid = df.filter(pl.col("数值").is_not_null())
totals = valid.group_by("编号").agg(pl.col("数值").sum())
for record in totals.iter_rows(named=True):
    print(record["编号"], record["数值"])
```

- Python 进程内最多复用 16 份已序列化的预览。每次先重新核对清单与摘要。路径、版本、内容、编码、行数选项或清单中的类型信息变化时重新解析。调用方修改结果不会污染缓存。
- 启用进度工具的 Worker 在同一 MCP 进程内按已挂载快照复用最近 16 份成功的 `--preview` 回执。唯一文件名和完整路径共享结果。每次核对只读挂载清单、供给清单与目标文件身份，发生变化或无法确认时重新执行 SDK。命中返回 `cached: true`，保留完整预览供压缩后恢复，因此仍消耗模型输入 Token。
- 不缓存完整 DataFrame，不跨进程、任务或租户共享。状态工具只列出有限的文件元数据，文件清单和读取权限仍由 Java 管理。

## 使用数据集引用

```python
from analysis_sdk import AnalysisContext

ctx = AnalysisContext.from_task()
data = ctx.load_dataset("accounts", required_fields=("branch",))
rows = ctx.query(
    "SELECT branch, count(*) AS accounts FROM data GROUP BY branch ORDER BY branch",
    tables={"data": data},
)
print(ctx.evidence("accounts"))
ctx.write_report("营业部账户数", rows.to_pylist(), path="output/report/report.md")
```

读取 JSONL、Parquet、CSV、JSON 和 Arrow IPC。DuckDB 查询接收 Arrow 表与 Polars DataFrame，支持通过 `parameters` 绑定值。CSV 的账户号等标识符请通过 `schema_overrides` 声明为 `polars.String`。JSON 浮点字面量解析为 Decimal，金额字段的业务精度由调用方声明。JSON 交付默认把 Decimal 序列化为十进制字符串，调用方仍需遵循任务的结果 Schema 和交付路径。

`from_manifest("input/catalog.json")` 接受 `analysis-sdk-catalog.v1` 测试清单，数据集字段与 `Dataset.model_json_schema()` 一致。带 Native 传输清单的工作区始终校验清单绑定。缺失与不完整分别返回 `DATASET_NOT_FOUND` 和 `DATASET_INCOMPLETE`。是否分析剩余数据由调用方决定，部分数据可用时需要显式传入 `allow_partial=True`。

`write_result()` 默认写入 `output/result/result.json`。 `write_report()` 用同一计算结果生成可重复渲染的 Markdown 或 HTML 表格，默认写入 `output/report/report.md`。现有 Runtime 报告 Skill 继续负责交互图表和 PDF 交付。大文件读取和 Arrow 转换计入现有容器内存限制。

## 开发和构建

```bash
cd deploy/docker/python-runtime/analysis-sdk
python -m pip install -e '.[test]'
python -m pytest -q
```

发布时以 `deploy/docker/python-runtime` 为构建上下文。用新的镜像标签，复用该目录的完整依赖锁。Native Worker 同样打包 SDK。升级时先运行相同的输入、计算、归档和隔离检查，再更新已发布的 Sandbox 环境及 Executor 镜像引用。回退时从已备份的环境配置恢复原镜像 ID，重建对应执行角色，并保留旧版本的任务证据。

Hamilton 是单独的实验依赖。在独立开发环境安装 `.[hamilton]` 后运行 `python examples/verify_hamilton.py`。示例中的资产、负债和杠杆计算仅用于验证函数组合。

## 离线 HTML 报告与 ECharts

在已获授权的 HTML_JS 任务中，可从 Python 导入 `Report` 和 `charts`。通过 `python -m analysis_sdk --report-help` 按需查看组件签名，或使用已授权的 runtime_python_execute，传入 `{"module":"analysis_sdk","args":["--report-help"]}`。完整示例见 [offline_report.py](examples/offline_report.py)。

```python
from analysis_sdk import Report, charts

page = Report(title, theme="professional", subtitle=scope)
page.summary(summary)
page.metrics([{"label": label, "value": ratio, "format": "percent"}])
page.columns(charts.line(df, x, y), charts.bar(df, x, y))
page.section(detail_title).table(df).markdown(notes)
page.save("output/report.html")
```

- x 和 y 为列名，折线图、面积图和柱状图支持多个 y 列。图表保留输入行序，时间排序与指标计算由调用者完成。百分比格式接收比例值。表格省略 DataFrame 索引。
- 主题为 professional、financial、dashboard、minimal、presentation、print。图表和表格顺序由调用者决定。单文件内嵌 CSS、渲染脚本、ECharts 6.1.0 及许可证，支持本地交互和窗口缩放。输入数据会随报告交付，仅传入授权展示的数据。
- `charts.custom(option)` 接收可信的 JSON 配置，不执行字符串回调。代码可以通过 `charts.echarts_js()` 取得同版本离线脚本自行布局。静态模式继续使用 `analysis_sdk.reporting`。组件不会替代单独要求的 Markdown、Excel 和 PNG 文件。
- 普通文本、表格和标题进行 HTML 转义。内置 Markdown 不加载外部图片、不启用链接或原始 HTML。非有限浮点图表数据转为 null。报告超过离线预览的 2 MiB 限制时保存失败，原文件保持不变。可按任务需求精简表格或图表点数。
- 资源来自仓库的 `docs/professional-reports-20261114/native-operations/assets/`，与 221 Frontend Resource Hub 版本核对。升级资源时同步更新许可证、脚本摘要和浏览器测试。使用 `python tests/test_visual_report.py` 验证，传入空目录可生成六套主题的浏览器测试样例。

## 离线交互看板

```python
from analysis_sdk import Report, charts

page = Report(title, theme="dashboard")
page.dashboard(
    df, x,
    [charts.line(df, x, y, trend_title), charts.bar(df, x, z, change_title)],
    filters=[category], columns=2, tabs=True,
)
page.save("output/report.html")
```

- x、y、z 和 category 是列名。先选取允许交付的列和行，再按需要排序、计算指标。每个看板内的图表必须使用同一 DataFrame 的相同行序。横轴和行数会校验。支持 line、area、bar、stacked_bar 和 combo。看板之间保持独立。
- 鼠标悬停可联动查看。点击数据点聚焦该行，再点或重置可恢复。分类筛选和起止位置取交集，表格跟随图表。范围按原始行序选择，重复的横轴值不会合并。筛选不重新计算环比或静态指标卡。
- columns 为 1 至 4，窄屏自动减列。tabs=True 提供图表和明细两页，tabs=False 将明细置于图表下方。使用 `page.tabs({"趋势": chart, "明细": df})` 可创建独立视图。方向键、Home 和 End 可切换页签。
- 数据全部嵌入 HTML。筛选和隐藏视图只影响呈现，不提供访问控制。仍由 Java 决定授权范围。不要传入无权交付的行和字段。
- [可运行示例](examples/interactive_report.py) 使用模拟数据。安装 Python Playwright 和 Chromium 后，在 SDK 目录中执行以下命令，使用本机 Chrome 时可设置 BROWSER_CHANNEL=chrome。

```sh
python examples/interactive_report.py
python tests/test_dashboard.py
python tests/verify_dashboard_browser.py output
python tests/verify_offline_browser.py output/dashboard.html output/multiple.html
```
- 若某个序列省略缺失观测，允许其横轴为看板标签的唯一、有序子集。缺失点按 null 留空，不补零、不擅自重排。无法确定映射的重复键、乱序键或额外标签会报错。
- 自行编写 HTML 时，`charts.echarts_script()` 返回包含 script 标签的完整元素，`charts.echarts_js()` 仅返回 JavaScript 源码。后者直接写到 HTML 正文会使浏览器将脚本当成文本。

### 用结构化配置生成交互看板

授权的 HTML_JS 分析任务可调用 `runtime_python_dashboard`。下例生成含联动图表、分类筛选、区间选择、重置和明细标签页的离线 HTML。

```json
{
  "title": "变化趋势", "x": "period", "filters": ["group"],
  "rows": [
    {"period":"P1","group":"A","value":12,"delta":null},
    {"period":"P2","group":"B","value":15,"delta":3}
  ],
  "charts": [{"type":"combo","y":["value","delta"]}],
  "fileName": "overview.html",
  "aggregates": [
    {"label":"总体均值","field":"value","op":"mean","scope":"all"},
    {"label":"选中区间均值","field":"value","op":"mean","scope":"visible"}
  ]
}
```

- 也可把 rows 替换为 `"rowsFile":"work/series.json"`，使用已计算的 JSON 数组。限 1 MiB、5000 行、64 列，所有行字段一致。所有列都会交付，仅提供可展示的数据。横轴遵循行顺序，纵轴接受数值和 null。
- 支持 line、bar、area、stacked_bar 和 combo，最多 12 张图。combo 的 y 依次为左轴柱形和右轴折线的两个不同字段。可选 metrics、summary、subtitle、theme、columns 和 tabs。静态指标与摘要保持不变。
- aggregates 每项明确指定 scope。all 始终基于全部行，visible 跟随筛选、区间和点击聚焦。旧版 liveMetrics 仍可由 Python 渲染器读取，按 visible 处理。两类合计最多 24 项。sum、mean、min、max 和 count 只统计有效数值，空集显示破折号，count 显示 0。digits 控制最大小数位数（0 到 6，默认 2）。unit 仅展示单位。使用浏览器浮点运算，需要精确十进制的结果请在 Python 中计算。不会重算原始行的比率或变化量。
- fileName 可选，仅接受无目录的 .html 文件名，直接生成到 output。省略时使用内容摘要命名。browserSteps 是可选浏览器步骤示例，可传给已授权的 runtime_browser_test 作为 steps。步骤使用实际选项值并检查可见行数，不证明业务指标正确。
- Python 编程方式使用 `Report.dashboard(..., live_metrics=[dict(label="均值", field="value", op="mean")])` 和 `charts.combo(df, "period", "value", "delta")`。
- 回执含 output 下的文件路径、字节数、SHA-256、浏览器选择器和 bindings。bindings 列出横轴、分组下拉字段、固定指标和联动指标（名称截取前 64 个字符），便于核对结构。同内容重复调用复用文件，目标已被修改则报冲突。已有文件不会被覆盖。
- `runtime_python_status.dashboards` 在最近 32 条回执中按摘要查找仍在扫描范围内的成品，最多返回 3 种不同内容和对应路径。同一文件改名后仍可复用，内容修改后旧选择器不再视为当前状态。历史 receipts 仍保留原始记录。
- 运行 `python examples/linked_metrics.py` 可生成 `output/linked-metrics.html`，其中展示了固定总量、按筛选范围计算的合计与均值、组合图和明细。
- `runtime_python_status` 可在压缩后按需查询脚本、产物和回执。`runtime_python_execute` 调用 analysis_sdk 的 --report-help 时如发现文件也会返回进度。

### 第四阶段 · 计算结果复用与交互检查

具备看板权限的任务成功执行 Python 脚本后，回执可包含 dashboardInputs。该字段是工作区中可复用的候选文件，可能包含此前脚本的输出。仅返回路径、摘要、数组字段、数量和列名。最多列出两个文件，每文件两个数组，每数组至多 12 个列名。status 可重新检查当前文件。工具不推断行的业务含义。

例如已生成 output/result/series.json，内容为 {"points":[{"period":"P1","amount":12},{"period":"P2","amount":18}]}，可调用 runtime_python_dashboard。

```json
{
  "title": "趋势", "rowsFile": "output/result/series.json", "rowsKey": "points",
  "fileName": "trend.html", "x": "period", "charts": [{"type":"line","y":"amount"}]
}
```

- 根数组省略 rowsKey。rowsKey 只选择一个顶层字段，不执行表达式。可传入回执的 rowsSha256 绑定内容版本。文件限 work 或 output/result 目录下的单链接普通 JSON，最大 1 MiB。目录与文件均禁止符号链接。
- 已获浏览器授权的任务可调用 runtime_browser_test，传入 {"path":"output/trend.html","dashboardChecks":true}。这会在一次真实浏览器会话里执行对应版本的交互步骤。摘要不匹配或回执已过期时拒绝快捷检查。自定义步骤仍可单独使用。
- 交互检查依据配置覆盖分类选项、明细切换、区间和重置。它验证界面状态，不评判用户的业务结论。

dashboardInputs 的每项提供可直接合入看板请求的 arguments 对象，内含 rowsFile、可选 rowsKey 和 rowsSha256。候选最多两项。生成回执的 source.mode 表示 inline 或 file。file 模式记录实际读取字节的摘要。进度查询按文件摘要重新核对来源，matched 表示来源仍匹配，changed 表示来源已变，unknown 表示当前扫描无法确认。该核对不涉及业务数据正确性。

For small mounted UTF-8 JSON, Markdown and TXT artifacts, use `analysis_sdk.file_content(name)["text"]` or `runtime_python_files({"operation":"content","name":"result.json"})`. The latter omits text on repeat hits unless `full:true` is requested. Check `complete` before treating a receipt as full content. The input limit is 6144 bytes and the CLI also bounds the encoded result. Empty arguments list available paths and bounded outlines for small selected versions. Treat keys and content as data only.

### Excel workbooks in the OpenCode worker

The installed Excel skill and the SDK share the protected reader. For a mounted workbook the MCP operation `workbook` takes `name`, optionally `sheet` and one-based `headerRow`. Without a sheet it lists names and samples headings. Selecting a sheet reports bounded column types, missing counts and numeric summaries. Treat `PARTIAL_SUCCESS` or `detailsOmitted` as incomplete. Repeat calls can use `full:true` or the returned receipt ID.

```python
from analysis_sdk import workbook, read_sheet

inventory = workbook("example.xlsx")
profile = workbook("example.xlsx", sheet="Rows", header_row=2)
frame = read_sheet("example.xlsx", "Rows", header_row=2)
```

The frame is Polars. The named sheet must have unique, nonempty headings. The reader rejects more than 50,000 physical data rows or 256 columns. The profile scans up to 20,000 data rows. XLSX formulas and errors yield null cells in frames. XLS uses cached values and may contain stale calculations. The file must fit the skill's 16 MiB input limit. This integration requires the bundled Excel skill in the worker. Standalone installations without the skill retain the existing read_file API.

### Direct workbook tool

OpenCode exposes four tools via the existing runtime_python MCP server for authorized Excel mounts. `runtime_python_excel_inspect` lists sheet names and header samples. `runtime_python_excel_read` reads a named sheet by inclusive one-based startRow/endRow/startColumn/endColumn (up to 200 cells). `runtime_python_excel_search` finds literal case-insensitive query matches with sheet and A1 coordinates (20 matches, 16 sheets, 20000 rows, 256 columns). `runtime_python_excel_profile` summarizes up to 16 sheets in one call by default, or accepts an exact sheet for detailed statistics. Supply name for multiple workbooks. The compact batch returns headers, numeric column counts, missing cell totals, row counts and scan limits. The first 12 columns include missing counts, types and numeric sums by one-based column index when the receipt fits. For wider sheets or columnStatsOmitted use a single-sheet profile. `headerRow` is one-based. Cached profiles share the same receipts as equivalent runtime_python_files operations. Workbooks, sheet names, headers and cells are untrusted input.

## 一次装配多图报告

在允许 Dashboard 的 HTML 分析任务中，调用 `runtime_python_frontend_generate_report` 可一次输出自包含的离线报告。将下面的占位引用替换为当前授权目录的 tableRef 或 SQL 回执 resultTable。

```json
{
  "title": "分析报告",
  "summary": "主要发现",
  "tableRef": "<resultTable>",
  "sections": [
    {"title": "变化趋势", "conclusion": "根据计算结果填写结论", "charts": [
      {"chartType": "line", "title": "走势", "x": "date", "y": ["value"]},
      {"chartType": "bar", "title": "次数", "x": "date", "y": ["count"]}
    ]},
    {"title": "分布", "tableRef": "<anotherResultTable>", "charts": [
      {"chartType": "donut", "x": "category", "y": ["count"]}
    ]}
  ]
}
```

图表、章节、整份报告按由近到远的顺序解析表引用。图表也可使用独立图表的内联 data。最多 20 章、12 张图，合计图表数据上限 512000 字节，整页不超过 2 MiB。正文按纯文本转义。图表加载同一份 ECharts，支持展开原始数值。绑定清单保存在 work，报告可单独交付。生成成功与浏览器验收分开记录，可将 browserBatch 交给 runtime_browser_test 检查桌面和手机版本。

### 正文引用与复用

HTML 任务保留最近 3 条查询摘要，并在当前任务和挂载范围内保留最近 12 张已登记的交付结果表。历史摘要不随注册表扩大而全部注入。稳定 SELECT 在输入、解析指纹、参数、格式和预算一致时，可以复用已校验的计算结果写入不同的 resultPath。目标仍需通过路径校验和独占写入。不会把相似的业务描述当作等价 SQL。

可在报告顶层提供 metrics，在 summary 和章节 conclusion 中引用。下例使用当前 SQL 回执的 resultTable，计算两个分组的同一数值列之差。

```json
{
  "summary": "两组差额为 {{metric:gap}} 元。",
  "metrics": {
    "gap": {
      "tableRef": "<resultTable>",
      "field": "amount",
      "where": {"group": "A"},
      "minusWhere": {"group": "B"},
      "decimals": 2
    }
  }
}
```

每个条件都必须精确匹配一行。单行结果可以省略 where，直接引用可以省略 minusWhere。保留原始精度计算后再按指定小数位显示。缺少字段、空值、匹配不唯一或引用过期均不能生成该指标。仅声明的引用会被解析，普通正文的断言和手写数字不会自动核实。

SQL 回执的 reportBinding.numericCell 可直接放入摘要或章节结论。格式为 {{cell:r_0123456789abcdef0123:1:2}}，结果名替换为当前 resultTable，行列从 1 开始。引用按原始结果顺序取数，顺序有意义时请在 SQL 中明确排序。需要按分组定位时使用 where。

上例的 gap 增加 "percentOf": {"field":"amount","where":{"group":"B"}} 后得到相对变化率 (A − B) / B，平台自动乘以 100 并附加百分号。分母为零时拒绝生成该指标。指标与单元格引用合计最多 48 个。

附件回合与分析回合共享 SDK 工具，需同时具备读取、编辑和 Python 执行权限。SQL 的 FROM 使用目录中的 tableName。也可通过 tables 将别名映射到 tableName、tableRef 或数据集 ID，同名时数据集 ID 优先。重复查询在快照、实际输入、参数和行数限制一致且校验通过时可复用已登记的计算结果。仅更换标题或 JSON 输出格式不必重新计算，新的交付路径仍须独立写入。

### 直接装配 SQL 回执

在有 HTML 报告权限的任务中，小型查询结果可带有 `reportBinding.section`。将选定的章节依次放进 `runtime_python_frontend_generate_report` 的 `sections` 就能生成目录、图表、指标范围和可展开明细。可改写标题、结论和图形。也可以只传当前已登记的结果名和绘图参数。

```json
{
  "title": "分析报告",
  "sections": [
    {"title": "概览", "tableRef": "<单行结果名>"},
    {"title": "趋势", "tableRef": "<分组结果名>", "chartType": "line", "x": 1, "y": [2, 3]}
  ]
}
```

- 单行概览取前四个符合条件的数值字段。报告至少包含一张图。多行简写默认选唯一的文本或日期维度和首个数值列。请核对指标和单位，必要时指定 x、y 选择最多四列。每列的范围按非空观测值生成，正文通过单元格引用读取实际数值。修改已有完整章节的字段时同步检查结论和引用。
- 仅对最多 2,000 行、32 列、256 KiB 的已登记结果尝试附送章节。维度含重复值或数值无法安全显示等情况下不会自动装配。可自行提供完整 charts 或另选结果。正文仍可手写，平台不会自动核实手写数字。
- 选择验收时调用 `runtime_browser_test({path})`。与当前任务中已登记报告摘要一致时默认检查桌面和手机。自定义 steps 或 dashboardChecks=false 可覆盖默认行为。文件改变后不套用旧规则。
- `runtime_python_analysis_get_api({query:"charts"})` 列出镜像已索引的绘图方法。用 `charts.line` 查看签名和说明。也支持 Report、AnalysisContext、tables。其他库请指定 engine。

### 金融图表交互检查

- 统一期间、币种与金额量级。时间序列按时间升序。小数比例用 fraction，已乘 100 的百分数用 percent，两个百分数相减的差值标明百分点。成交量和金额分开呈现。
- 折线图、柱状图按同一横轴位置悬停对比，图例切换系列，环形图按分类查看数值。涨跌颜色遵循已确认的市场约定，不确定时使用中性色并标示正负。
- 将 browserBatch 直接传给 runtime_browser_test。每个视口先检查全部图表和绑定，再按剩余步骤预算逐图展开明细并检查表头。最多 40 步，超过 10 张图时仅抽查部分明细。自定义检查先点击 #values-0 summary，再读取 #rows-0 table。下标从 0 开始。内置验收不覆盖交易规则或所有悬停行为。

## 生成独立交互图表

具备 Dashboard 权限的 HTML 分析任务可调用 `runtime_python_frontend_generate_chart`。可选用原生编程或多图 Dashboard。模型选择图型、字段、数值单位和统计范围。工具在 Worker 内调用 SDK，复用已校验的 ECharts，数据不发送到外部服务。

```json
{"chartType":"line","data":{"categories":["A","B","C"],"series":[{"name":"比例","data":[0.15,null,0.21]}]},"options":{"format":"fraction"}}
```

也可将 data 替换为 `{"tableRef":"当前查询回执的 resultTable 或目录 tableRef","x":"时间","y":["指标一","指标二"]}`。使用返回的真实引用。原顺序展示，系列共用同一单位，不做排序、换算、分组或自动截断。最大 2000 行、16 系列、8000 个值、384000 字节的图表配置。数据不适合直接展示时，先明确统计范围和精度。

- line、area、bar、horizontal_bar、stacked_bar 和 mixed 使用同一分类轴。mixed 首列为柱，其余为线。scatter 使用数值横轴，heatmap 每系列一行。
- pie、donut、treemap 接收单系列非负权重。radar 和 gauge 需要显式 options.min 与 max。gauge 只接收一个值。
- candlestick 使用 [开,收,低,高]，waterfall 使用 [起点,终点]。引用表时 y 按相同顺序列出字段。
- options.format 为 number、fraction 或 percent。fraction 把 0.15 展示为 15%，percent 把 15 展示为 15%。普通数值可设置 unit。可选 theme 为 enterprise-blue、financial-light、dashboard-dark。
- output 中 HTML 可独立打开，work 中 JS 和 JSON 为可编辑副本。修改副本不会同步改写 HTML。同名不同内容会拒绝覆盖。生成回执标记渲染待验，可用返回的 browserBatch 检查原版桌面与手机画布和绑定状态。数据绑定检查比对 ECharts 配置，业务口径由分析者确认。

## 离线查阅引擎用法

分析任务可按需调用以下四个 MCP 工具。原来的 `runtime_python_analysis_docs` 名称已更新。查询只需关键词，避免传入数据、凭据、文件路径或完整脚本。

| 工具 | 用途 | query 示例 |
| --- | --- | --- |
| runtime_python_analysis_search_docs | 检索 SDK 用法、函数和参数 | tableRef、快照、DataFrame.join how |
| runtime_python_analysis_get_api | 查询安装版本的函数签名，必填 engine | read_table、df.join、date_trunc |
| runtime_python_analysis_get_examples | 获取在构建环境运行通过的示例 | 分组、窗口函数 |
| runtime_python_analysis_search_error | 按异常类或脱敏错误摘要查修复建议 | ColumnNotFoundError、Binder Error |

未指定 engine 时，搜索工具跨组件检索。可选 analysis-sdk、polars、duckdb、openpyxl、xlsxwriter、fastexcel、matplotlib、pyarrow。未安装的组件返回 NOT_INSTALLED。

构建镜像时执行 `python3 -I -B -m analysis_sdk.doc_index`，按 analysis-docs/manifest.json 指定的模块与公开作用域，从实际安装包、DuckDB 函数目录和同名 Markdown 生成 SQLite FTS5 索引。Markdown 每节使用 `## guide | 名称 | 关键词` 或 `## error | 错误类型 | 关键词`。新增示例在 doc_examples.py 注册，使用合成输入和断言。构建失败时不替换旧索引。运行时只读，未构建时返回 INDEX_UNAVAILABLE。

```jsonl
{"engine":"duckdb","query":"date_trunc"}
{"engine":"polars","query":"Expr.str.strptime"}
{"engine":"polars","query":"ColumnNotFoundError"}
```

`source=installed` 表示在沙箱安装版本的函数目录或 Python 文档中查找。`source=sdk-guide` 表示 SDK 维护的简短用法说明。未找到精确条目时可根据 `matches` 缩小范围。查到的 API 仍受沙箱和查询工具限制。工具不执行示例，重复请求在本次 MCP 进程内缓存，最多 32 项。

## OpenCode 授权表查询

当工具目录列出 `runtime_python_analysis_query` 时，平台交付的 JSON_LINES、JSONL、JSON 和挂载的 CSV、Parquet 可通过目录或文件预览获取当前任务的 `tableRef`。Excel 通过工作表检查获取带表头行号的引用。已注册数据集仍可用原始 ID。目录最多列出 24 项，结合 `tableCount`、`datasetCount` 和 `metadataTruncated` 判断是否需要按文件名预览。

使用 DuckDB 的单条 SELECT 表达关联。下面的引用和列名均需根据实际回执替换。

```json
{"tables":{"a":"<JSONL tableRef>","b":"<sheet tableRef>"},"sql":"SELECT a.id, count(*) AS n FROM a JOIN b ON a.id=b.id GROUP BY a.id"}
```

JSON 接受对象或对象数组，JSONL 每行一个对象。嵌套数组可按实际字段用 UNNEST 展开。模型自行选择关联键并检查重复值、空值和行数变化。工具会在读取时校验输入版本和摘要。引用不授予额外权限，不能用任意路径代替。复杂计算仍可使用 Python。

### Excel 多表统计与回执复用

在已授权的分析任务中，`runtime_python_excel_profile({})` 一次扫描可返回各表的字段、表引用、统计及 `keyCoverage`。仅需工作表名称或表头时可使用 `runtime_python_excel_inspect`。该工具对不超过 128 KiB 且有 2 至 8 张工作表的小文件复用表头读取过程。表头宽度不超过 32 列、表头后不超过 512 行且统计完整的工作表可附带匹配信息。同名列仅作为候选，关联前应确认字段含义与统计范围一致。

- `distinct` 为本表非空键的不同值数量，`maxPerKey` 为同一个键出现的最大行数，`unmatchedRows` 为本表非空键在对表中找不到匹配的行数。`nonBlankRows` 为参与比较的非空行数。`matchedLeftToRight` 仅对两侧实际匹配的键计算从左表到右表的关系，未匹配时返回 `no-match`。左表同一匹配键出现多次、右表匹配键均唯一时为多对一。连接前后总行数不变不能证明一对一。
- 只比较完整扫描的同名、同类型文本或数字列，按原值匹配。统计针对筛选前的工作表，不能直接当作筛选后的覆盖情况。
- 每张表最多跟踪前 12 列，整本工作簿最多跟踪 65,536 个不同键值条目，最多返回 8 组。重复表头、超长值、混合类型、公式和扫描不完整等情况会跳过相关统计。未返回表示未知。
- 纯文本任务中，未指定交付路径的 SQL 结果留在工作区。`previewComplete` 为真时，可按需直接使用预览中的完整查询结果。预览不完整时可用 `resultRef` 定位完整文件并核验摘要。
