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
