# ReportSpec v2 研发说明

## 使用边界

Java 继续决定资产权限、数据快照、工具授权、审计和交付。新增视图只接受 SDK 读取的当前任务注册结果，沿用 Parquet 完整性和依赖校验。前端只见选中的结果投影和原有图表数据。导出 CSV 也是本地操作，不会重新向服务器取数。可下载的离线文档本身包含展示数据，不能用隐藏列承担权限控制。

原有 OpenCode 规划、代码执行、上下文和工具选择保持不变。模型选择分析口径、SQL、章节、判断和视觉意图，也可以自行开发前端。组件提供通用展示和绑定。系统没有按文件、客户、行业或字段名套用业务规则。

## 入口与回退

继续调用 runtime_python_frontend_generate_report。显式 version 为 1 时使用旧渲染器。version 为 2 时选择新视图。Worker 通过 /opt/chatchat/report-spec/mode 读取构建时默认模式，缺失时回到旧入口。components 启用可选组件与动态布局，smart 追加组件建议，quality 提供文档与运行检查。切换整个版本时保留上一 Worker 镜像与 executor.json，待执行任务结束后按部署流程回退，不替换运行中的容器。

ReportSpec 仍接受 title、summary、sourceNote、metrics、theme、fileName、tableRef、sections 和 base + changes。scene 可用 analysis、briefing 和 reconciliation。layout 可选 auto、single 和 paired。span 可按章节选择 auto、half 或 full。保留行序，图表意图不会替代真实排序。短式章节在 v2 通过 section 定位修订，已有嵌套 charts 可以用 chart 定位。修订时建议只传 base 和 changes，省略 fileName 自动按内容生成新路径。v2 也接受随修订重发的报告级元数据，同一字段值冲突时拒绝修订。possibleTieConflict 仅提示同一句内能找到唯一对应量值和并列数量的部分中文文本，无法证明过滤条件正确。

```json
{
  "version": 2,
  "scene": "briefing",
  "title": "经营指标复核",
  "tableRef": "<替换为已注册结果表名>",
  "sections": [
    {
      "title": "指标变化",
      "intent": "trend",
      "x": "period",
      "y": ["actual", "budget"],
      "units": {"actual":"元", "budget":"元"},
      "link": "period",
      "conclusion": "报告期最大值 {{stat:max:actual}}，对应 {{stat:argmax:actual:period}}。"
    },
    {
      "title": "逐期核对",
      "component": "reconcile",
      "fields": ["period", "actual", "budget"],
      "units": {"actual":"元", "budget":"元"},
      "groups": {"actual":"核对", "budget":"核对"},
      "totals": ["actual", "budget"],
      "compare": ["actual", "budget"],
      "link": "period",
      "span": "full"
    }
  ]
}
```

- 可选组件包括 auto、chart、table、kpi、returns、ranking、reconcile、risk。同比、环比、收益率等比率由授权 SQL 先计算，展示层不预设分母或正负业务含义。单行指标用 kpi 或 returns 与 row。金额、人数和次数分图，长表可使用 unitField。总计只指定可加字段，compare 仅限同单位的两列，差异为左减右。展示层差异与筛选汇总采用浏览器数值，仅作辅助。正式金额勾稽应使用 SQL Decimal 与绑定单元格。
- 同一 link 仅用于首列键含义相同的图表或表格。点击图形高亮关联数据，点击表格行查看本行投影和来源，搜索、排序、重置与导出可离线使用。明细不跨权限读取新数据。不要将聚合表的点击解释为已取得原始交易流水。
- 展示层按原表顺序保留所有明细。时间序列、构成、变化、排名和关联图形复用现有 ECharts 选择器。自动模式接收单行、列数、记录数和数值量级等信息，建议指标或表格；显式图型具有优先权。自动布局对长表、多图及不平衡高度选择通栏。单个报告最多 20 节、12 张图、每个投影 2000 行及 32 列，视图数据上限 720000 字节，离线页面总上限 2 MiB。超出时先按问题选择列、粒度或分页。
- 报告绑定会核对快照、字段、统计量及标签，保留并列值。文字排名检查只对可唯一匹配的百分比给出提示，不能验证全部自然语言或原因。表格的 tableTies 反馈原始投影行序下的并列极值与相邻差值。可用 {{stat:countmin:field}} 和 {{stat:countmax:field}} 绑定极值所在行数，空值不计入，统计范围为整个引用结果。相邻差值的次数先在有明确顺序的 SQL 中计算差值列。相同 HTML 的近期回执提示复用，不阻止重试或改写。查看 evidence 中的 possibleRankConflicts、unconfirmedSharedAxes、chartRanks、chartTies 及 reportSpec。D 模式检查桌面布局和绑定，自动换行及重排仅改变显示，语义冲突交由模型修订。浏览器通过不代表业务正确。

## 组件服务

Hub 的 /api/v1/components?q=ReportSpec 和 /api/v1/components/ReportSpec.table 提供目录与用法，/assets/spec2/report.js、report.css 为版本化前端资源。Docker 构建将同一份资产打入 Worker。MCP 通过现有 analysis_get_api、analysis_search_docs、analysis_get_examples 和 analysis_search_error 使用同一份离线目录，查询 ReportSpec、ReportSpec.chart、ReportSpec.table、ReportSpec.kpi 或 ReportSpec.quality。无需发出运行时外网请求。保留企业主题与暗色主题。平台可以沿用原交付预览，在允许本地脚本的隔离 iframe 中打开，导出和打印需要宿主许可。

## 验证

在 Worker 镜像内运行 analysis-sdk/tests/test_spec2.py。浏览器验收脚本随实验交付，记录 1440 × 960 桌面渲染、错误、外部请求、搜索、排序、明细、导出与打印。实验脚本和评判数据不注入模型工作区。

## 金融图表主题

financial-light 默认启用浅色页首、白色卡片和金融蓝图表。通过 options.roles 按系列名声明 benchmark、history、auxiliary。只有 benchmark 折线默认使用虚线，普通多系列按同一份报告内的系列名复用颜色。options.colors 支持按系列名指定 #RRGGBB 色值，显式样式优先。保留 enterprise-blue、dashboard-dark 和自定义前端入口。

仅在源数据明确表示涨跌或盈亏时声明 options.semantic 为 priceChange 或 profitLoss，正值为红、负值为绿、零为中性。普通增减、负数、百分比和 intent change 均不自动推断涨跌。K 线以收盘与开盘比较。普通热图单色，带语义的热图以零为中点。漏斗图 chartType 为 funnel，按输入顺序展示单个非负系列。下面是复用同一结果表的章节示例。

```json
{"title":"指标与基准","chartType":"line","tableRef":"<resultTable>","x":"period","y":["current","reference"],"options":{"unit":"元","roles":{"reference":"benchmark"},"colors":{"current":"#245A81"}}}
```
