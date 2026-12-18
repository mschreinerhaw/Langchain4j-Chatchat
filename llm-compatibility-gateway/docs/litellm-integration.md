# 内置 LiteLLM 转发引擎

只构建、分发和运行 llm-compatibility-gateway 一个镜像。保留现有网关的证书、加密密钥、数据卷和对外端口。Node 在启用内置服务时预热 Python 子进程，所有内置服务共用一个 SDK 进程。内部仅监听回环随机端口，每次启动重新生成认证令牌。进程退出后，后续请求可在两秒冷却期后重新启动进程，不重放失败请求。

## 页面配置

1. 打开「上游模型服务」，新增服务，选择「内置 LiteLLM」。填写供应商的 OpenAI 兼容地址、Bearer 密钥、并发限制和连接超时。如有私有 CA，填写 PEM。保留默认接口路径。
2. 打开「模型映射」，选择该服务和 FRAMEWORK，填写对外别名及供应商实际模型 ID。无需添加 openai/ 前缀。发布后在请求实验室测试普通请求、工具调用和流式响应。
3. Node 对每次对话传入当前配置快照。新请求使用最新版本，旧请求继续使用原快照。模型列表由网关直接查询供应商。配置与审计页可恢复历史版本。无需维护 LiteLLM YAML、独立数据库或管理端口。

旧版 litellm 服务仍按外接代理解释。迁移时新增内置服务，重新录入真实上游密钥，逐个迁移别名并验证后再下线旧代理。切换旧代理与内置引擎时不会继承代理密钥。回退旧镜像前先恢复升级前的配置和数据卷备份，旧镜像无法识别新增的框架枚举。

## 范围与验证

当前内置引擎支持 OpenAI 兼容 Chat Completions，其他供应商的原生接口需另行适配。DIRECT、CUSTOM 继续走原网关。框架模式保留字段白名单和用量来源限制。服务配置发布成功只表示通过本地校验，不代表供应商可用。

在网关目录执行以下命令。构建阶段运行原有测试及真实 SDK 对本地模拟上游的测试。上线前另需验证真实模型、取消、并发、容器重启及离线导入。

```sh
docker build -t llm-compatibility-gateway:embedded-candidate .
```

## 历史外接代理记录

以下为旧架构的历史验证，不能作为内置引擎的验收证据。

## 公网模型边界

目前用已配置的阿里云 MaaS OpenAI Compatible 接口实测 `qwen3.8-27b`。量化方式和账户计价未从端点确认。现有 MaaS 配置中另有 `qwen3.6-35b-a3b` 可供后续测试。Qwen3-32B、Qwen3-VL-8B-Instruct 和 DeepSeek-V4-Flash-0731-INT8 的精确部署版本及能力仍待单独验收。内网 Qwen3-32B 的 HTTP 400 原因待客户端点按同请求取证。

## 2026-11-26 验收记录

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| OpenAI Chat Completions → LiteLLM → Anthropic Messages 模拟厂商 | PROTOCOL_PASS | 模拟厂商实际收到两次 `POST /v1/messages`，验证 system、Schema、工具参数、工具 ID 和下一轮 `tool_result`，Gateway 请求 ID 为 `63fba2fd-3bd0-485f-b8c3-c5993b17e452`、`a5822f80-c178-42e3-9fcc-12abc77747dd` |
| 真实 Cline v4.1.27 + 公网 Qwen3.8-27B，DIRECT | PUBLIC_MODEL_PASS，合成数据分析 | Session `104c141a-3dcd-449d-a1b2-da1fc501fdef`，报告对应的最终 Gateway 请求 ID 为 `a00f44e9-8846-4f97-895b-a5ef14b8b8f4` |
| 真实 Cline v4.1.27 + 相同 Qwen，FRAMEWORK | PUBLIC_MODEL_PASS，合成数据分析 | Session `d7084850-5241-49cc-8f26-f7a7701fbc22`，最终请求 ID 为 `20895c2d-1a3a-4119-a4fa-f00ae8c32a96` |
| FRAMEWORK 用量来源 | PARTIAL_PASS | Gateway 五次流请求均为 UNKNOWN。Cline SDK 在缺少用量事件时仍会发出零值原生用量事件，零值不能作为计费证据。正式启用按量额度前需要供应商原始用量和 Runtime 账本联合验收 |
| 独立推理模型、视觉、Java Runtime OS 实际任务恢复和取消、客户端点 | NOT_TESTED | 本轮证据覆盖 Cline SDK 和 Gateway。现有 Java、Cline 代码继续使用原版本 |

