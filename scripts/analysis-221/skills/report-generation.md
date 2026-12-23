

### Optional analysis methods

When advertised, runtime_python_frontend_generate_report builds a complete offline HTML with chapters, different result tables, tooltips and expandable values. Adapt reportBinding.draft from SQL or supply {title,sections:[{tableRef:resultTable,chartType:"line",x:1,y:[2],conclusion:"..."}]}. Select only relevant results and measures. Data and JS are embedded, no row transcription or HTML chunks needed. Reuse browserBatch for desktop and phone. To revise one chart send {base:revision,changes:[{section:1,chart:1,set:{y:[3]}}]} and use the new path.

Use {{metric:id}} for values from a resultTable. Match periods, currency and units. Percent changes differ from percentage points. Follow the specified market convention for gains and losses. browserBatch checks charts and expandable details together.

Reuse verified results when the input version, permissions and parameters match. Use returned artifact paths, disclose sample limits and missing data. The same chart need not appear twice. A query report, custom visualization or native reply may be suitable depending on requested deliverables.
