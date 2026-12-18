# OpenCode 2.6.3 第五阶段 MCP 集成记录

2026-12-18 在 18100 环境基于上一版运行镜像和本次 Node 源码构建 phase5-dev。构建使用配置的代理参数，网络关闭，无新增下载。Broker、Executor 和 Worker 使用同一镜像。保留切换前配置与镜像。Java 授权、预算、审批、证据规则和生命周期沿用原实现。

## 调用边界

- OpenCode 原生发现工具和技能。单文件技能使用可搜索的业务名称和说明，合并超过 1024 字符时保留原说明。授权包重新读取并校验任务固定摘要。多文件技能继续走受控工作区。目录发现和正文读取分别记录，按技能 ID、版本、字节数与 SHA-256 关联。
- 按签名授权及通道筛选工具，拒绝授权目录中同名冲突和无效输入类型。目录事件只记录通道、请求 ID、数量、字节数和摘要。2 MiB 回包上限仍有效。
- 仅 initialize、ping、tools/list 在连接被重置、管道断开或 socket 中断时允许重新请求一次。撤权、取消、HTTP 错误均停止。任何 tools/call 均无 Broker 自动重放。模板审批仍限 Java 签发的续查 ID。
- 核对 JSON-RPC 请求与响应 ID，并拒绝空回执、错误与结果混合、无效内容结构。已派发且回执不可靠时记录 RUNTIME_TOOL_OUTCOME_UNKNOWN。需先核对既有执行回执。此机制不能保证外部工具全局幂等。

## 可复现验证

在仓库根目录运行，OPENCODE 指向 2.6.3 二进制文件。

```bash
node --test cline-agent-server/test/{runtime-mcp,opencode-discovery,template-workflow,native-capability-files,opencode-native-boundaries,opencode-transcript,native-coding-recovery,opencode-stopped-checkpoint,partial-delivery,command-evidence-recovery,runtime-model,model-settlement-outbox}.test.mjs
node cline-agent-server/test/probe-opencode-mcp.mjs "$OPENCODE" --direct
node cline-agent-server/test/probe-opencode-mcp.mjs "$OPENCODE"
node cline-agent-server/test/probe-opencode-title.mjs "$OPENCODE" --discovery
```

105 项测试通过。断线测试在本地 HTTP 服务端收到完整调用后中断回包，确认调用仅一次。原生进程探针使用隔离的模拟模型和 MCP 服务。普通模式及 Code Mode search 均保留 3000 字符说明和尾部标记。并行两项调用分别返回失败与成功，技能探针验证正文回传。未在生产业务写入时注入故障。

## 18100 真实模型

- 任务 9e96550f 使用 qwen3.8-flash、IDS 审计 Agent 和合成工作簿。用户要求使用审计技能和系统日历，模型从 3 项授权技能中选择 IDS 数据集检查。正文读取为 1946 字节，与发现记录的版本、ID 和摘要相符。日历 get_calendar_context 成功。Java 任务事件可查目录和技能读取。模板目录含 6 项，编排层模板查询成功，未执行模板写操作。
- 日期 2026-12-18，数据 3 行，amount 合计 26。Java 返回 PARTIAL_SUCCESS，workflowOutcome 为 PARTIAL_RESULT，reason 为 evidence_sufficient，usableResult 为 true，两项缺失能力列表均为空。尚未定位业务部分成功的最终判定条件，保留原判定。模型按明确要求调用的结果不证明其在没有提示时也会主动选用。
- Java 账本中规划 4 次、分析 17 次，合计 248690 Token，逐笔与 Worker 用量相符。分析含两次压缩，共 41321 Token。此路由未独立核验供应商账单。简短问题仍产生长报告和较高成本。
- 两次早期验证因远程脚本损坏中文输入而取消，已修正传输方式。第一笔 305824 Token 已结算，另有一次释放。第二笔 150976 Token 已结算，另有一次派发后中止且无用量回执，保留 UNKNOWN 预留 49240 Token。按第三阶段核销流程等待可信回执，禁止估算入账。
