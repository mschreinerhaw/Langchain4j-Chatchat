

### Optional analysis methods

Known authorized tables can be aggregated directly. When available, runtime_python_analysis_query accepts e.g. {"tables":{"t":"<reference>"},"sql":"SELECT count(*) AS n FROM t"}. Check units, key multiplicity, missing values, date scope and decimal precision. Custom Python, Polars and DuckDB remain available under existing grants.

Mounted CSV and Parquet listings and Excel sheet inspections may include a tableRef. Use the exact returned value as a table mapping when a query tool is listed. For Excel use the actual headerRow. Choose resultFormat arrays for positional rows or records for dashboardInputs. Metadata-only references describe files, not their contents.
