# OpenCode 工具调用诊断与导出

在任务监控打开本人有权查看的 OpenCode 任务，进入「结果诊断 → 证据回执」。等待任务事件加载完整后，可导出全部调用或仅异常调用。展开单条回执，可查看和复制输入、输出、错误及关联信息，也可以单独下载。正在运行的任务只反映本次读取时的状态，结束后请重新导出。

## 现场排查

1. 在导出的 JSON 中使用 taskId、runId、sessionId、toolCallId 定位调用。开始与结束的事件序号可对照「错误与修复」。
2. 查看 state。FAILED 表示工具执行失败，RESULT_ERROR 表示返回内容中识别到业务异常，RETURNED 表示工具已返回，NO_RESULT 表示缺少结束事件。仅异常导出包含前两种。排查卡住或超时请导出全部。
3. 对照 input.input 和 output.output 检查脱敏参数及返回结构。output.diagnostics 中的 code 来自工具，fallbackCode 由平台补充。stackFrames 只含可解析的异常位置。verifiedRetrySequence 表示已有证据确认的重试，laterCheckSequence 只表示后续相关检查。
4. delivery.confirmed 表示已通过实际模型请求核对回执。它与调用成败分别统计。

## 数据边界

- tool-audit.v1 复用任务事件与 LOG 资产。按任务、用户、租户校验，每次最多读取 16 个事件。仅在用户操作时请求审计详情。导出文件由浏览器生成，建议按客户日志管理要求保管和清理。
- archive 值为 AVAILABLE 时已读取归档。EVENT_MISSING 表示缺少对应事件，NOT_ARCHIVED 表示无归档引用，UNAVAILABLE 表示无法读取，IDENTITY_MISMATCH 表示事件标识不一致，SIZE_LIMIT 表示单事件超过 256 KiB。missingArchivesOrEvents 按整个核对范围统计，包括仅异常导出时被筛掉的调用。
- 诊断按字段展示。未知值、原始脚本、业务行、自由文本输出及凭据等会被隐藏。SQL 和错误信息可能包含业务标识，外发前须按现场要求复核。previewTruncated 表示展示预算用尽，sourceTruncated 表示来源已标记截断。以 PossiblyTruncated 结尾的字段表示归档长度触及适配器上限，无法证明原始内容完整。
- 范围限于当前任务中具有调用 ID 的原生工具事件。未被 OpenCode 记录的下游请求及原始网络报文无法从回执还原。
