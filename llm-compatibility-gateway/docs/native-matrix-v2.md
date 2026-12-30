# 221 原生协议兼容矩阵与验收记录

2026-12-28，基线 feat/native-protocol-replay，463398d52。仅使用 Symphony 4.0.0。**本轮模型请求为 0。** 在 221 编译 Rust、TypeScript、管理页并部署隔离镜像，未切换生产流量，未改变 Java 授权、OpenCode 工具或模型服务。新增的 6 种方言与现有 Qwen XML、V3.2、GLM 共用同一个解码器和 ResponseProtocol。

## 版本结论

上游已输出标准 tool_calls 时保留原有 OpenAI 配置。原生文本需在模型映射中选择 CUSTOM 并指定下表 tools 值。下表的支持指固定仓库版本的协议样本通过，无法推断其他模板、量化服务或客户私有改版也通过。

| 版本及模板 | tools | 结果与限制 |
|---|---|---|
| Qwen2.5-7B-Instruct | qwen25 | XML 包裹 JSON，模板 4/4 |
| Qwen3-8B | qwen-json | XML 包裹 JSON，模板 4/4，可拆分显式 think |
| Qwen3-Coder-30B-A3B-Instruct、3.5-27B、3.6-35B-A3B、3.8-27B | qwen | Function XML，各模板 4/4 |
| Qwen4-35B-A3B | qwen | 独立核对 tokenizer-compat 模板，4/4，裸 function 不启用 |
| DeepSeek-V3 原始版 | deepseek-v3 | **受限**。固定版本的单调用历史模板只关闭内层，0/4，不能与截断区分。明确输出完整外层的实现才适用 |
| DeepSeek-V3-0324 | deepseek-v3 | 特殊标记与 JSON 代码块，4/4 |
| DeepSeek-R1、R1-0528 | deepseek-v3 | 历史调用模板各 4/4。需部署确实启用工具。预填思考起始标记时另设 reasoning 为 prefilled-think |
| DeepSeek-V3.1 | deepseek-v31 | 特殊标记、名称、分隔符、JSON，4/4。正文紧邻标记需开启混排 |
| DeepSeek-V3.2 | deepseek | DSML function_calls，官方样本 26 × 20 全通过 |
| DeepSeek-V4 Flash、Pro | deepseek-v4 | DSML tool_calls，官方样本 2 × 20 全通过，两版固定文件哈希一致，共计一次 |
| DeepSeek-V4.1 Flash | deepseek-v41 | DSML 的 calls、invoke、parameter 前均有空格，官方样本 2 × 20 全通过。其他 V4.1 变体未核验 |

配置示例为 `{"tools":"qwen","allowToolText":true}`。默认拒绝正文与指令混排。仅对确认遵循模板的服务启用混排，正文与调用块需换行分隔，V3/V3.1 支持紧邻前文。引号、Markdown、引用等存在歧义时保守拒绝。预填模式仅用于服务确实已经写入开头 think 的情况，未收到关闭标签就不会放出调用。不自动猜测方言，不向上游追加提示词。用版本回滚或将解析器切回 openai 可撤回适配。

## 验收口径与证据

- [数据集及许可证](../replay/corpus/README.md) 和 [逐版本机器结果](native-evidence/matrix-v2.json)。610 个独立基础报文含 576 条人工业务输入、30 条官方编码输出、4 条开源用例。每条 1 次非流式和 19 种 SSE 切分。**12,200/12,200** 按名称、参数类型、完整字符串、调用顺序、推理内容比较通过。正文比较忽略首尾空白。分片覆盖单字符、定宽、拆标记、逐字节 UTF-8 和确定性随机切分。
- 模板渲染另算，12 个版本各 4 次，**44/48**。原始 V3 的 4 次失败保留在 modelMatrix，未放入异常集合。兼容矩阵的回归门禁断言这个已知限制仍安全拒绝。不能宣称全版本 100%。
- 2,099 条截断前缀、16 条半完成多调用、128 条安全限制、16 条结构损坏、8 条标准与原生冲突均未放出错误原生指令。没有把拒绝执行算作解析成功。样本涵盖 read、edit、分段写入、多行 Python、SQL、HTML、SDK 嵌套参数、MCP 中文字段、前导零和金额字符串。大参数 4/16/64/256 KiB 各协议流式和非流式共 64 项，另测 2,000,000 字节上限及上下各 1 字节。
- 3 组 OpenCode 公开标准增量、1 组历史标准 SSE、原有 41 个单测及 Runtime HTTP 用例通过。历史 Excel 10 轮、1,400 个 SSE JSON 帧、11 个回执重新离线核对，真实参数派生的 99 次 XML 回放通过。所有这些均不计入 610。
- HTTP 屏障等待 16、32、80 个请求全到达假上游才统一返回，耗时分别约 261、305、617 毫秒。再跑 16 并发 128 次。显式取消、调用方超时均观察到上游连接关闭。工具结果关联、多轮新 ID、关闭与回滚均通过。共 262 次本地 HTTP 请求。容器内矩阵进程约 39.2 秒，峰值 RSS 393,768 KiB，包含测试器与字节分片构造，不能当作生产网关容量估算。
- 两次脚本化假上游分别发送 Qwen XML 和 DeepSeek V4.1 DSML。原生 OpenCode 2.6.3 在断网工作容器中依次 write、shell、read，工具结果按 ID 回传，执行 openpyxl 分析 60 单和 20 笔退款。两次报告相同，总净额 19,100，零重试。此项验证协议到真实执行器的链路，不验证模型自主规划或 Java 平台链路。

