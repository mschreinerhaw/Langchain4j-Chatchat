# LLM Compatibility Gateway — 私有化大模型标准接入网关

独立的 Node.js 24 / TypeScript 网关。一个镜像提供原生 TLS 1.2/1.3、OpenAI Compatible 推理、模型别名、JSON/SSE/Tool Calling 适配和本地 React 管理台。Cline、LangChain4j 和其他 OpenAI 兼容客户端可使用同一个标准 HTTPS 入口。上游可独立使用 HTTP 或 HTTPS。

## 本地 Docker 开发

在本目录复制 `.env.example` 为 `.env`，填写独立的管理员密码、网关 Key、32 字节十六进制配置加密密钥和允许的上游 Origin。可用 `node -p "require('node:crypto').randomBytes(32).toString('hex')"` 生成各个值。填写客户端实际访问的 `TLS_SERVER_NAMES`。没有 CA 的现场启用 `TLS_SELF_SIGNED=true`，网关可在首次启动时离线生成自签服务器证书。

```sh
docker compose up --build -d --wait
docker compose ps
```

推理 API 默认为 `https://<证书域名>:8443/v1`，管理台为 `https://<证书域名>:18081`。登录后新增上游服务。创建模型映射时先填写「上游模型 ID」，再从目录中选择「支持模型」。应用调用时使用选中的模型 ID。配置发布立即生效。

## 首个客户案例

| 配置 | 值 |
| --- | --- |
| Origin | `http://10.2.25.111:32004` |
| 对话路径 | `/v1/chat/completions` |
| 真实模型 ID | `/models/Qwen3.6-35B-A3B` |
| 对外模型 ID | `qwen3.6-35b-a3b` |
| Cline Provider | OpenAI Compatible |
| Cline Base URL | `https://<证书域名>:8443/v1` |

上游凭据在管理页面录入。客户端填写独立网关 Key。通过管理页的「接入配置」生成 SDK 示例。在另一个容器中使用 Cline 时，连接可达的网关主机或同一 Docker 网络中的网关服务名。

## 工程文档

- [架构、后台操作与规则配置](docs/operations.md)
- [HTTPS 证书、Profile 与 SDK 接入](docs/https.md)
- [OpenAPI 3.1](docs/openapi.yaml)
- [Runtime OS 集成、验收与离线部署](docs/runtime-os-integration.md)
- [HTTPS 与实际 SDK 验收](docs/https-verification.md)
- [1.0 版协议与性能基线](docs/verification.md)

运行中的静态资源包含在镜像内。多协议接口返回 501。各框架接入使用该框架的 OpenAI-compatible 端点。

## 模型请求高级参数

在「模型映射」中新增或编辑映射，点击「添加请求参数」，选择参数、应用方式并填写值。验证并发布后，可在兼容规则的请求预览中检查效果。删除参数后重新发布即可恢复。未配置的映射保持原行为。

参数在兼容规则和协议转换后应用，包括选择 DIRECT 的模型映射。直接连接上游的诊断测试跳过映射。每个映射独立配置，故障切换时采用目标映射的参数。

- 缺失时补充保留调用方提交的 0 和 false。覆盖请求会替换已有值，请先确认上游支持。
- 输出字段 max_tokens 和 max_completion_tokens 只能选择一个。限制上限保留请求已有的字段名，按原始请求、转换后请求、映射最大输出和配置值取最小值。请求未指定时使用所选字段。仅填写映射的最大输出不会主动改写请求。
- 以下为某条模型映射中的示例片段。若请求已有 4096 的输出限制，设置 8192 上限仍保留 4096。请在调用方调整实际需要的额度。

```json
{
  "requestParameters": [
    {"name": "temperature", "mode": "default", "value": 0.3},
    {"name": "max_tokens", "mode": "cap", "value": 8192}
  ]
}
```

### 模型映射参数建议

先选关联服务，再输入上游模型 ID，或点击“读取上游列表”后选择型号。读取只访问模型目录，不执行推理。内置型号忽略大小写，支持目录名和 INT8、AWQ、GPTQ、GGUF 等量化后缀。绝不改写实际发送的 ID。未知后缀不做模糊推断。内置参考型号不代表当前账号有调用权限。

