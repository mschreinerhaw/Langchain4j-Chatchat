# Qwen2.5 JSON 现场修复 ec3dee6eb829

现场选择 CUSTOM 和 Qwen2.5 · JSON，仅对可信映射在原有协议配置中合并 `{"tools":"qwen25","allowToolText":true}`，保留其他字段。无需启用预填推理。网关不会自动改写配置或重新运行历史任务。

## 范围

旧 workbook 版在固定 qwen25 时跳过后台包装识别。带前导说明的正文可能被误拒，推理示例和正文调用可能同时参与计数。修复后按 choice 隔离推理，正文批次固定交给 Symphony qwen25，沿用声明、参数、上下文、唯一性和完整结束检查。

仅对独立、结构完整、已声明、历史有对应 input 下 xlsx 文件引用且无重复的受限只读 Excel 请求恢复调用。后台通知和不明确的包装拒绝。仅在推理中出现调用且无有效正文或标准调用时记录 reasoningOnly。不要将思考内容当成指令。若模型提供 path 而声明仅允许 filePath，仍拒绝。思考区显示标记本身不足以判断线上调用是否成功，核查同一会话下游 tool_calls 和下一轮 role=tool 的 ID 是否匹配。

## 离线验证

- 两张截图按结构脱敏重建，并非现场原始响应。四调用组 32 项语义一致，96 项拒绝，模拟回填 4 个 ID 后续轮。Excel 包装 11 项通过，371 项拒绝，模拟回填 1 个 ID 后续轮。
- 221 隔离容器 610 样本、12200/12200 组合和 2099/2099 截断测试通过。历史 Excel 使用存档回执和合成流，10 请求、11 回执、报告匹配。
- V5 和 V6 目标镜像分别回放历史 19 条符合筛选条件的 field-auto JSON 记录，覆盖为 qwen25。原始记录均缺 DONE，零工具下发。仅模拟完成流后，19 条均匹配并通过模拟续轮。无法据此判断真实上游是否缺帧。
- 单元测试 41 项通过。两镜像 HTTP 测试均覆盖 16、32、80 并发。无真实模型请求和客户工具执行。

在网关源码目录使用带匹配原生模块的构建产物和只读脱敏数据执行。Excel 参数指向存档目录。

```sh
node replay/qwen25-field.mjs
node replay/background-result.mjs --qwen25
node replay/continuation-excel.mjs /records --qwen25
python replay/batches.py "$ARCHIVES" "$IMAGE" --assess --continue-task --qwen25
```

## 安装

离线增量包 gateway-qwen25-ec3dee6eb829.zip 支持 field-auto V5/V6、对应 field-reasoning 和 workbook 系列，具体以 check 校验的镜像层为准。请按包内 README 预检和备份，维护窗口内 apply。确认 Upgrade verified 和 healthy。回滚会恢复升级前数据，先单独保留升级后的写入。
