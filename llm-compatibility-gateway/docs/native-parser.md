# 原生工具协议回放与选型

## 适用范围

以 dev 的 f16c66e1c 为基线。模型映射选择 CUSTOM 和工具解析器，配置保存在现有版本库。可选 qwen（Qwen XML）、deepseek（V3.2 DSML function_calls）和 glm（arg_key / arg_value）。留空继承服务，选 openai 关闭原生恢复，或在「配置与审计」回滚。原有 DIRECT、Legacy、LiteLLM 的分工保留，LiteLLM 不允许叠加自定义协议。无须改模型启动参数、OpenCode、Java 或提示词。

只在上游确实返回指定方言时启用。配置按请求固定，每个 choice 有独立解码器。正文、推理增量输出，原生调用等到显式闭合、正常 finish、名称与选择约束、参数结构和 Ajv 校验全部通过才整体发布。拒绝混合正文与原生指令、重复调用、截断、未声明工具、禁止并行时的多调用。每个 choice 上限 2 MB 文本、64 个调用，每请求最多 16 个 choice。网关只做协议转换。跨请求或跨重试幂等、执行准入仍由原有运行时负责。标准 tool_calls 沿用原链路，已经被服务拆分的字段无法还原原始生成串。该版本不支持从缺失起始标记的推理中猜测指令。

## 可复现实验

在 Linux、Node 24、Rust 1.101 环境进入 llm-compatibility-gateway，安装锁定依赖后运行 `CARGO_NET_OFFLINE=true sh replay/offline.sh`。首次准备使用 `npm ci` 和 `cargo fetch --locked --manifest-path native/Cargo.toml`。本地回归不请求外部模型，不执行样本内指令。

- baseline 走原有默认 ResponseProtocol 和 readEvents，把标签拆成单字符再按 7 字节切分。4 个样本都只返回正文，0 次工具调用。首次验证在修改 dev 源码前完成。
- synthetic.json 为人工构造，包含简单 Qwen、带思考和多行 Python 及嵌套对象的 Qwen 双调用、DeepSeek、GLM。每条使用原文及 100 种固定随机种子分片。按函数顺序、名称、JSON 类型和全部参数深比较。404 是分片组合数，独立报文只有 4 条。
- real-qwen.txt 是唯一一次简单请求及返回的标准 SSE，移除凭据，替换请求及调用 ID，统一换行。HTTP 200，lookup 的 city 为 Shanghai，输入 285、输出 27 Token。请求已设 return_token_ids，但响应没有 token_ids 或原生标签，无法进行 Tokenizer 解码。该样本单独逐帧对照，不计入原生解析正确率。
- compare 仅供研发编译。两个库都使用同一组 tools 和相同切片。选型不把普通内容中的思考标签计作分离成功。计时从新建解析器到收齐调用，含 N-API 与 JSON 开销，不含网络和模型时间。CPU 和峰值 RSS 包含 Node 进程，单机单次运行，仅供方向判断。
- check 覆盖字节拆分、非流式、异常前缀、错误终止、Schema、重复、选择限制和断流。http 在回环地址启动真实网关与假上游，验证并发、动态关闭和回滚，以及每个请求只到上游一次。
- probe 和 lab 是隔离研发入口，不由自动回归调用。真实采集只在受控目录执行一次，保留一次性目录，不将原始报文、认证材料和模型上下文写入 Git。audit 通过 `node replay/audit.mjs excel-once` 读取私有采集目录，校验回放与已发送 SSE、工具回执和最终结果，不触发执行。

## 221 选型结果

| Release，404 次 | 语义匹配 | GLM | 推理分离 | P50 / P95 毫秒 | CPU 用户+系统毫秒 | 峰值 KiB |
|---|---:|---:|---:|---:|---:|---:|
| SMG tool-parser 1.11.0 | 327 | 24/101 | 0/101 | 0.727 / 1.297 | 363.7 | 55564 |
| SMG Symphony 4.0.0 | 404 | 101/101 | 101/101 | 0.447 / 0.976 | 256.5 | 58304 |

选择 Symphony。它在这批 GLM 边界上保持完整、直接给出推理事件，且总 CPU 较低。峰值内存较高。tool-parser 对照只运行自身的 parse_incremental 和尾部恢复接口，未附加独立推理解析器。生产构建关闭 compare 特性，仅导出 Decoder。

## 部署与回滚

标准 Dockerfile 通过 Rust 阶段构建 N-API，Node 阶段执行回归，最终镜像保留嵌入式 LiteLLM。221 指定代理 192.168.195.225:18118 超时，Docker Hub 基础镜像拉取失败。因此本次在 221 宿主机编译 Rust、TypeScript 和管理页面，使用 replay/Dockerfile.offline 与已有 phase2-abb94 基础镜像构建，构建参数保留指定代理、构建网络关闭。已核对 package.json 与 engine/worker.py 哈希。离线 Dockerfile 要求事先在目标主机编译 dist 及 native/gateway.node，基础镜像须匹配运行依赖。标准多阶段 Dockerfile 本次未在线构建验证。

仅在隔离实例发布配置，未切换客户流量。现网镜像、容器、Java 授权和模型配置保持原样。真实接口不能提供原文时，不能将标准透传成功计为真实原生解析成功。
