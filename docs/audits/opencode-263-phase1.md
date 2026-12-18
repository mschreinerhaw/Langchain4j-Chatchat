# OpenCode v2.6.3 原生能力审计

2026-12-18 · 基线 `51744c269` · 第一阶段

## 结论

先打通授权后的模型目录和技能目录。两条链路都在任务代理处受限，单独更换 Provider 或提高子 Agent 嵌套深度无法解决。保留模型绑定、任务权限、预算和故障收尾。当前没有证据支持删除压缩插件或绕开 OCI 执行器。

以下路径在未标模块时相对 `cline-agent-server/src/`。表中验收条件供后续开发使用。本次范围为源码审计和本地契约测试，未调整线上配置。

| 能力 | 现有实现和缺口 | 下一步及验收条件 |
|---|---|---|
| LiteLLM | `opencode-worker.mjs` 的 openCodeWorker 将单个模型、窗口和输出上限写入 OpenAI 兼容 Provider，指向任务本地代理 | 保持网关托管上游凭据。对照现有路由与 LiteLLM 的工具调用、计量和错误语义，验证同一请求只记账一次 |
| 动态发现 | `task-contract.mjs` 的 permitsNativeBrokerRequest 只放行 POST。隔离进程和治理服务都检查该函数，生成路由在 `governance-server.mjs`，没有模型目录路由 | 先在网关按身份过滤目录，再评估任务代理只读适配。验证两租户目录隔离、撤权、网关故障和进行中任务模型不漂移 |
| MCP Skills | `opencode-worker.mjs` 使用 skills 权限控制原生 skill。远程 MCP 经 `governance-server.mjs` 限定可用方法 | 抓取隔离 MCP 的实际能力协商，按服务命名空间过滤。验证重名技能、撤权、提示注入和无权调用工具 |
| 工具说明长度 | `server.mjs` 的 2048 上限用于失败诊断，`opencode-worker.mjs` 的 360 用于业务 Agent 描述。两者都不能证明 MCP 工具说明被截断 | 在服务端 tools/list、代理响应和模型请求中比较长说明的尾部标识与长度，分别覆盖普通工具和 Code Mode |
| MCP 重连 | Worker 远程服务显式配置 legacy 和 pool=false。该配置无法证明重连及重试行为 | 在读取和有副作用调用期间分别断开连接，核对调用 ID 和回执。结果未知时先对账，禁止重复写入 |
| 两级子 Agent | openCodeWorkerPermissions 显式授予主 Agent 委派权，三个子配置类别均默认拒绝且无继续委派授权 | 按任务开放限定子配置，验证孙级权限交集、共享总预算、深度限制和父任务取消 |
| Session 通信 | `opencode-events.mjs` 的 openCodeSessionScope 收集根及后代，fork 独立。事件归属不能授权会话通信 | 同任务通信前校验双方归属，验证跨任务和 fork 拒绝、恢复后去重及父任务结束后拒收 |
| 压缩 | `opencode-compaction/index.mjs` 只在原生压缩请求写入用途头，`opencode-worker.mjs` 处理摘要失败 | 保留用途标记，使用相同模型、窗口和输入对照原生策略，按真实 Token、交付率和空摘要次数评估 |
| Shell 后台 | `oci-shell-client.mjs` 通过任务套接字传输命令并处理断连，Shell 受任务授权限制 | 验证超过前台等待上限后的输出续读、取消、超时、重启和进程清理，确认无孤儿进程或重复执行 |
| Code Mode | 仅分析任务启用问题交互且存在授权资源时开启。资源服务与日历、Python 的配置不同 | 并发调用中注入单个失败，验证其余结果独立、错误归属正确和每项单独计量 |
| vLLM 流式推理 | `model-receipt.mjs` 识别推理增量。`opencode-events.mjs` 转发完成的思考片段，正文支持增量预览 | 用真实 vLLM 测试拆包、取消与重连。计量、展示和最终答案分别核对，保持预览授权 |
| files 与 skills | runOpenCodeTurn 已为支持图像的模型传入 files，明确拒绝图片时降级。`coding-agent-node/src/opencode-session-api.js` 使用原生 HTTP，未见 prompt 显式传 skills | 保留受控工作区和文件完整性校验，先验证目标 HTTP 接口的技能参数，再决定是否替换现有注入 |

## 可复查的回归基线

在仓库根目录执行下列命令，Node 25 本地运行 42 项通过。新增用例覆盖模型目录隔离、子配置权限、Code Mode 条件和压缩请求标记。未来有意开放能力时，应同时更新允许与拒绝用例。

```sh
node --test cline-agent-server/test/opencode-native-boundaries.test.mjs cline-agent-server/test/opencode-business.test.mjs cline-agent-server/test/opencode-events.test.mjs cline-agent-server/test/opencode-transcript.test.mjs cline-agent-server/test/opencode-tool-failure.test.mjs cline-agent-server/test/opencode-checkpoint.test.mjs cline-agent-server/test/opencode-questions.test.mjs cline-agent-server/test/opencode-local-auth.test.mjs
```

上游对照见 [v2.6.0 发布说明](https://github.com/anomalyco/opencode/releases/tag/v2.6.0)、[v2.6.3 发布说明](https://github.com/anomalyco/opencode/releases/tag/v2.6.3) 和 [Provider 文档](https://opencode.ai/docs/providers/)。
