# OpenCode v2.6.3 第二阶段接入说明

基于 [第一阶段审计](opencode-263-phase1.md) 和提交 `fc261176a`。本阶段覆盖模型发现、LiteLLM 兼容目录和 MCP Skills。生成请求仍通过任务代理完成授权、预算预留和用量结算。

## 模型发现

1. 网关 `GET /v1/model/info` 与 `GET /v1/models` 使用同一身份和可见范围。每次读取当前已发布版本，仅返回可见别名、上下文与输出上限、已确认的工具、图像和推理能力。响应不缓存，不含上游地址、真实模型名、密钥或路由规则。
2. Java 为任务绑定模型。对于已开启发现且命中托管网关的任务，Broker 在分配时读取一次网关目录，仅保留唯一匹配的聊天模型。网关可补齐缺失的上限。缺少匹配、重复别名、已发布上限超过网关上限或图像能力冲突时，任务分配失败。请求限时 5 秒，响应上限 2 MiB，拒绝跳转。
3. OpenCode 的自定义 Provider 使用 `discovery.format = litellm` 读取本地 `GET /model/v1/model/info`。本地端点只返回该任务的模型。直连模型或未打开远程发现时，目录由任务绑定生成。网关配置变更作用于新任务，活动任务不能换模型。网关对每次生成独立执行授权。
4. 继续使用已有的 OpenAI 兼容生成协议和网关中的 LiteLLM 转发选项。使用 LiteLLM 格式发现模型不要求切换现有推理引擎。此改动不会把其他租户的模型同步到平台模型管理页面。

## MCP Skills

技能来源是 Java 已授权的任务技能包。Broker 在分配时按内容和名称生成摘要，按技能 ID 派生稳定名称，Worker 通过 `runtime_skills` 连接任务专属的只读 MCP 服务。首次请求前等待原生 `/api/skill` 目录就绪，受 Session 初始化时限约束。

| 路径 | 行为 |
| --- | --- |
| `skills/list`、`skills/get` | 返回任务绑定的元数据和资源摘要，缓存范围为 private，TTL 为零 |
| `resources/read` | 仅接受已绑定 URI，重新获取 Java 授权包并校验摘要，记录资源读取。原生激活事件另行记录 |
| `tools/call` | 技能服务禁止执行工具，原有工具授权链路保持独立 |

仅将带校验值、正文不超过 256 KiB、使用 UTF-8 的单文件 SKILL.md 迁移到 MCP。允许纯正文和简单的 name、description 头。手动调用标志、复杂头信息、多文件包及镜像自带技能仍通过工作区提供。租户关闭、无 skills 授权、规划、节点契约和 Studio 场景沿用原流程。出现撤权或内容不匹配时拒绝再次提供正文。已进入历史上下文的信息不会被追溯删除。

## 配置与回退

先更新网关，再同步更新 Broker、Executor、Worker。以下是 Broker 配置中单个 `tenants.<tenantId>` 对象的增量字段，保留原有 URL、身份和工具授权。

```json
{
  "openCodeModelDiscovery": "litellm",
  "mcp": {
    "authMode": "native-runtime",
    "openCodeSkills": true
  }
}
```

模型远程发现还要求 Broker 环境变量 `RUNTIME_MODEL_GATEWAY_ORIGINS` 包含精确网关来源，模型连接地址以 `/v1` 结尾。两个租户选项均默认关闭。切换前排空任务，按原部署方式重启使用该配置的 Broker。移除对应字段恢复任务本地模型目录或工作区技能。保持同一任务的 Worker 与 Broker 版本一致。

## 验证范围

- 网关目录下编译 TypeScript 后运行 `node --test tests/runtime-http.test.mjs`，覆盖无效凭据、不同密钥可见范围、动态发布、回滚及生成请求关联。协议回归使用 `npm test`。
- 仓库根目录运行 `node --test cline-agent-server/test/opencode-discovery.test.mjs cline-agent-server/test/opencode-native-boundaries.test.mjs`，覆盖权限、模型绑定、技能摘要、撤权和启动等待。
- 在隔离 Linux 环境运行 `node cline-agent-server/test/probe-opencode-title.mjs /opt/runtime-os/opencode/opencode --discovery`。探针使用真实 v2.6.3 及模拟模型和授权包，要求首次模型请求出现技能 ID，随后收到真实原生技能工具返回的正文。
- 尚需在业务环境联调 Java 授权、托管网关和实际模型，核对同一请求只计费一次，测试长会话恢复、撤权及多租户并发。当前实现每次读取技能都重新请求 Java 授权包，大型目录的开销需要实测。
