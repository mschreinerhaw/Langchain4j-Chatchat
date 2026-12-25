# 查询结果预览与复用

`analysis_query` 的 `maxRows` 限制计算结果行数。预览条数取决于 UTF-8 编码后的字节数。SDK 先注册结果、记录证据，再从 7200 字节的预算中分配预览空间，给外层传输留出余量。单行放不下时可以没有预览，不能据此判断结果为空。

- `rows` 表示本次 SQL 的结果行数，含 SQL 自身筛选、LIMIT 和 OFFSET 的影响。
- `previewComplete` 仅表示预览是否覆盖本次结果。分析前仍需核对快照范围和抽样声明。
- 使用 `resultTable` 派生计算或绑定报告。读取明细可用 `runtime_python_files`，无需重新执行 SQL。

```js
const page = await tools.runtime_python_files({
  operation: "content",
  name: receipt.resultRef.path,
  startRow: 20,
  rowCount: 10
});
```

行号从零起算，按已保存 JSON 数组顺序取值。返回的 `text` 是完整的 JSON 数组文本，`returnedRows` 为当前段行数，`total` 为该结果文件的总行数。每段最多 6144 字节，有后续行时返回 `nextStartRow`。单行过大时可以使用原有字节分页。两套偏移量不可混用。文件仍需通过任务范围、输入版本、文件路径与 SHA-256 校验。

对 SQL 末尾的数字 LIMIT、OFFSET 组合，程序按去掉分页后的语句、绑定和参数查找近期相关结果。已知完整表时给出引用。该提示不证明不同分页已覆盖全部数据，也不替换模型的查询。对于只返回 JSON.stringify(out.preview) 的直接工具调用，插件依据会话绑定、预览摘要和可提取的 SQL 进行匹配。无法唯一核实时保留查询状态入口。

监控页从已脱敏的 SQL 推断操作类别。复杂子查询请展开核对原文。历史记录可能只有预览行数。确认 Worker 停止后，Java 按原游标补读模型回执并复用既有计量去重机制。历史服务不可用时保留停止结果并记录警告。