合成 CSV 有四条记录，其中一条金额为空。两条链路都使用 Cline 原生 `read_files → editor → run_commands → read_files` 生成及执行 Python，并回读报告。FRAMEWORK 的一次命令超出测试授权白名单，被拒后通过仅授权的 Python 命令继续完成。报告为 `rows=4`、`East=25`、`West=7`、`total=32`、`missing=1`，独立读取核对后两个文件 SHA-256 均为 `3e0c48c0be4ddc6d3b681b58db06df0d82d3c593cca6db478c0b05943775668ce`。

| 同一输入、模型端点和 SDK | DIRECT | FRAMEWORK |
| --- | --- | --- |
| Gateway 流式成功请求 | 5 | 5 |
| 首输出中位数 | 1024 ms | 456 ms |
| 请求总耗时中位数 | 3806 ms | 2965 ms |
| Gateway 确认总 Token | 19,692 | 未知 |

以上时延来自各一次公网任务，包含上游推理和网络时间。额外 CPU、内存和负载开销需独立压测，LiteLLM 镜像解包大小约 1.36 GB。协议样本见 [模拟厂商服务](../tests/litellm-provider-fixture.mjs) 和 [自动化测试](../tests/compat.test.ts)。Gateway 回归共 28 项通过，HTTP 运行测试另有 1 项通过。

## 2026-11-27 的 18100 验证

模型协议验收允许供应商 Usage 缺失。有可靠回执时使用回执，Cline 自身的估算可作展示和运行参考。企业额度和账本验收仍使用可核对的供应商用量，缺失保持未知。

- 在生产 `18100` 注册了非默认的临时模型，走真实 Runtime OS、Cline、Gateway、LiteLLM 和公网 Qwen3.8-27B。请求 `litellm-live-bizcjvz9` 完成，记录 9 次模型请求。归档 `analysis.json` 经独立检查为 3 行、合计 42，SHA-256 为 `1b36e8f72394bbaec4ade3aca7fdd7e0ffa288e8c833a98bc79517a3a3a790c5b`。验证后移除临时模型，复核默认模型配置。
- 隔离 HTTP 断连测试 `041a5302-b2a6-4e9e-becf-16c5977ccde9` 在约 70 ms 内关闭上游流。合成上游返回 429 后只收到一次请求。
- 从生产 Runtime API 对慢流任务 `litellm-live-h37sdat4` 发起取消，约 2.77 秒确认任务为 `CANCELLED`。模拟上游确认流提前断开，临时模型已移除。
- 在生产 Runtime 和 Cline 联合验收中，对 `litellm-live-4wp8fj8_` 的首次流请求注入 HTTP 503（Gateway 请求 `b853863d-95bd-457d-aa21-f44676251182`）。后续请求成功，任务为 `COMPLETED`，归档结果仍为 3 行、合计 42。临时模型已移除。

生产网关和默认模型继续使用原配置。503 恢复覆盖单次模型请求故障，Worker 重启后的任务恢复和发布镜像签名及系统依赖复核仍待验收。

## 模型错误文件和参考用量

直连、CUSTOM 和 FRAMEWORK 的模型响应错误均写入 Gateway 数据卷的 `model-errors.ndjson`（默认 `/app/data/model-errors.ndjson`）。使用 `gatewayRequestId`、上游请求 ID、模型别名、Runtime 任务标识和 HTTP/SSE 错误码关联排查。日志只取结构化错误码、字段名和脱敏后的首行消息。文件权限为 0600，约 8 MiB 轮转，保留一个旧文件。读不到原始错误体时仍记录响应状态。

FRAMEWORK 返回的 Usage 在 Gateway 指标中标记 `FRAMEWORK_UNVERIFIED`，供排查使用。普通调用可收到该值，Runtime Managed 链路保留现有记账边界，由 Cline 决定是否展示自身估算。缺少 Usage 不影响模型调用。
