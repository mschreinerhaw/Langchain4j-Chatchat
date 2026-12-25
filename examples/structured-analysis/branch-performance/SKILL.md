---
name: branch-performance
description: 用于工作簿的营业部经营对比。检查输入和统计粒度，使用已授权的计算定义生成报告。
metadata:
  version: "1.0.0"
---

# 营业部经营对比

核实当前工作簿表名、列名、表头行和金额单位与[计算定义](references/analysis.json)相符。
通过 runtime_python_analysis_catalog 查看对应 guide 和依赖。
口径匹配时优先使用 runtime_python_analysis_run_guide，旧环境可用 runtime_python_analysis_query 的 guide 计算，检查缺项和核对差异。
可增加查询或用 SDK 清洗数据。口径有变化时说明原因和影响范围。
用 runtime_python_frontend_generate_report 绑定 guide 和有依据的摘要。
检查桌面渲染。缺少证据时保留限制，避免从单日记录推断持续行为。
