# 自动体检中的推理结束与工具回传

截图中的 HTTP 200 说明收到了成功 HTTP 响应。它不能证明有完整的工具参数、JSON 或正常的推理终止。多工具调用使用并行声明，单工具检查强制选择 gateway_echo，两者的上游生成路径可能不同。回传依赖非流式单工具检查，缺少可用 ID 只能标为未验证。

## 证据边界

以下是隔离模拟，未读到截图对应的上游原始响应。使用真实体检函数和代理，回环上游、预填推理、adaptive、无外部模型、无工具执行。没有用现场截图反推具体分片或声称真实任务已成功。

|模拟输入|原镜像 continuation-56b3cb05b8fa|修复后|
|---|---|---|
|无正文，标准单工具对象及分片|两项 FAIL|两项 PASS|
|完整工具结果 ID 回传|UNVERIFIED，回传 0 次|PASS，回传 1 次|
|已分离 reasoning_content，独立合法 JSON 对象或 Schema 响应|两项 FAIL|两项 PASS|
|刻意限制 32、32、1 个 Token，推理未闭合且 finish_reason 为 length|三项 FAIL|三项 WARNING，仍不放行被截断的输出|

新增反例覆盖提前终止、未闭合推理混入标准调用、Schema 错误、重复调用、空 ID、重复 JSON 键、参数不完整、SSE 缺少终止、结构化输出不完整。接口错误仍然返回 upstream_protocol_error。上游仅返回 stop 且推理标签未闭合时不会因为 HTTP 200 判为通过。

## 配置

预填模式仅用于省略起始标签且后续输出 </think> 的模板。默认自动模式会识别完整的 <think>...</think>。若上游直接输出独立 reasoning_content，核对服务和模型两层配置，避免强制预填。不要只凭模型名更改配置。保留工具解析器与授权机制。真实体检会调用上游，无需反复点击。

本次新增标准工具兼容范围为预填推理与原生工具解析同时启用、工具响应没有正文的请求。先合并分片，在 tool_calls 结束时校验请求声明、参数、选择、并行和重复性，保留上游 ID。流式下发需等结束标记。结构化输出仅允许非流式、无工具、明确请求 JSON 格式、独立推理字段非空且正文为完整对象、正常 stop 的情况。无推理分离证据时继续拒绝。

## 验证记录

221 由源码编译，分别以 continuation-56b3cb05b8fa 和 policy6-7972609ee 组装增量镜像 reasoning-41e46f4c5dd9 和 reasoning-b7a6f0062d39。两个镜像均通过上述模拟、17 项异常拒绝和两种解析策略的存档 Excel 回放。Excel 的 10 轮请求与 11 条历史工具结果配合重建的工具正文，回放最终正文匹配历史报告。没有执行 Excel 代码。

两份镜像均验证 610 条样本、12,200 项组合、2,099 项截断。continuation 路径另通过 41 项单测、180 项正例、270 项反例、16/32/80 并发和历史 19 条 JSON 的续轮变体。38 条历史数据仍有 12 条不完整、3 条需核对 Schema、23 条缺终止，未计为现场通过。

## 隔离复核

现场如需离线自检，将 gateway-reasoning-check.mjs 放在 /opt，使用新镜像启动一次性容器。此操作不连接当前容器，不挂载数据目录，不访问模型。

```sh
img=$(docker inspect -f '{{.Image}}' llm-gateway-llm-gateway-1)
docker run --rm --pull never --network none --no-healthcheck \
  -v /opt/gateway-reasoning-check.mjs:/app/replay/check.mjs:ro "$img" node replay/check.mjs
```

预期 receipts 为 1、blocked 为 17，退出码 0。三项 WARNING 属于故意模拟的短输出限制。

在源码目录执行以下命令。旧版仅用 --baseline 输出对照。第二条使用全量脱敏数据集，需具备对应目录。

```sh
img=llm-compatibility-gateway:reasoning-41e46f4c5dd9
docker run --rm --pull never --network none -v "$PWD/replay:/app/replay:ro" "$img" node replay/reasoning-check.mjs
python3 replay/accept-v6.py ../../模型请求日志 "$img"
```
