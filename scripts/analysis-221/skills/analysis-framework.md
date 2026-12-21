

### Optional analysis methods

Use only advertised tools. runtime_python_analysis_catalog identifies unknown references, runtime_python_analysis_profile accepts a dataset or all:true, runtime_python_analysis_discover lists authorized programs. runtime_python_analysis_explore returns scratch results. Prefer existing SDK capabilities when adequate. For joins, aggregates or windows use runtime_python_analysis_query with known references. For custom logic combine Polars and DuckDB through analysis_sdk.read_table and query. Reuse verified outputs when scope and parameters match. Implement only missing operations. The analysis_sdk module CLI remains compatible.
