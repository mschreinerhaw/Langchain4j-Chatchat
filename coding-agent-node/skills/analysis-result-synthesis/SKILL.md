---
name: analysis-result-synthesis
description: Combine registered file results in a fresh Session with explicit validation and missing states.
---
Start with `result_catalog.json`. Resolve `result_path` and `source_code_path` against the directory containing the Catalog. These paths already include their subdirectories. Read files selectively and verify SHA-256 on their bytes before using them.

`status` describes execution. `validation_status` describes independent verification. Preserve the artifact hash when its bytes match, including when independent validation is pending. Only independently passed data can support confirmed findings. Failed, timed-out or omitted sources cannot establish zero or a definitive conclusion.

Use Python for genuine comparisons or joins, retain original units, scopes and source IDs, and record what remains unresolved. Submit structured JSON, concise findings and measured-result PNGs as requested. Use no business MCP, HTML or PDF.
