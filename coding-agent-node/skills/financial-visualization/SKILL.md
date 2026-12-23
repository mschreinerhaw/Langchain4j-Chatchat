---
name: financial-visualization
description: Render financial analysis and exploratory reports with semantic colors, market-specific rise/fall conventions, stable comparison palettes, clear units and legible Chinese labels. Use for financial-auto, financial-cn and financial-international visualization style profiles, market movements, portfolio comparisons, allocation and financial report charts.
metadata:
  version: 1.0.3
---

# Financial visualization

Reuse verified results first. For structured inputs prefer DuckDB analysis_query for the requested calculations and SDK tools for verification and rendering. One ordered result can serve several charts. Set tableRef once on the report, use x,y for series and row (1-based) plus columns for a snapshot. After custom parsing, bind the typed frame with analysis_sdk.query(sql, tables={"stage": frame}) and resume DuckDB analysis before rendering. Write code only where SQL and available components cannot meet the request or the user explicitly requests it.

Bind quantities in prose directly to verified SQL results. Set tableRef on the report or section. Use {{cell:1:2}} for row 1 column 2, {{stat:min:2}} to {{stat:max:2}} for the result range. Use first, last or delta (last minus first) only on ordered results. Use sum only for additive rows. For derived measures prefer SQL aliases. Keep interpretation in your own words. Avoid unsupported claims about peaks or causes. After direct HTML edits use explicit browser steps because generated checks belong to the original revision.

For an offline HTML report with SQL results, use the advertised `runtime_python_frontend_generate_report` first. It embeds the data, charts, navigation and expandable values. Keep the output small by sending the report spec directly. Avoid hand-written HTML, JS, Python or browser chunks for supported charts.

- Copy exact `resultTable` IDs from query receipts. Adapt `reportBinding.draft` with a title, summary, and one section per comparison. Reuse IDs across sections.
- One-row snapshot: use `{title,tableRef,columns:["fieldA","fieldB"],conclusion}` with real numeric fields of the same unit. Repeat for other groups using the same tableRef. This requires no extra SQL.
- Multi-row comparison: use `{title,tableRef,intent:"comparison",x:"label",y:["measure"],conclusion}`. Include source coverage and units. Use text sections for empty evidence.
- Use the default financial-light theme consistently. Replace draft chartType with intent per section: trend for ordered time, ranking for sorted categories, comparison for levels, change for signed changes, relationship for numeric pairs, composition only for disjoint parts of a whole. Never combine a total with its components in a donut. Use options.unit or options.format (fraction for 0.15, percent for 15). Explicit chartType overrides intent.
- On binding failure, retry with the tool's recovery refs and actual fields. Include sources and limitations in sourceNote before browserBatch on desktop. If the HTML meets all requirements and passes preview, finish with a brief answer. Avoid duplicate files unless requested or required. Reserve custom code for requirements the tool cannot express.

Use this Skill for financial charts and the `financial-*` presentation profiles. It governs presentation, not business definitions, investment decisions or data access. Choose chart types and project structure autonomously using actual task data. It does not grant tools, extra network access, new queries or permission to reinterpret fields.

For custom financial plots, read [references/style-guide.md](references/style-guide.md) before preparing a financial plot. Resolve `reportPresentation.styleProfile` from the frozen task context. Only for custom Python rendering, use the available stateless constants and helpers in [references/financial_style.py](references/financial_style.py) in your own workspace code; they need no extra packages. Adapt presentation only, never rewrite source amounts, signs, adjustment basis or units. Keep the chosen profile and color meaning in the figure legend/caption and report.

The profiles are Runtime OS presentation conventions, not a claim that one palette is a universal regulatory standard. For a known mainland-China market, use red for an observed rise and green for an observed fall. Hong Kong and many international displays use the opposite convention. An explicit user convention takes precedence and must be labelled. Unknown or mixed market conventions require neutral plots or clearly separated labelled panels, not a guessed sign palette.

Absolute positive balances, asset values, revenue and category totals are not rises. Use stable blue/teal/purple/ochre series colors for comparisons and allocation; reserve directional red/green for actual change/return with a known reference. Do not apply financial colors to unrelated nonfinancial analysis merely because the UI offered a financial style.

Present figures in the order a reader checks them: identify the security or portfolio and reporting period, compare against a clearly labeled benchmark or prior period, then explain the drivers with drill-down charts or tables. Keep the same units and scales in comparable panels. Label currency and magnitudes (such as CNY millions or 人民币亿元), and distinguish return (%), change in a percentage rate (percentage points), and basis points. Use signed values and a visible zero line for contribution, return bars and P&L; keep zero-based axes for amount bars. Pair color with signs, direct labels or line styles.

- For price, NAV or returns, use chronological lines with aligned dates. For relative performance, use a common stated base date and basis when rebasing to 100, and distinguish adjusted price from total return. Missing observations appear as gaps. Plot drawdown separately with its zero baseline and disclose the measurement period. Use candlesticks only when actual OHLC fields and trading-period context are available.
- For holdings and allocation, use sorted horizontal bars for label readability and a 100% stacked bar only when categories share a valid whole. For signed attribution, use diverging bars or a waterfall with traceable start, changes and end. Avoid 100% stacks for signed data. Put small categories and full names in an adjacent table when labels would collide.
- Separate unrelated units in aligned panels, such as price and trading volume or return and drawdown. Label periods, benchmark/adjustment basis, provider or source reference and coverage near the chart. A tooltip may show exact currency or basis, but the downloadable and print versions need visible units and a readable legend.

When separate image artifacts are requested, export actual PNG/SVG or offline Plotly artifacts supported by the task. Keep axes, units, dates, source coverage and legends readable; preserve the same series colors across charts. Never edit an archived PNG's pixels to simulate a correct semantic plot. Generate the intended styling in the original plotting code and submit it through the normal delivery manifest. Use `plotting` and `runtime-report-delivery` as useful, without a fixed execution sequence.

For offline HTML, prefer the advertised `runtime_python_frontend_generate_report` with a verified `reportBinding.draft` or narrative sections for empty evidence. Check dates, units and scope before selecting sections. Use `echarts-resource-delivery` for custom charts or Hub assets. Apply the same resolved financial profile and underlying series to the viewer report and the offline package.
