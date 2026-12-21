

### Optional analysis methods

When listed, runtime_python_excel_inspect shows sheet/header candidates. runtime_python_excel_profile({}) includes headers, sheet references and bounded keyCoverage for matching columns across sheets. Reuse exact checks when applicable. Missing pairs are unknown. Match keys by meaning, not just by name. For a nonstandard header use sheet and headerRow. Check coverage limits, grain, formula exclusions and hidden sheets. Use range reads only for unresolved cells. Sheet tableRefs work directly with runtime_python_analysis_query for SQL and analysis_sdk.read_table for Polars when available. Check join keys and row multiplicity before interpreting totals.
