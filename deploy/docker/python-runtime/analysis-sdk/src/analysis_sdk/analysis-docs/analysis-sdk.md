## guide | report_metrics | 正文引用 金额 差额 计算证据 metrics minusWhere
正文用报告或章节的 tableRef。{{cell:1:2}} 引用首行第二列，{{stat:max:2}} 引用第二列最大值，可用字段名替换列号。min、max、sum 按整个结果列统计，忽略空值。first、last 和 delta（末值减首值）要求已排序且所用端点非空。{{stat:argmax:2:1}} 返回第 2 列最大值对应的第 1 列标签，并列时依次列出，最小值用 argmin。快照行不会缩小统计范围。frontend_generate_report 的 metrics 可写 {"delta":{"tableRef":"结果表名","field":"value","where":{"key":"A"},"minusWhere":{"key":"B"},"decimals":2}}，summary 和 conclusion 中用 {{metric:delta}}。按唯一键计算 A 减 B，先计算再舍入。单行单值可省略 where，直接引用可省略 minusWhere。核对币种、单位、统计期间和口径，不能从未覆盖的期间推断结论。
## guide | report_interaction | 金融图表 交互验收 browserBatch hover
将返回的 browserBatch 原样交给 runtime_browser_test，批量检查桌面布局、图表与展开明细。手动检查第 1 张图先点击 #values-0 summary，再读 #rows-0 table。时间轴按时间升序，金额注明币种和量级，百分比和百分点分开。仅在明确市场约定后使用涨跌色，否则用中性配色。明细展示原始数值。
## guide | frontend_generate_report | 多图报告 交互式报告 章节 计算成果
runtime_python_frontend_generate_report({title:"报告",summary:"结论",tableRef:resultTable,sections:[{title:"趋势",conclusion:"分析结论",charts:[{chartType:"line",x:"date",y:["value"]}]}]})。可在章节或图表覆盖表引用。x:1,y:[2,3] 按结果列顺序绑定。修改时发送 {base:revision,changes:[{section:1,chart:1,set:{y:[3]}}]}，序号从 1 起，使用新路径。最多 12 张图。纯文字或已核验的空快照可直接传 {title,summary,sections:[{title,conclusion}]}，无需图表。空快照不代表没有业务发生。使用返回的 browserBatch 验证桌面版。图表字段、单位和口径需自行确认。

## guide | frontend_generate_chart | ECharts 图表 绑定 数据可视化 CHART_BINDING_MISMATCH
runtime_python_frontend_generate_chart({chartType:"line",data:{tableRef:resultTable,x:"date",y:["value"]}})。也可传 categories 和 series 数组。只展示已算好的值。options.format 的 fraction 表示 0.15 为 15%，percent 表示 15 为 15%。返回独立 HTML 和 work 下可编辑 JS、数据副本，修改副本不会更新已内嵌的 HTML。用 browserBatch 检查生成的原版。

## guide | chartType | candlestick waterfall mixed gauge radar scatter heatmap
K 线每点 [开,收,低,高]，瀑布图每点 [起点,终点]，混合图首列为柱其余为线。仪表和雷达显式设置 options.min、max。散点图横轴为数值。热力图每个系列为一行。指标应统一单位。

## error | CHART_BINDING_MISMATCH | ECharts 渲染 数据绑定
检查图表容器尺寸及初始化时机，比较 echarts.getInstanceByDom(element).getOption() 中系列的名称、顺序、类别和数值与数据副本。检查是否在生成后修改了图表。

## guide | read_table | tableRef 表引用 逻辑表 读取 数据集 引用
from analysis_sdk import catalog, read_table
通过 catalog() 或 runtime_python_analysis_catalog 查看当前授权逻辑表。read_table(ref) 接收目录中的 tableRef，返回 Polars DataFrame。不要自己拼接引用。SQL 使用 tableName；不同快照先查当前目录。

## guide | AnalysisContext.load_dataset | 数据集 快照 snapshot datasetReference 授权
from analysis_sdk import AnalysisContext
ctx = AnalysisContext.from_task()
df = ctx.load_dataset(dataset_id, required_fields=("k",))
从当前任务供给清单取 dataset_id。读取会校验授权快照和必需字段，返回 Polars DataFrame。ctx.evidence(dataset_id) 可用于引用来源。示意字段 k 需要换成实际字段。

## guide | read_file | CSV JSON JSONL Parquet 文件 编码 预览
用 list_files() 查看当前挂载，preview_file(name) 识别列与类型。read_file(name, schema_overrides=...) 返回 Polars DataFrame。字段统计用 field_stats，文件比较用 compare_files。大表优先在逻辑表上用 SQL 筛选和裁剪列。

## guide | read_sheet | Excel 工作簿 工作表 表头
workbook(name, all_sheets=True) 查看工作簿，read_sheet(name, sheet, header_row=1) 读取具体工作表。关联多个工作表时可直接查询目录中各工作表的 tableName。

## guide | sql | 查询 分析 关联 窗口函数 表引用
analysis_sdk.sql(statement, parameters=None, max_rows=1000) 对目录中的逻辑表执行一条受限 DuckDB 查询，返回 Polars DataFrame。analysis_sdk.query(sql, tables={"a": df}) 显式绑定内存表，返回 PyArrow Table。结构化数据优先直接用 SQL。只有需要自定义解析时才用代码整理，核对类型、粒度和漏行，再将整理好的表绑定到 query，在同一脚本内继续用 SQL 关联、汇总。别名只在本次查询有效。用返回值的 to_pandas() 对接 SDK Report。

## guide | analysis_query | Parquet 结果复用 成果输出 resultTable 计算回执
runtime_python_analysis_query 用 tableName 查询，也可在 tables 中将别名绑定到 tableRef。previewComplete 为真表示预览含全部结果行。复用 resultTable 前检查当前目录及统计口径。授权交付时 resultPath 可用 output/result/data.parquet，配合 resultFormat=records。

## guide | Report.save | 交付 成果输出 HTML 报告 图表 dashboard
from analysis_sdk import Report, charts
在支持 HTML 的任务中用 Report(title) 创建报告，用 page.section(title).table(df) 添加表格，用 page.save("output/report.html") 输出。已有查询回执的 dashboardInputs 可用于 runtime_python_dashboard。结构化数据按任务契约使用 AnalysisContext.write_result。

## error | DATASET_NOT_FOUND | 快照 文件不存在 挂载
文件或数据集不在当前任务清单中。用 list_files() 或 catalog() 查当前授权名称、路径和引用。不要猜测目录或沿用其他快照的引用，缺少授权输入时请求补充。

## error | AMBIGUOUS_FILE | 同名 版本 路径
多个已挂载文件同名。用 list_files() 获取完整相对路径后调用 read_file，结合版本信息确认所需文件。

## error | SCHEMA_MISMATCH | Snapshot integrity mismatch 快照校验失败
若提示 Snapshot integrity mismatch，输入长度或摘要与授权快照不符。停止使用该输入，请平台重新交付。若提示缺失字段，核对目录字段和 required_fields。不要修改清单。

## error | DATASET_INCOMPLETE | 数据不完整 部分样本
数据源报告不完整。检查供给回执和缺失范围，完整统计需要重新取得完整快照。不要将样本结论表述为全量结论。
