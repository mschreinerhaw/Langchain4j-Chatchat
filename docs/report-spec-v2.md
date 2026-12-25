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

financial-light 默认启用浅色页首、白色卡片和金融蓝图表。通过 options.roles 按系列名声明 benchmark、history、auxiliary。benchmark 和 history 折线默认使用灰蓝虚线，普通多系列按同一份报告内的系列名复用颜色。options.colors 支持按系列名指定 #RRGGBB 色值，显式样式优先。保留 enterprise-blue、dashboard-dark 和自定义前端入口。

金融图表使用图表蓝 #2478E9、辅助紫 #8B5CE7 和中蓝 #5289BD。排名横条按第一系列降序显示，保留并列项的原顺序，空值排在最后。表格、数据绑定与联动仍按原类别取值。独立系列按非零绝对峰值的最大相邻倍数划分两组，达到 20 倍时使用双轴，图例标注刻度方向。堆叠、基准及历史对照共用刻度。面积采用单色低透明度填充。一般数值显示千分位、最多两位小数，百分比保留两位小数，非零微小量保留有效数字。

仅在源数据明确表示涨跌、盈亏或增长时声明 options.semantic 为 priceChange、profitLoss 或 growth。主题也识别含义明确的系列名，如盈亏、涨跌幅和增长率。正值为红、负值为绿、零为中性。可用 neutral 关闭名称推断。普通增减、负数、百分比和 intent change 均不自动推断涨跌。K 线以收盘与开盘比较。普通热图单色，带语义的热图以零为中点。漏斗图 chartType 为 funnel，按输入顺序展示单个非负系列。下面是复用同一结果表的章节示例。

```json
{"title":"指标与基准","chartType":"line","tableRef":"<resultTable>","x":"period","y":["current","reference"],"options":{"unit":"元","roles":{"reference":"benchmark"},"colors":{"current":"#2478E9"}}}
```

## 资源版本与组件发现

服务版本、ReportSpec 协议版本、报告修订号和资源版本分别用于不同用途。Hub 的 `GET /api/v1/report-spec` 和 `/assets/spec2/manifest.json` 返回相同清单。resourceVersion 由组件文档、页面布局、CSS、金融主题脚本和客户端脚本的 SHA-256 摘要共同确定。ECharts 由 SDK 单独校验。Worker 生成报告和读取文档前验证本地资源，共享服务无须接收分析数据。构建命令见 [模板构建](report-layout-build.md)。

通过 `runtime_python_analysis_get_api` 查询 `ReportSpec.components`，按需查询 `ReportSpec.table`、`ReportSpec.chart`、`ReportSpec.kpi`、`ReportSpec.ranking`、`ReportSpec.risk`、`ReportSpec.reconcile`、`ReportSpec.returns`、`ReportSpec.auto` 和 `ReportSpec.quality`。目录列出每个组件的常用参数，实例沿用授权 tableRef 和原字段名。版本可从文档 resourceVersion、装配 report.evidence.reportSpec.resourceVersion、HTML 的 script#report-spec 和浏览器 reportQuality.resourceVersion 核对。文档为 Worker 离线副本，外部 Hub 独立发布不会自动更新既有镜像。

在仓库根目录可执行以下只读检查。第一个命令仅下载资源与文档，离线检查时将 URL 换成短横线。第二个命令对可信 HTML 使用断网的桌面浏览器，浏览器通道可省略。

```sh
node frontend-resource-hub/verify-report-bundle.mjs http://127.0.0.1:18241 report.html
python deploy/docker/python-runtime/analysis-sdk/tests/check_report_browser.py report.html msedge
```

自动布局在原有行列数判断上增加列宽估算、长标题、段落和类目密度。显式 span 和 layout 优先。视觉检查区分确定错误和可能受字体、视口、滚动位置影响的警告。页面报告 warnings 和 repairs，批量及缓存验收仅回传各前八条。标签检查每图最多取 180 个可见绘制文本，遮挡检查抽查视口内元素的中心，不能覆盖所有视觉问题。修改章节通过 base + changes 传递差量，为核对来源并交付离线文件，最终 HTML 仍完整生成。

### 221 研发验证记录

