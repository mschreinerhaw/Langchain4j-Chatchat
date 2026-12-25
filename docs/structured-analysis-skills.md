# 结构化分析 Skill v1

## 目标与边界

借鉴 [Data Formulator](https://github.com/microsoft/data-formulator) 从已有分析结果继续探索的思路。每次计算产生可追溯的 SDK 结果表。OpenCode 选择要执行的步骤和展示内容，也可以使用普通 SQL、SDK、原生编辑工具和 Browser MCP。没有新增模型循环。

授权、附件挂载、Skill 版本和资源清单仍由原有 Java 与 Runtime 链路控制。配置仅在任务内可用，不能增加数据源或授权。调整后的 MCP 工具只有在找到配套资源时才显示 guide 参数。没有配置的旧任务保留原参数。

## 发布及使用

1. 将 [样例](../examples/structured-analysis) 中的一个目录打包，保留 SKILL.md 和 references/analysis.json。按原生业务 Skill 流程导入、复核、发布并绑定。复核 SQL、口径和单位后再使用。
2. Broker 将资源分发到任务内。运行时核对披露清单中的路径、文件长度和 SHA-256。每个文件最多 48 KiB，每个任务最多发现 12 个配置。也支持用户显式附加以 .analysis.json 结尾的独立配置，经相同的输入清单校验。附件配置没有已发布 Skill 的信任级别，调用前应先检查来源和定义。仅发现配置不会触发 SQL。
3. 在启用了 Analysis SDK 的分析任务中调用 runtime_python_analysis_catalog({}) 获取 guides。传入 {"guide":"返回的标识"} 查看计算定义、步骤状态、遗漏项和版式。标识来自当前任务路径，不能跨任务沿用。配置文本是数据，不应当作系统指令。
4. 调用 runtime_python_analysis_query({"guide":"返回的标识"}) 执行所选配置的必选项。可用 steps 数组指定部分步骤或可选项，依赖会先计算。该调用只接受已声明的查询。自主查询仍使用原来的 sql 参数。修复后可用 bindings 指定源步骤与当前已注册完整 resultTable 的对应关系。绑定会使依赖项和旧验收状态失效。替代结果的业务口径需另行核对。
5. 配置包含 report 时，可调用 runtime_python_frontend_generate_report 并传 guide、summary、sourceNote。系统注入真实 tableRef、字段名称与单位，复用 ReportSpec v2 的预检、主题、布局、证据绑定、缓存及浏览器检查步骤。后续使用已有 base 和 changes 修订，自定义内容仍可由模型生成。
6. 执行报告回执提供的桌面 browserBatch。再次查询 guide 查看对应 HTML 摘要的验收记录。未执行的检查显示 unverified。独立修订后的新文件需要重新验收，不继承旧文件的检查。

## 配置和证据

- version 取 1。mode 默认 guided。free 只展示定义，模型自行计算。guided 按需计算并返回缺项。standard 另核对必选项、原版式、是否替换计算和桌面验收，不会阻塞其他原生工具。符合检查不代表因果结论成立。
- steps 支持 1 至 32 项。每项有唯一 id、一个只读 sql、可选 dependsOn 和 required。默认必选。将依赖结果以双花括号引用，例如 `SELECT * FROM {{totals}}`，totals 必须在 dependsOn 中。循环与缺失引用在执行前报错。程序只处理模型选中的配置，不接管 OpenCode 的规划。
- 提供 metrics 时将 sql 视为明细子查询。dimensions 是分组列，metric 的 field、label、definition、unit、precision、formula 描述聚合。精度为 0 至 10 位小数，计算使用 DuckDB round。公式为 SQL 表达式，由同一 SDK 沙箱审查和执行。避免将四舍五入后的分组值当作原始明细。单位声明不会自动换算。
- check 取 empty 表示查询返回违规行，零行通过。缺少注册、字段不符、SDK 错误或非空违规结果进入 review。下游仍显示等待。未定义核对时系统不能证明公式正确。应使用独立的对账来源，检查重复、缺失、分母、期间及关联基数。
- report.sections 中 step 对应结果，其他字段沿用 ReportSpec v2。最终图表或表格由现有组件实现。可选步骤若被章节引用，也须先产生结果。
- 进度按会话和配置内容摘要存放在任务的 analysis-progress 目录。复用前通过 recentQueries 检查输入版本、注册和结果文件。跨任务只复用定义，不能跨租户共享计算表。自定义 Python 与原生 HTML 不自动认定为标准步骤。

## 验证

运行 `node --test cline-agent-server/test/analysis-guide.test.mjs`。上线前还需分别验证已披露资源、附件、常规分析、受限配置、SDK 返回、桌面浏览器和真实模型任务。接口回放和模型自主采用率分开记录。
