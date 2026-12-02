# Report Engine 第一阶段接口

## 现有接口与职责

| 入口 | 输入 | 输出 |
| --- | --- | --- |
| `data-acquisition/scripts/runtime_jsonl.py` | Runtime 输入清单、供给 Catalog、冻结 JSONL 和声明的字段 | 已核验行数、字段计数、证据引用、快照身份和供给状态 |
| `report-generation/scripts/build_report.py` | 报告描述、冻结工作区和新输出目录 | 绑定后的报告数据、HTML、可选 PDF 和 SHA-256 回执 |
| `report-designer/scripts/reportkit.py` | 已绑定的报告数据 | 使用共享 CSS 的专业报告 HTML |
| Frontend Resource Hub `/api/v1/report-pdf` | 已渲染 HTML、字节长度及摘要 | 由受控 Chromium 生成的 PDF |

## 统一描述

`schemas/report-descriptor.json` 定义 `runtime-report-descriptor.v1`。报告描述指定标题、类型、主题、布局、章节和组件顺序。已有两套主题 `corporate-blue`、`financial-research` 和两种布局 `stacked`、`cards` 可供选择。本阶段组件为正文、结论、风险提示、指标卡及汇总表格。

指标卡和表格的 `data_ref` 使用 Catalog 中的原样 `datasetReference`。指标选择器支持 `row_count`、`null_count` 和 `missing_count`。字段计数需提供 `field`。确定性绑定将已核验空集、字段缺失和未核验状态分开输出。描述中未经授权的引用、自填数值和脚本属性无法通过校验。文字及证据说明转义后显示。旧版描述继续走原有静态报告程序。

## 双格式与部署边界

```sh
python build_report.py --workspace . --description work/report-description.json --output output/report-build --pdf
```

任务内构建可组合 HTML 时需要已授权的 `report-generation` 和 `report-designer` Skills。受信宿主启用 `--pdf` 时，使用其已配置的 `HUB_URL` 和 `HUB_TOKEN`，只向现有打印服务提交渲染好的 HTML。任务中的 PDF 导出继续使用既有授权入口。HTML 和 PDF 共享一次数据绑定，构建回执记录冻结输入版本、描述摘要及各文件 SHA-256。交付目录只发布合同要求的产物，报告 JSON 和构建回执供 Runtime 内部核验。

## 本地验收范围

使用 LiveData 已核验冻结事实生成两种格式。验收覆盖 1 行 InnoDB 状态与已核验空事务集、HTML 证据链接、360px 和 1200px 离线浏览，以及 75 行长表的 PDF 跨页表头和末行。Skill 按实际下发目录装载时，HTML 与仓库路径执行生成的文件字节一致。完成 15 项 Python 回归。动态图表、专业扩展组件和正式 Java 归档纳入后续验收。