新建时，已匹配的云端型号自动填写上下文、最大输出和缺失时补充的请求预算。私有部署只报告上下文时，仅自动填写上下文。同名公开型号仅供核对，可用“补齐空白项”采纳。编辑已有映射时先预览，保留现有数值和高级参数。更改后需验证并发布。建议值维护在 protocol/model-limits.ts，参考网关 v20 及上游目录，实际限制以部署为准。

### 请求日志中的客户端与导出

“全部客户端”列出所有配置的认证客户端，无需先有请求。筛选按网关认证得到的客户端 ID 的匿名标识执行。未绑定客户端支持单次、连续捕获、查询和逐条导出。若只匹配一条，可直接按条件导出。已绑定客户端可批量导出同一可信身份的报文，单包最多 2000 条，解压内容受 16 MiB 限制。

任务与会话关联要求独立的 runtime_managed 客户端、可信 capturePrincipal（tenant、user）及对应 Runtime 标识。多人共享的密钥不能代替个人绑定。配置后仅新捕获记录获得对应绑定。请求实验室、兼容性检测和模型列表查询不会产生普通聊天历史。监控元数据保留时间可长于报文保留时间，过期正文不能恢复。

### 离线参数库

断网时直接输入上游模型 ID，例如 /models/DeepSeek-V4-Flash-Int8。确认部署容量后，勾选“记住参数”并发布映射。此后该服务下相同 ID 或显式别名可直接使用自定义建议。上游返回的更低限制优先，手填值保留。更换服务地址时请复核该服务的自定义建议。输入的路径仅用于识别型号，不读取本地文件。

模型映射 → 离线参数库 → 选择服务 → 导出已发布参数。导出的 JSON 只包含自定义记录，不含内置库和鉴权字段。可在另一环境选择目标服务，导入文件，核对新增、修改及移除项后确认发布。导入为整库替换，空数组可清空该服务的自定义库。最多 300 条、每条最多 16 个别名，压缩空白后最多 128 KiB。版本冲突须刷新。配置与审计的回滚作用于网关整个配置，单独恢复参数库时应重新导入此前的备份。

示例文件（名称和别名区分大小写）：

    {"version":1,"models":[{"id":"private-chat","aliases":["local-chat"],"contextWindow":32768,"maxOutput":8192,"budget":4096,"name":"max_tokens"}]}

向量服务仅设置 ID、别名和上下文。默认预算不得超过最大输出，最大输出不得超过上下文。额外参考来源包括 [GLM-4.7](https://docs.bigmodel.cn/cn/guide/models/text/glm-4.7)、[GPT-4o](https://developers.openai.com/api/docs/models/gpt-4o)、[GPT-4.1](https://developers.openai.com/api/docs/models/gpt-4.1) 和 [GPT-5](https://developers.openai.com/api/docs/models/gpt-5)。管理页面不会自动访问这些外部地址。

### 兼容性检测与对比

选择已启用的对话模型，可将云端模型作为对照，也可对比两个私有模型。两个模型共用同一份检测项和客户端兼容配置，分别经过各自的网关映射、参数和协议规则。结果反映通过网关接入后的能力。每次运行需要确认，依次发送多次固定测试请求，可能计费。检测不会执行返回的工具。切换模型或导出报告不会请求上游。

页面显示每个模型最近一次保存且匹配当前兼容配置的结果。版本不同、缺项或通信中断时请查看时间与提示。未验证不计为通过。取消不会启动下一组，也不会自动重试。向量模型不参加对话检测。

### HTTP 接入开关

标准 Compose 预留 HTTP 端口，默认绑定 127.0.0.1:18080。需要内网访问时在 .env 指定 HTTP_BIND 为网关内网地址，HTTP_PUBLIC_PORT 为未占用的宿主机端口。首次新增端口映射需重建网关容器。已有安装沿用 ENABLE_HTTP_TEST 作为首次状态。管理员在 HTTPS 管理端「接入配置 → 允许 HTTP 接入」确认切换，状态保存在数据目录 http-access.json，重启后沿用。设置 HTTP_MANAGED=false 可锁定为部署控制。HTTP 明文传输密钥与业务数据，请限制网络访问范围。关闭后停止接收新 HTTP 请求，已开始的请求可完成。HTTPS 管理和 API 保持可用。选择客户端示例协议不更改业务模型地址。
