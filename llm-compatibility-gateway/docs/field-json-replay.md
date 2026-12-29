# DeepSeek V4 现场截图回放

## V2 新增 Function XML 混排样本

后续截图显示 DeepSeek-V4-Flash-0731，正文说明包含英文缩写，随后出现两个 function=read 工具块。尚未确认与前一次 deepseek-v4-flash 使用相同映射。离线按图重建两次 read(path) 和开头说明。旧版 qwen-json 解码失败，qwen 默认拒绝正文混排，即使开启混排也会将英文撇号视为引号。V1 双协议选项不覆盖这个场景。

V2 提供单独的 field-auto，依据每个 choice 首个原生工具标记及其内部语法选择 qwen、qwen-json 或 deepseek-v4。仅在显式允许 allowToolText 时接受先有说明、后有独立工具块的形态。保留说明原文，不按自然语言推断推理边界。脱敏 ZIP 的旧版掩码可能改变英文缩写，diagnose.mjs 单列假设性对照，不能用于真实调用授权。

新增测试覆盖 13 种分片、三种格式、截断、重复、引用、示例和跨格式混用。HTTP 测试覆盖三种格式的流式和非流式。均为模拟数据，不访问真实模型。

## V1 初始样本

证据仅为三张截图。业务页上有三个 read 调用，另一张截图的普通体检请求没有 tools。无法确认两者共用请求、模型映射或模板，也无法确定业务端使用流式还是非流式。测试使用截图重建文本，自行构造允许 read(path) 的工具声明，并假设结束原因为 stop。没有访问客户服务器或读取截图中的文件。

[DeepSeek V4 Flash 官方编码说明](https://huggingface.co/deepseek-ai/DeepSeek-V4-Flash/blob/main/encoding/README.md)描述的是 DSML。截图中的 tool_call 包裹 name 和 arguments，与 [Qwen3 官方模板](https://huggingface.co/Qwen/Qwen3-32B/blob/main/tokenizer_config.json)的 JSON 形态相符。模型名无法决定服务实际使用的模板。工具参数以每次请求的 Schema 为准。

在 f4ce58b81 镜像中，openai 原样返回正文，deepseek-v4 拒绝不匹配的协议，qwen-json 恢复三个调用。补丁保留这些模式，新增 CUSTOM 下的 deepseek-v4-json。每个 choice 独立等待开头标志，识别 JSON 后固定使用 qwen-json，其他情况交给 deepseek-v4，禁止解析失败后二次尝试另一种语法。标准工具调用保留。仅验证完整响应后输出原生工具，保留工具声明、并行限制、去重和 Schema 校验。不会把 path 改成 filePath，也不会自动改写已有映射。普通对话体检会提示未验证工具协议。

在网关根目录构建好 dist 和 native/gateway.node 后离线执行以下命令。HTTP 测试只启动本地回环上游，不执行工具。
```sh
node replay/field-json.mjs
node replay/http.mjs
node replay/matrix.mjs
```

本地回放覆盖非流式及六种分片、推理标签、并列 choice、缺失结束帧、重复、格式混用、工具未声明、错误参数和截断。HTTP 回放覆盖两种语法各自的 JSON 与 SSE。组合回放 610 个样本共 12,200 次一致，另有 2,099 个截断检查通过。现场应优先在请求日志选中实际失败的工具请求，核对原始 tools、模型别名、上游响应及网关输出，在隔离映射或离线回放中验证。
