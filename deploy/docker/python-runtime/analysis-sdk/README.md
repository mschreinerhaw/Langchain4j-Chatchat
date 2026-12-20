# Langchain4j-Chatchat Analysis SDK

在 Native Cline 任务根目录运行 `python -m analysis_sdk`。使用 `--dataset <数据集引用>` 查看字段、类型、空值数及证据。SDK 使用 Runtime OS 已授权并交付的数据。外层清单绑定对象版本，SDK 核对业务清单和读取的数据文件的摘要、大小及行数。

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