## 公开异常与修复

| 来源 | 回归判据与处理 |
|---|---|
| [vLLM 57541](https://github.com/vllm-project/vllm/issues/57541) | Markdown 围栏、缩进和引用不转为工具。实测 V3 逐字符输出一度丢两个反引号，已按已发长度补回。24 条围栏正文、24 条防误调用通过 |
| [vLLM 59218](https://github.com/vllm-project/vllm/issues/59218) | 原有正文一律拒绝。增加显式混排配置，保留调用前、中、后的正文。32 条前后混排、24 条调用间正文通过。修复了 V3.1 特殊标记紧接前文被拒的问题 |
| [vLLM 48702](https://github.com/vllm-project/vllm/issues/48702) | 数字、布尔、反斜杠和尾字段完整核对，带引号数字只能无损转换或明确拒绝，3+3 项通过 |
| [SGLang 38924](https://github.com/sgl-project/sglang/issues/38924) | 不自行增加或拆除 arguments/input 包装，未声明层级由 Schema 拒绝，6 项通过 |
| [SGLang 35563](https://github.com/sgl-project/sglang/issues/35563) | 三种 DSML 在所有双片切点回放，743/743 保持空参调用与第三个有参调用 |
| [OpenCode 24566](https://github.com/anomalyco/opencode/issues/24566) | 区分 DSML 三种外层和全角分隔符，损坏外层、非法数组及半角替换均无调用。3 组各 3 种损坏输入 |

此外，测试发现 JSON 字符串内合法的工具标签会被识别为终止符。新增仅在 JSON 字符串内部将小于号无损转义的分片处理。复用不可变 Symphony 格式表，结束后释放每个 choice 的引擎。保留独立请求状态、完整闭合检查、重复键检查和 Ajv。未自动修复缺失参数。Function XML 中未转义的协议保留标记仍可能无法与分隔符区分，须由上游编码或走标准工具输出。未验证任意自由文本都不会触发工具，执行权限及跨请求幂等仍依赖原有治理。

## 部署及复跑

221 目录 `/opt/gw-replay-f16`。使用目标主机现有锁定依赖与 Rust 1.101.0、Node 24.24.0 编译源码。基于已有运行镜像 phase2-abb94，用 replay/Dockerfile.offline 构建单镜像，HTTP_PROXY 和 HTTPS_PROXY 均为指定的 225:18118，构建关闭外网，未拉取新基础镜像。镜像 `gw-replay:matrix-v2`，ID `sha256:b1c6d5666d7186d3709946d1c4f0bfd7d96705b37c5d1aca4dbfe145ac007470`。隔离容器未发布主机端口，验收后移除，镜像及证据保留。旧网关继续运行。

已准备 npm ci 和 Cargo 锁定缓存的 Linux 主机在网关目录执行 `sh replay/offline.sh`。默认只构建 Symphony，不跑选型，不启动采集。有受控 excel-once 时附加历史审计。221 也可直接使用下方命令复跑核心矩阵，无需安装编译器。

```sh
cd /opt/gw-replay-f16
docker run --rm --network none --cpus 2 --memory 1200m --read-only --tmpfs /tmp \
  -v "$PWD/replay:/app/replay:ro" --entrypoint sh gw-replay:matrix-v2 \
  -c 'node replay/check.mjs && node replay/http.mjs && node --max-old-space-size=320 replay/matrix.mjs'
```