共享 Hub 18220 返回 professional-report 1.0.2，ReportSpec v2 文档与模板未发布，旧研发实例 18229 返回五个主题且缺少布局文件。独立 Hub 18240 提供十一项文档和资源版本 2-954996efc024ba50，Worker 模式 quality。旧实例未替换。不要将服务健康检查版本 1.0.0 当作资源版本。

- 默认任务 c4885c44-8ea7-493b-8491-0057907a8e46 未指定工具或协议，实际使用 v2。耗时 143 秒，16 次主分析请求，413025 Token。装配五次，失败两次，最后交付四章，桌面自动调整了首行不平衡的章节。
- 文档任务 9ceda531-18e5-450c-9f3f-ae726934a8cc 实际查询目录与核对组件，文档和报告的资源版本一致。耗时 141 秒，15 次主分析请求，375999 Token。模型图中把合计与分组并列展示，需按业务目的复核。
- 两项任务均使用模拟工作簿。首轮测试任务 61163b49 在指标卡脚本异常后停止，已作为离线回放样例验证。组件核验和渲染通过不代表所有文字解释已获得证据支持。

### 核对组件与质量回执补丁

报告中的 compare 只适用于同粒度的两个独立指标。SDK 拒绝同一列自比较，也检查核对章节内明确的“无差异”“差额为零（数字 0）”等表述是否与显示行矛盾。这项检查仅覆盖有限表达，不能证明业务口径一致。表头和指标卡遇到已经带同一括号单位的标题不会再追加单位。批量桌面回执和复用回执均单独保留 reportQuality，避免将质量摘要误计为用户验收步骤。

任务 7e14646f-051d-43d4-a34c-e9649b8f02ff 证实了旧版文档与批量回执的版本传递，但模型将不同含义的数值相减后宣称无差异，未作为合格内容样例。新版拒绝该请求。最终独立研发实例端口 18241，资源版本 2-224cbd4dad03e4eb，Worker 为 report52-dev。上方记录的 18240 与 2-954996efc024ba50 是前一轮验证环境。

最终联机任务 1072c6e4-13bb-4dff-83b5-3cf331013b33 明确要求查阅组件文档，未指定协议版本。模型查询 ReportSpec.components 和 ReportSpec.reconcile，完成 1 次 SQL、1 次装配、1 次浏览器验收。耗时 78 秒，主分析回合 8 次模型请求，173465 Token。Worker、两个文档回执、研发 Hub 18241、装配回执、批量验收和归档 HTML 均核对到 2-224cbd4dad03e4eb。离线 Edge 在 1200 和 1440 宽度下无报错或警告。HTML SHA-256 为 036d832eac3a9d3af9a7fd1f341c29350435d9a314627c3089e0b88beb7c57bc。此任务未要求逐笔明细，不能与前一轮四章节任务直接比较性能。

## 组件编排与发布

frontend-resource-hub 管理离线前端资源、组件目录与页面代码生成。Worker 通过同版本离线包生成 HTML。Java 继续控制授权与交付。OpenCode 可以通过 ReportSpec.components 发现组件，通过 ReportSpec.<id> 获取精确参数和示例。首次查询后按 SDK 返回的文档摘要校验本地目录，在当前 MCP 进程缓存精确主题。其他引擎和模糊匹配仍调用 SDK。

| 组件 | 输入 | 行为 |
| --- | --- | --- |
| dashboard | fields 首列为有序唯一期间，其余为完整数值列 | 独立刻度的趋势卡片显示最新和上一期，单行退化为快照 |
| benchmark | x 为期间，y 为主数据、基准两列，声明同一单位 | 默认基准虚线，单行改为比较柱图，保留显式 chartType |
| ledger | fields 为授权投影 | 可选择单列或全表搜索，筛选后导出和查看明细 |

possibleInterpretationConflicts 是待复核提示。按显示顺序检查明确指名指标的严格连续升降，按 compare 检查“均高于、均低于、均等于”，并标记部分未经限定的因果措辞。textSection 为 0 表示摘要，章节和行从 1 开始。排序依据、时间粒度和因果证据需另行核实。没有提示不代表结论成立。

### 联合发布

部署机使用 deploy/report-pair.py 管理两个本地 Docker 镜像。每份发布清单记录 hub、worker 两个完整 sha256 镜像 ID 以及 resourceVersion。指定两个 daemon 时使用 --hub-host 和 --worker-host。发布锁默认位于 /run/lock/report-pair.lock。先验证候选资源和组件接口，再发布。保持任务入口排空直至切换完成。

