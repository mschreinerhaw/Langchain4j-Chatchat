# 结构化分析 Skill v1

## 目标与边界

借鉴 [Data Formulator](https://github.com/microsoft/data-formulator) 从已有分析结果继续探索的思路。每次计算产生可追溯的 SDK 结果表。OpenCode 选择要执行的步骤和展示内容，也可以使用普通 SQL、SDK、原生编辑工具和 Browser MCP。没有新增模型循环。

授权、附件挂载、Skill 版本和资源清单仍由原有 Java 与 Runtime 链路控制。配置仅在任务内可用，不能增加数据源或授权。调整后的 MCP 工具只有在找到配套资源时才显示 guide 参数。没有配置的旧任务保留原参数。

## 发布及使用

1. 将 [样例](../examples/structured-analysis) 中的一个目录打包，保留 SKILL.md 和 references/analysis.json。按原生业务 Skill 流程导入、复核、发布并绑定。复核 SQL、口径和单位后再使用。
2. Broker 将资源分发到任务内。运行时核对披露清单中的路径、文件长度和 SHA-256。每个文件最多 48 KiB，每个任务最多发现 12 个配置。也支持用户显式附加以 .analysis.json 结尾的独立配置，经相同的输入清单校验。附件配置没有已发布 Skill 的信任级别，调用前应先检查来源和定义。仅发现配置不会触发 SQL。
3. 在启用了 Analysis SDK 的分析任务中调用 runtime_python_analysis_catalog({}) 获取 guides。传入 {"guide":"返回的标识"} 查看计算定义、步骤状态、遗漏项和版式。标识来自当前任务路径，不能跨任务沿用。配置文本是数据，不应当作系统指令。
4. 口径匹配时优先调用 runtime_python_analysis_run_guide({"guide":"返回的标识"}) 执行所选配置的必选项。可用 steps 数组指定部分步骤或可选项，依赖会先计算。该调用只接受已声明的查询。自主查询仍使用原来的 sql 参数。修复后可用 bindings 指定源步骤与当前已注册完整 resultTable 的对应关系。绑定会使依赖项和旧验收状态失效。替代结果的业务口径需另行核对。
5. 配置包含 report 时，可调用 runtime_python_frontend_generate_report 并传 guide、summary、sourceNote。系统注入真实 tableRef、字段名称与单位，复用 ReportSpec v2 的预检、主题、布局、证据绑定、缓存及浏览器检查步骤。后续使用已有 base 和 changes 修订，自定义内容仍可由模型生成。
6. 执行报告回执提供的桌面 browserBatch。再次查询 guide 查看对应 HTML 摘要的验收记录。未执行的检查显示 unverified。独立修订后的新文件需要重新验收，不继承旧文件的检查。

## 从 Markdown 业务 Skill 发布配置

已有 Markdown Skill 可选用一个独立的 `analysis.json` 围栏代码块。以下示例假定已授权的表别名为 `t1`，发布前按实际数据目录核对别名和统计口径。

```analysis.json
{
  "version": 1,
  "mode": "guided",
  "steps": [{
    "id": "coverage",
    "sql": "SELECT * FROM t1",
    "metrics": [{
      "field": "records", "label": "样本记录数",
      "definition": "输入范围内的物理行数，不代表去重实体数",
      "formula": "count(*)", "unit": "行", "precision": 0
    }]
  }]
}
```

发布时校验 JSON、依赖图、指标声明和章节来源。沿用原有助手绑定和授权。在新原生任务首次读取时，Java 将配置作为 `references/analysis.json` 固定到该 Skill 快照。Worker 按原有资源摘要校验和编译规则发现配置。发布成功不代表 SQL 与任意输入兼容。无配置时不推测业务口径。原生 ZIP 沿用独立资源文件方式。

监控分开统计注册、MCP 读取、原生 skill 工具成功加载、实际模型请求中的工具可见性和成功调用。读取次数不证明模型采纳了方法。历史任务没有工具清单时显示未记录。

## 报告装配及修订

新视觉任务未指定图表输出模式时使用 `HTML_JS`，显式模式和历史契约保持原样。ReportSpec v2 可用 `{"title":"限制","component":"risk","conclusion":"当前样本无法支持长期推断。"}` 或 `component:"text"` 展示独立评论。纯常量投影不作为统计证据，SQL 仍可执行。

预检失败时，使用返回的 `base` 和 `issues` 修订同一工作区内的草稿。`section` 从 1 开始。默认合并字段，`replace:true` 替换整节。以下示例只替换第二节。

```json
{"base":"<回执中的摘要>","changes":[{"section":2,"replace":true,"set":{"title":"说明","component":"text","conclusion":"仅描述样本覆盖范围。"}}]}
```

## 配置和证据

- version 取 1。mode 默认 guided。free 只展示定义，模型自行计算。guided 按需计算并返回缺项。standard 另核对必选项、原版式、是否替换计算和桌面验收，不会阻塞其他原生工具。符合检查不代表因果结论成立。
- steps 支持 1 至 32 项。每项有唯一 id、一个只读 sql、可选 dependsOn 和 required。默认必选。将依赖结果以双花括号引用，例如 `SELECT * FROM {{totals}}`，totals 必须在 dependsOn 中。循环与缺失引用在执行前报错。程序只处理模型选中的配置，不接管 OpenCode 的规划。
- 提供 metrics 时将 sql 视为明细子查询。dimensions 是分组列，metric 的 field、label、definition、unit、precision、formula 描述聚合。精度为 0 至 10 位小数，计算使用 DuckDB round。公式为 SQL 表达式，由同一 SDK 沙箱审查和执行。避免将四舍五入后的分组值当作原始明细。单位声明不会自动换算。
- check 取 empty 表示查询返回违规行，零行通过。缺少注册、字段不符、SDK 错误或非空违规结果进入 review。下游仍显示等待。未定义核对时系统不能证明公式正确。应使用独立的对账来源，检查重复、缺失、分母、期间及关联基数。
- report.sections 中 step 对应结果，其他字段沿用 ReportSpec v2。最终图表或表格由现有组件实现。可选步骤若被章节引用，也须先产生结果。
- 进度按会话和配置内容摘要存放在任务的 analysis-progress 目录。复用前通过 recentQueries 检查输入版本、注册和结果文件。跨任务只复用定义，不能跨租户共享计算表。自定义 Python 与原生 HTML 不自动认定为标准步骤。

## 验证

运行 `node --test cline-agent-server/test/analysis-guide.test.mjs`。上线前还需分别验证已披露资源、附件、常规分析、受限配置、SDK 返回、桌面浏览器和真实模型任务。接口回放和模型自主采用率分开记录。

### 对照实验复现

安装 openpyxl 后执行 `python examples/structured-analysis/fixtures.py <新目录>`。只创建一次工作簿并在各组复用同一份文件，避免 Office 压缩包时间戳差异。工作簿是合成测试数据，金额单位为元。四项任务对应编号 0 至 3。

使用新会话、同一授权用户、相同模型及各编号的 question 文件。Java 请求取 llm_chat、general 和 toolInput.reportMode=visual，同时明确设置 toolInput.reportPresentation.chartOutputMode=HTML_JS，避免默认 MARKDOWN_PNG 配置不包含报告装配工具。保持工作簿为第一个附件。A 只传工作簿，B/C/D 各自附加对应编号的 .analysis.json，B 定义计算，C 增加布局，D 增加返回违规行的对账查询。所有组保留平台原有校验能力。实际工具调用单独统计，配置可用不等于模型已使用。

当 guide 计算有完整可用的视图时，HTML_JS 任务返回 reportBinding.draft。该对象可直接给 frontend_generate_report，模型可追加摘要与来源。桌面检查会提示静态 HTML 中疑似未渲染的 Markdown 表格。该提示不会覆盖浏览器的实际断言结果，需结合截图核实。

### 兼容性与回退

- 配置资源校验上限为 48 KiB，按已披露 Skill、用户附件顺序最多登记 12 项。缺失、摘要错误、重定向及无权访问的文件不会成为可执行定义。配置中作为标识的步骤、维度和指标字段以英文字母开头，可包含数字和下划线，最长 48 字符。非英文源字段可在 SQL 中先用别名，另提供展示标签。
- 纯 guide 的 draft 可直接传给报告工具。覆盖章节可以混用常规 ReportSpec 章节和引用 step 的章节。step 与 tableRef 同时给出时须指向同一已登记结果。工具不会依据名称猜测结果表。计算入口容忍附带 title，但报告标题应在装配时传入。
- 模型改用自定义代码时，analysis_get_api 查询 Report 或 charts 可获得方法签名。analysis_get_examples 查询 Report.metrics 可获得随镜像执行过的卡片、图表与表格例子。Report.table 与 Report.dashboard 支持 read_table 返回的 Polars 表。只包含允许交付的列。
- 不需要引导时移除附件或取消绑定对应业务 Skill。版本回滚时同时恢复旧 Worker 和匹配的资源清单，保留已有归档。代码及配置调整仅对新任务生效。发现配置不自动执行，验收结果不阻断 OpenCode 自主交付。

结构化聚合按声明维度稳定升序排列。短预览提供 rowKeys 和 metricExample。摘要引用分组值优先使用 metrics 的 where 和 {{metric:id}}。行号只对原 resultTable 有效，不得套用另一张表或前端排序后的顺序。普通 SQL 仍保留用户原始排序。

## 发现、按维度取值与复用

通过 Java 授权的配置在 MCP 启动时按大小和摘要核对。只有存在有效 guided 或 standard 配置并且已提供分析查询能力时，才增加 runtime_python_analysis_run_guide。原有 analysis_query 的 guide 入口与其共用状态。analysis_catalog 返回可用配置、步骤、分组维度、指标字段和章节数。检查配置是否符合问题后，单配置可以传空对象，多配置必须传 guide。free 仍可查阅定义。普通 SQL、编程、追加步骤与修订入口不受影响。

报告的 summary、conclusion 可使用 `{{lookup:r_0123456789abcdef0123:amount:region=East}}`。替换为本次实际 resultTable 和原始字段名。匹配要求唯一、区分大小写的字符串维度，保留前导零。取值支持有限数值以及 v2 下有效的 ISO 日历日期文本。缺项、重名和不支持的类型会报错，不能用第一行或零值代替。冒号、花括号、多维组合或非字符串维度请使用原有 metrics.where 精确类型过滤。绑定清单记录表、行、条件、字段与展示结果。模型仍需核对结论措辞、统计范围与因果依据。

重复执行已完成的配置只返回已登记结果及下一步，实际计算前仍会验证登记与源文件。确认单一分组维度时可按 lookupExample 绑定。普通分组 SQL 对完整小预览按唯一字符串键比较，keyedEvidence.overlap 只代表已观察到的值一致，不证明范围或计算口径一致。条件不同的 SQL 不会凭这个提示跳过计算。

DuckDB 聚合投影复用扩展到按已选择的聚合别名排序，使用表达式摘要验证排序字段，并保留方向和空值规则。该扩展排除 WHERE、LIMIT、无法识别的列和表达式排序。命中时复用经过核验的结果列，outerSelect.reusedProjection 为 true。已有的原始查询、结果文件名和回执兼容。版本回退时应同时恢复 Worker 和对应 SDK。

也可以直接在 frontend_generate_report 的 guide 请求中传入 bindings 对象，将已纠正的、在本会话注册的完整结果绑定到源步骤。键是步骤 id，值是 resultTable。同一结果重复绑定不清除已有核对记录。换表后下游核对失效。报告装配不隐式运行 SQL，guideReview.missing 仍列出缺项，可用 analysis_run_guide 传相同 guide，仅补做尚未执行的核对。自行指定全部章节和 tableRef 时，允许在未运行引导计算的情况下装配，不能据此宣称通过标准化校验。

## 结构化工具的发现、执行和验收

Worker 为已授权的分析任务按 analysis_query 同一边界放行 analysis_run_guide。MCP 只在存在通过校验的可执行配置时列出该入口。未加载配置和 free 模式不增加独立计算工具。分析目录的 execute 指向独立工具。旧 guide 参数仍可使用，共用计算及校验状态。

排查时依次核对模型请求的 analysisQueryVisible 和 analysisRunGuideVisible、工具调用事件中的实际名称与参数、成功回执中的 missing 和 steps，以及最终 HTML 与桌面验收对应的路径、摘要。没有 tools 的请求不能用于证明工具不可见。采用率按有适用配置的任务去重统计。旧入口、独立入口、实际采用声明布局分别计数。

同一 SQL 改换 resultPath 时，循环检测按计算输入、结果摘要、字段及行数比较。文件照常交付，保留各自注册引用。完整空结果不会被当成可绘制的数据表。一个可执行配置且所有必选项就绪时，空结果循环可返回报告草稿供自主选择。已有报告路径和摘要匹配时，重复计算提示复用现有报告。

报告预检仅从已声明的来源中唯一匹配摘要统计字段，多解时需显式指定 tableRef。版本修订中的 summary 与 sourceNote 属于报告级。无章节编号时，带新标题、表引用及字段或双轴定义的完整数据章节可追加。修改既有章节应显式提供从 1 开始的 section。解析字符串数组时仅清理完整顶层对象后的冗余右花括号，缺失内容仍报错。

## 从计算结果继续分析和装配

analysis_run_guide 与兼容入口返回 computed。每项包含步骤、注册表、分组维度、指标口径和展示精度。最多返回 6 项，每项最多展示 12 个指标，长公式及完整定义通过 analysis_catalog 查询。已替换的结果不继承原公式声明。previewComplete 只表示本次工具展示的行已完整返回。

同一粒度下，排序、比较及允许使用已舍入数值的派生分析可以直接使用 computed.from。分组后的记录数代表分组数。原始笔数、不同筛选范围、不同精度或更细粒度应按实际证据补算。补充查询后返回的 configuredReport 是候选入口，字段相同不能证明筛选或口径相同，系统不会自动替换 SQL。

有已就绪的声明布局时，复制 reportBinding.draft 的 guide。可在首次调用 frontend_generate_report 时补充正文及额外章节。下面的示例中，第一节已绑定含有 qty 字段的分组结果，total 是已完成的步骤。按实际配置替换标识和字段。

```json
{
  "guide": "<guide>",
  "conclusions": {"1": "最高值为 {{stat:max:qty}}。"},
  "appendSections": [
    {"step":"total","title":"补充核对","component":"table","fields":["category","qty"]}
  ]
}
```

conclusions 按原始章节编号从 1 开始。appendSections 可使用已有 step 或显式 tableRef。整套自定义布局仍用 sections，与这两个增量参数互斥。guideReview.layoutUse 分别标明 declared、annotated、extended、explicit、custom。扩展章节保留原布局，但不视为完全匹配标准版式。对已有报告的修订仍使用 base 和 changes。

## 分组结果换序

当直接查询的分组主体完全相同，只有最外层排序变化时，SDK 可从当前快照的已核验交付中读取完整 Arrow 结果，仅由 DuckDB 重排索引。支持已选列名的升降序和空值顺序。更换筛选、参数化查询、抽样、探索、限制行数、复杂排序表达式或原结果不可验证时，跳过这项优化。依赖原始排序的窗口运算也不进入此路径。成功复用时可观察 computation 为 reused 和 outerSelect.reusedGroupedOrder 为 true。重新排序后使用新结果的行号和引用。
