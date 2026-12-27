# 221 重复工具调用故障复核

## 定位

截图 18:11:23 对应 [Dcore](../analysis-review-221/Dcore.json)。监控的 54 次请求、198 秒是主回合，全流程含准备节点 69 次、292 秒。两个 HTTP 400 出现在不同阶段。

1. 历史任务的授权 tool-feedback 按调用 ID 对账。market_get_history 共 43 条，40 条失败均为 limit=30，成功三条分别为 10、10、15。CodingMarketAccess 在授权检查后校验 1–20，越界会在读取上游前抛出参数异常。参见 Dcore-limits.json。无依据将这些错误解释成空行情或行情供应商故障。
2. runtime-mcp.mjs 在非 2xx 情况下丢弃错误正文。governance-server.mjs 在 awaitingTool 期间将此 HTTP 400 映射为 RUNTIME_TOOL_OUTCOME_UNKNOWN，模型无法从该错误看到参数范围。最终上游模型以 Repetitive tool calls detected 拒绝继续生成。不会重放这一请求，也不改写已失败的历史状态。

## Worker 修复 ea8a6d688

- opencode-analysis/resource-receipts.mjs 和 isolated-worker.mjs 仅对任务私有通道内已授权目录、HTTP 400 且可确定违反声明的字段返回 JSON-RPC 工具错误（isError=true、INVALID_REQUEST、httpStatus=400）。限于必填和顶层数值类型及范围。保留调用 ID，不反射任意入参和错误正文。HTTP 200 仅承载有效 MCP 错误信封。校验不改参数，不自动重放，不覆盖 401/403 等授权错误。未取得声明或证据不足时保留原失败。Broker 原始审计仍可见未知结果，Worker 单独记录原始和投影摘要。
- opencode-python.mjs 与 analysis-progress.mjs 对同一失败绑定的跳过返回错误标记、executed=false 和原错误摘要。已核验的成功复用单独处理。仅在结果表和内容摘要一致、无投影冲突时，按输入、表、摘要、字段及行数比较重复序列。超过草稿容量仍可返回已验证的结果引用，未改变草稿大小。
- 无业务字段替换、无强制工具选择、无新增调用上限。Java、原生 OpenCode、执行预算和压缩设置未修改。

## 证据与实验

Qwen3.8-27B，原题、相同授权入口与三个快照、3600 秒预算。Token 指可获取用量的全部模型请求，含缓存输入。直接工具重复按参数摘要计，未必实际触达行情源或重新计算。网络时点与模型采样并不固定。

|批次|终态|请求|总 Token|秒|SQL 调用/重复|行情历史调用/失败|原生 Todo 更新|
|---|---|---:|---:|---:|---:|---:|---:|
|Dcore|FAILED|69|2715272|292|0/0|43/40|1|
|Drepair|CANCELLED|94|11515465|675|53/32|2/0|1|
|Dcycle|CANCELLED|89|12396743|607|0/0|69/0|1|

Drepair 只含第一步错误反馈修改。行情两次使用 20，未触发原越界。后续一组 11 条 SQL 反复复用，连续未产生新证据，本轮由 Codex 在 675 秒手动止损，计未完成。原始模型消耗不得排除。实际原因是成功与跳过使用不同的签名计算方式，首次跳过后计数可以保持为 3。

sequence.json 为 Drepair 运行中采样的脱敏序列，保留顺序、输入及结果摘要、字段摘要、行数与状态，非 SQL 原文。运行 node docs/audits/repetition-221/replay.mjs 复核。旧版未识别，修复版在索引 71 识别周期 11，返回 11 个结果引用。此为签名回放，不计入真实模型完成率。-live.json 是退出前采样，可能含未完成的流式调用。主 JSON 为终态账本。

Dcycle 镜像 564cc7d9cb32 包含循环修复。最终打包镜像 a8b233076664 另补充原始与投影回执摘要区分，221 容器内 36 项测试通过，Windows 133 项通过、7 项跳过。真实运行未强制模型提交错误参数，不能把正常分页视为越界后自主修复的证据。

Dcycle 在第 607 秒由任务所有者取消（事件 512），89 次请求，12,396,743 Token。69 次行情调用有 20 次 limit=5，49 次 limit=20。重复参数 7 次，实际复用 4 次。该轮未完成交付。