```sh
python3 deploy/report-pair.py verify next.json --worker-host "$WORKER_HOST" --adapter "$ADAPTER"
python3 deploy/report-pair.py apply next.json --current previous.json --worker-host "$WORKER_HOST" --adapter "$ADAPTER"
python3 deploy/report-pair.py check next.json --worker-host "$WORKER_HOST" --adapter "$ADAPTER"
# 回退
python3 deploy/report-pair.py apply previous.json --current next.json --worker-host "$WORKER_HOST" --adapter "$ADAPTER"
```

环境适配器由部署机保管。status 输出含 hub、worker 以及内网 Hub 地址 url 的 JSON，idle 在有活动任务时返回非零，activate 接收 Hub 和 Worker 两个镜像 ID，负责切换、等待健康并支持重新激活旧版本。禁止在适配器中动态解析标签。apply 会核对现有和候选镜像内的五个文件、Worker 模式与在线资源，激活或复核失败会调用旧版本适配器并复核。强制中断、宿主机断电或回滚本身失败时须检查两侧状态。旧版共享 Hub 缺少资源清单时不能直接作为 previous，需要先恢复原部署配置、保留原镜像并通过独立实例建立可校验基线。

### 221 联合发布验证（2026-12-24）

共享 Hub 18220 与 Worker 使用资源版本 `2-fd9557b9a0ce68c4`。实际恢复入口是 Docker 启动脚本和配套的服务清单。运行中的 Hub 容器由原启动函数恢复，沿用环境、网络别名与端口。部署机的 report56 目录保留 shared-adapter、pair55.json、pair56.json 和 executor 配置备份。切换前检查空闲任务，切换后用 report-pair.py check 复核镜像与实际资源。API 镜像独立回滚。任务总 CPU 仍是 2 核，隔离执行环境从 0.5 核调整到 1 核，Worker 留 1 核。此配比仅在研发环境试用。

普通模型会话的当轮上传文件在 visual 模式下可直接进入授权分析。显式工具、可用工具、已有计划、联网和文档工作流不走这条捷径。绑定业务助手的会话仍按原权限流程处理。SQL 导出格式和报告绑定分离。对已有完整分组结果，普通 DISTINCT 在投影覆盖全部分组键、顺序和范围匹配且结果文件通过核验时可复用。DISTINCT ON、不同过滤、LIMIT 等场景不走这条捷径。

同一附件和请求，任务 2ca20530 用时 90.79 秒，13 次分析模型请求，316988 Token，浏览器内部耗时 12.585 秒。任务 673d9480 用时 78.087 秒，11 次分析模型请求，236569 Token，浏览器工具端到端 6.025 秒。两次均单次装配成功。后者 4 次 SQL 均为实际计算。两次模型自主选择了不同的 SQL 和浏览器调用形式，不能用两次结果推断单项改动的平均增益。

### 复用 Excel 扫描与分组结果

在现有快速检查预算内，excel_inspect 和 analysis_catalog 可返回 scan。scan.tableName 对应 scan.headerRow 下的完整数据区。列位置从 1 开始，每项为类型与去重数，仅覆盖已完整统计且无空值的单一类型列。候选表头前的标题不计入 scan.rows。nonEmptyRows 仍按原始表头统计。扫描结果不含原始值，不能由去重数推断类别名称或筛选后的行数。

- 保留原快速检查预算，最多 8 张表、文件 128 KiB、每张表扫描 512 行。超出预算不宣称完整。该限制仅用于现有元数据检查，DuckDB 查询路径不受影响。
- 遇到截断、空行分段、重复表头、公式错误或无法确定的数据布局时，继续使用原有探查工具。缓存命中时，excel_read 附带整表引用，返回的单元格仍限于请求范围。
- 口径明确时直接计算请求的全部指标。需要确认类别时，可按类别与目标维度一起分组，再从结果表选择对应行。按原表重新聚合之前先核实分组粒度、过滤条件、空值和可加性。
- 分组结果只有一行时也可以使用 ledger。图表、指标和可筛选汇总表可共享同一个 tableRef。逐笔分析需要更细的证据。OpenCode 仍可选择读取单元格、执行额外校验或编写自定义代码。

