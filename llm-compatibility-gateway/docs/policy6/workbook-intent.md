# Excel 工具描述出现在最终答案中

样例来自截图的脱敏重建。截图未显示上游 SSE、请求工具声明或历史消息，不能据此确认全部恢复条件。旧版 field-auto 在该重建样例上以 stop 结束，正文包含完整的 background-result，无工具调用。

## 处理范围

OpenCode 会在用户侧发出带属性的后台结果通知，不能从通知中提取命令。仅在受信模型的 field-auto 或 adaptive 开启 allowToolText 后，处理助手正文中独立、无属性、无前后说明的单个 background-result、tool、name、arguments 结构。需要请求中有用户消息、已声明的 runtime_python_excel_inspect、profile、read 或 search 工具之一以及与已给出的 input 下 xlsx 文件引用相符的 name。文件引用只用于核对上下文，挂载与访问权限仍由原 Runtime 校验。

原始参数先经过重复键及完整 JSON 校验，再组装为 Symphony 的 JSON 输入。继续复用工具声明、Ajv、tool_choice、终止原因和流结束校验。包含已有后台通知、示例、执行禁令、重复调用或文件引用不明时拒绝。不会执行 shell、写入或通用 Python 工具。网关只输出标准工具调用，执行与回填由客户端完成。历史不全时不能跨独立请求保证全局去重。

## 离线复核

在网关源码目录执行。调用与回执均为合成数据，无外部请求或真实工具执行。

```sh
docker run --rm --pull never --network none -v "$PWD/replay:/app/replay:ro" llm-compatibility-gateway:field-reasoning-b7a6f0062d39-v6 node replay/background-result.mjs --baseline
docker run --rm --pull never --network none -v "$PWD/replay:/app/replay:ro" llm-compatibility-gateway:workbook-8c070a54dcfb-v6 node replay/background-result.mjs
```

新版本预期 11 组合法样例、371 项拒绝，第二轮收到一次模拟回填。221 上使用编译后的协议模块另跑历史 Excel 任务，10 轮 11 次已有回执，最终报告匹配。610 条基础样本、12,200 项组合、2,099 项截断通过。两组测试分别验证新语法和原链路，无现场真实执行结论。
