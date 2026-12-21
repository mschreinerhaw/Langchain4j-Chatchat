

### Optional analysis methods

Known authorized tables can be aggregated directly. When available, runtime_python_analysis_query accepts e.g. {"tables":{"t":"<reference>"},"sql":"SELECT count(*) AS n FROM t"}. Check units, key multiplicity, missing values, date scope and decimal precision. Custom Python, Polars and DuckDB remain available under existing grants.
