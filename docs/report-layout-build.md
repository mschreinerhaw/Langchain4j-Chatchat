# 离线结构化报告

OpenCode 在 frontend_generate_report 中沿用 ReportSpec v2。sections 的顺序决定阅读顺序。使用已注册的 tableRef，选择必要的 fields，按需给出 labels 和 units。图表引用同一结果的 x 和 y。SQL 应先限定授权范围、计算汇总值并明确排序。引用行号时注意从 1 开始。使用回执的 browserBatch 验证实际页面，避免猜测 CSS 选择器。

```json
{
  "version": 2,
  "title": "分组概览",
  "tableRef": "<resultTable>",
  "sections": [
    {"title": "组间比较", "x": "分组", "y": ["金额"], "intent": "comparison", "options": {"unit": "元"}},
    {"title": "核对", "component": "table", "fields": ["分组", "金额"], "totals": ["金额"], "units": {"金额": "元"}}
  ]
}
```

## 构建和发布

在 frontend-resource-hub 下运行 npm ci --ignore-scripts。修改 report-assets/layout.hbs.json 后执行以下命令。

```sh
node report-assets/compile-layout.mjs --write-layout
npm run build
```

将生成的 report-assets/spec2/layout.json 与模板一起提交。Hub 构建检查两者一致性。原生 Worker 镜像复制整个 spec2 目录，须与 SDK 同步发布。Handlebars 只编译受控页面和章节结构。SDK 在任务隔离环境中转义正文、验证授权结果和字段、单次填充槽位，复用离线 ECharts 和现有交互表格。模型和数据均不能提供模板源码。v1 保留原页面生成路径。回退整个 Worker 镜像即可。

## 数值边界

显式数值单元格、指标、v2 统计引用、普通图表 y、快照 columns、合计和差异核对可读取规范十进制文本。前导零编码、带单位文本、千分符、指数格式均不自动转换。仅文本字段保持原值。图表和交互数据仍受精度限制，需显式选择显示精度时在 SQL 中处理。统计引用优先使用字段名。v2 章节中引用原表列号时，若该列不在本节投影中，生成器要求改用明确字段名。页面合计行不占用 SQL 行号。绑定不会核实模型自行撰写的因果关系。

## 221 开发环境对照记录

2026-12-24，qwen3.8-27b，同一模拟工作簿、同一提示词。请求按状态分组，数值以十进制文本返回，输出应付柱图与明细、核对总额、引用查询首行并进行桌面验收。耗时按业务任务记录，模型用量取主分析回合。

| Worker | 任务 | 秒 | 请求 | Token |
| --- | --- | ---: | ---: | ---: |
| fallback41-dev | fb191ceb-87ef-4a45-a212-8451dab2b493 | 216 | 17 | 408936 |
| report46-dev | 14b933c7-5cad-407c-8d07-06c9420baef4 | 185 | 16 | 426311 |

旧版两次合计字段报错后转入代码交付。新版装配六次，标签范围、摘要缺少引用、修改不存在的章节、文件名冲突各失败一次，成功两次，最终保留一份 HTML。三次 SQL 分别取分组、明细和总计。离线 Edge 验证 86 行与工作簿一致，筛选待交收得到 6 行，柱图金额 302142 和 27045，总额 329187。主回合 Token 增加约 4.2%。样本各一次，查询计划和页面内容有差异，无法推断稳定收益。

中间开发任务 b124a675（越界和参数错误交替）及 34444541（统计类型不匹配）由研发主动停止并保留记录。历史请求的隔离回放仅验证生成路径，未作为真实模型成功样本。