### Registered snapshot semantics

OpenCode's default inventory preview keeps bounded source names, grain and declared labels for observed fields alongside the original queryBindings. An explicit paged read still accesses the complete inventory. Declarations describe the producer's interpretation. Compare them with the observed schema and the scope of the question before drawing conclusions.

For native JSONL snapshots, use `runtime_python_analysis_catalog({})` to map a physical SQL tableName to its supply alias by path. The two numbering schemes can differ. Use `runtime_python_analysis_catalog({"semantics":"s1"})` with the actual alias to obtain the verified source context and the exact tables mapping. Follow nextOffset using offset for wide schemas. No lookup accepts an arbitrary file path. Invalid metadata bindings do not authorize fallback to another dataset.

SQL receipts attach sourceSemantics to the source, never directly to a derived expression. Registered results retain sourceAliases in the catalog. Code labels only describe fields. Without an explicit mapping, preserve categorical codes and report the missing definition. Compare categories in a single grouped query where appropriate. Repeating a filter cannot establish an undocumented meaning.

### Business dictionary on snapshot registration

Use the authorized output schema's `definition` for the table grain, keys and field definitions. For LiveData auto-registration the same declarations can travel in a `response_columns` object. Existing arrays remain supported. For example

```json
{
  "recordMeaning": "One dispatched parcel",
  "grain": "one row per parcel",
  "primaryKeys": ["parcel_id"],
  "columns": [
    {"name":"parcel_id","dataType":"string"},
    {"name":"route","dataType":"string","description":"Route code","valueLabels":{"01":"East","02":"West"}},
    {"name":"cost","dataType":"decimal","unit":"cent","currency":"USD","statisticDefinition":"Cost after rebates"}
  ],
  "relationships":[{"field":"route","targetTemplateId":"routes","targetField":"id"}]
}
```

For a registered JSON schema use `properties` keyed by field name. The snapshot reader accepts `valueLabels` or equal-length `enum` and `enumNames` arrays. A raw enum list provides no labels. Invalid, duplicate or oversized mappings are omitted as a unit. Supported mappings have up to 64 entries with keys up to 48 characters and labels up to 96. Use strings for codes with leading zeros. Existing snapshots remain immutable. A change to a source declaration applies to subsequent acquisitions after publishing its schema.

The MCP inventory shows compact hints. Request `analysis_catalog({"semantics":"s1"})` for details and `analysis_catalog({"semantics":"s1","field":"route"})` to page through a codebook using `nextOffset`. A directed relationship is resolved to a target alias only when a single verified snapshot matches the target template and both fields were observed. Ambiguity is flagged. Do not infer join cardinality, currency conversion or an unknown code from the declaration. Validate these against the authorized evidence before making a claim.

## 任务级展示字典

OpenCode 可在工作区维护 UTF-8 文件 `work/catalog.json`（不超过 128 KiB）。更新时合并已有条目，键使用查询回执的完整 resultTable 和真实列名。例如

```json
{"version":1,"tables":{"r_0123456789abcdef0123":{"fields":{"row_count":"符合条件的记录数"}}}}
```

章节显式 labels 优先，其次复用同一结果中口径一致的明确标签，再查字典。无映射时保留原字段。字典仅影响展示，不改变取数、单位、授权和证据。更新后重新装配会检查字典摘要。中文报告的 evidence.unlabeledFields 可用于定位待核实的英文别名。

字段名称不能证明统计口径。按行计数时应说明行粒度，独立事件计数需要验证事件键和状态关系。行为结论应限定在实际覆盖的日期范围内。

### 发布校验

Broker 的 stageNativeSkills 将内置指引写入任务工作区，Worker 提供 MCP 回执与装配。部署前运行 `python3 scripts/verify-analysis-skills.py --broker BROKER_IMAGE --worker WORKER_IMAGE`。独立 Docker 守护进程可用 `--worker-host` 和 `--broker-host` 指定。该脚本核对数据获取、Python 分析、金融可视化和报告生成四份 SKILL.md 的内容摘要。它不检查其他资源，也不能证明模型实际调用了 Skill。上线后用新任务分别核对工作区、skill 工具回执和最终报告。
