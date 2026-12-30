# DeepSeek 混排工具调用续轮验证

基线为 policy6-7972609ee，目标为 continuation-56b3cb05b8fa。面向已授权混排的 field-auto 和 adaptive。未修改模型、提示词、Java 或 OpenCode。未请求真实模型或运行报文工具。

## 取证边界

38 条历史脱敏记录分类保持不变。12 条不完整，3 条需复核 Schema，23 条缺终止。捕获在网关拒绝时也可能中止，不能据此推断模型没有发送 [DONE]。脱敏会替换原词及部分标点，无法唯一还原截图中拒绝的原因。

选取其中原配置为 field-auto、允许混排、已有 stop 的 19 条 JSON 记录。保留真实脱敏工具声明的可用部分，使用网关 proxy 和回环上游。逐条结果见 [对照数据](continuation.json)。两组变体有重叠。

|输入|旧版|修复后|
|---|---|---|
|原分片，未补终止|0 下发|0 下发|
|原分片，仅模拟 [DONE]|19 语义一致|19 语义一致|
|模拟完整流，重分片并回填|19 续轮|19 续轮|
|替换为冒号结束的说明，保留工具块|19 envelope|19 续轮|
|只将前文和参数共享的标签及并列标签替换为含括号、百分号的名称|11 envelope|11 续轮|

旧版把独立工具行前的冒号和部分合法名称当成不安全上下文。新版分别检查前文、工具边界、调用数及原始参数。保留示例和禁用检查、工具声明校验、Ajv、重复调用拒绝与流终止校验。日志在 envelope 后增加解析模式、协议及失败阶段，不含原始参数。没有为真实流补结束符。

## 221 隔离回放

沿用存档 Excel 请求中的工具声明、首轮上下文、各轮调用名和参数、11 条已存回执以及最后一轮报告。将前九轮改写成带正文的 JSON 工具块，按新下发的调用 ID 绑定原回执，并在回环上游核对下一轮收到的消息。两种策略在旧镜像均首轮拒绝，修复后均 10 轮完成，回填 11 条且最终正文与存档一致。这是历史结果驱动的协议验证，不代表客户模型实时运行成功。

221 源码编译并离线组装增量镜像。610 条基础、12,200 项组合、2,099 项截断全部通过。另在本地组装同一补丁，通过 41 项单测、180 项正例、270 项反例、404 项模拟 SSE、4 项非流式、1 项历史标准协议，以及 16、32、80 并发测试。历史不兼容模板独立保留，不计入通过数。

## 复核

在网关源码目录执行。旧版运行 --continue-task 时预期非零退出。Excel 存档只在隔离机使用。

```sh
img=llm-compatibility-gateway:continuation-56b3cb05b8fa
python3 replay/batches.py ../../模型请求日志 "$img" --assess --continue-task
python3 replay/accept-v6.py ../../模型请求日志 "$img"
docker run --rm --pull never --network none -v "$PWD/replay:/app/replay:ro" "$img" node replay/task-continuation.mjs
docker run --rm --pull never --network none --user 0 -v "$PWD/replay:/app/replay:ro" -v /opt/gw-replay-f16/excel-once:/records:ro "$img" node replay/continuation-excel.mjs /records
```
