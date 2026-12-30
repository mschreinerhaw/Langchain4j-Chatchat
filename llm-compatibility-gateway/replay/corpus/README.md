# 离线协议样本

[sources.json](sources.json) 记录上游 URL、Commit、许可证及原文件 SHA-256。Issue 使用地址和更新时间定位，复现用例为本项目独立编写。回归不会访问来源地址。

| 文件 | 内容与预期值 |
|---|---|
| base.jsonl.gz | 610 条独立原生样本，每行一条，含 format、raw、expected、tools、config 和 source。解压后的 SHA-256 为 5c6e3e808091fba78c896c9e5a8fef1af04b3edc0c0e91e1b4af72a613dafa41 |
| upstream.json | 30 条官方编码输出及 4 条社区测试。仅抽取回复中的工具块和相应语义，不发送其中的搜索、读取等指令 |
| templates.json | 12 份带版本的模板渲染结果。重复模板不计入 610，原版 V3 未闭合样本原样保留 |
| recordings.json | OpenCode 公开录制的 3 组标准工具增量，去除上下文、响应头、推理、文本，替换调用 ID，保留工具分片顺序。包含两次相同语义，不计入 610 |
| ../real-qwen.txt | 上一阶段脱敏标准 SSE，单列回放 |

## 来源与变更说明

- tpl0–tpl6 为 Qwen2.5、3、3-Coder、3.5、3.6、3.8、4。tpl7–tpl11 为 DeepSeek-V3、V3-0324、R1、R1-0528、V3.1。取 tokenizer_config 的 chat_template 或独立 Jinja，Qwen4 使用 tokenizer-compat。Jinja2 3.1.6 沙箱渲染一轮 read 工具历史，参数为中文路径、offset 和 limit。generation 掩码块用保留空白控制的恒真块渲染，只取调用起止标记间的原文。原版 V3 没有外层结束标记，保留到输出末尾。
- tpl12–tpl15 为 DeepSeek 官方编码器。上游输出取 V3.2 的 test_output 和两份搜索样本，V4、V4.1 的 test_output_1、test_output_3。过滤系统提示里的占位符和非工具文本，按轮次与对应 test_input 的 assistant.tool_calls 配对，以输入声明作独立判据。V4 Pro 和 Flash 的编码器及四组输入输出 SHA-256 分别相同，只使用一份。未将示例中的检索内容当作事实或建议。
- vtest、v3test 对应 vLLM 的 Dallas 天气与 Tokyo 天气样例。stest 根据 SGLang 的 _weather_call 辅助方法构造 SF 调用。smg 取 Symphony deepseek_v3_1.rs 的模板示例，保留紧邻标记的前文。来自 vLLM、SGLang 和 SMG 的内容按 [Apache-2.0](Apache-2.0.txt) 分发，原作者分别为各项目贡献者。其余许可证见 [DeepSeek](DeepSeek-MIT.txt)、[OpenCode](OpenCode-MIT.txt) 和清单。仅使用格式和测试片段，不含模型权重。
- vsrc、v3src、ssrc、stest41、asrc 分别跟踪 vLLM、SGLang、vLLM Ascend 实现。Ascend 的 Qwen4 补丁禁用裸 function 回退，本项目同样要求外层标记。ocsrc2、ocsrc3、osrc 对应 OpenCode 的协议和测试。record0–2 保留原始录制出处。
- synthetic 来自 [business.mjs](../business.mjs)。先生成 8 种业务对象 × 8 个字段 × 9 类操作，再分配协议。每条工具名和完整参数序列唯一，按协议分布每类 72 条。字段组合用于测试参数传输，不验证业务指标合理性。

在网关目录运行 `node replay/export.mjs > base.jsonl` 可重新生成。回归直接读取上游样本与生成器，检查重复原文和重复业务调用序列。不要把此处任何模型输出直接交给执行器。
