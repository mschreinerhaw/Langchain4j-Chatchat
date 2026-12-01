# 18478 三项只读模板发布与验证

2026-12-01 在 18478 使用具备发布和分配权限的账号，通过平台正式接口发布。发布前已核对[模板正文、资产和完整修订指纹](template-release-review-18478.md)。发布后经 API 及只读数据库查询确认以下修订均为 `RUNNING`，API 返回 `reviewed=true`，指定 Agent 的工具清单包含相应的发布工具。

| 模板 | 资产 | Agent | 发布 ID |
| --- | --- | --- | --- |
| `CHECK_DOCKER_PS_ALL` | Docker 数据库模拟服务器 | `server_ops_assistant` | `c68173ed-cb63-4a48-b451-a489f2877bfd` |
| `MYSQL_INNODB_STATUS` | LiveData测试库_223 | `db_ops_assistant` | `d0e273f6-d49c-44d8-8fe9-f12579e321c3` |
| `MYSQL_INNODB_TRX` | LiveData测试库_223 | `db_ops_assistant` | `1087975a-1ce2-4d54-9ed2-74aec6d7bbdd` |

服务器证据目录为 `/mnt/disk01/source-restore-82064d396/g001-reviewed-publication`。`publication-proof.json` 的 SHA-256 为 `4723fbe3f8bd15df6a9da0507b89abfc8edb2ac09f4e2c9c8249fe67f41ead6a`。

首次测试仅提交新增模板，既有工作流返回 `REQUIRED_CAPABILITY_UNAVAILABLE`。两任务均在模型和业务工具派发前停止。随后以各 Agent 已有的正式绑定清单重提，未新增其他能力授权。

| 场景 | 首次任务 | 正式重测任务 |
| --- | --- | --- |
| Docker | `a9267370-998a-3952-b1a8-bb0a42832ed2` | `de6e51dc-df58-3640-bc9d-410069a29fec` |
| InnoDB | `5f2f186c-04ed-3f89-9b1b-e5f820f13361` | `1a9041e0-35f3-3391-9951-a9968f9a014c` |

## InnoDB 真实执行

| 模板 | SQL 实际返回 | 原始结果 SHA-256 | 回执后真实供应商请求 |
| --- | --- | --- | --- |
| `MYSQL_INNODB_STATUS` | 成功，1 行 | `874cd494ee9340a6da2d66ec52c75ef702e6364e81483e2203cd191cc3e71a56` | `414566dd-f31a-4bef-8802-2f0c8558c43c`，HTTP 200 |
| `MYSQL_INNODB_TRX` | 成功，0 行 | `67aa252ee02430ac18395fa6a13e36a57ddd8d43262d27a9d227f8b102366057` | `2d667fde-1978-4ff7-90d0-b58633b13f85`，HTTP 200 |

两次成功调用分别使用发布 ID 和原生 Tool Call，Gateway 的派发和回执事件中的 Session、Core、Epoch、Round、Tool Call 及 Receipt 完全匹配。原始数据哈希和 Gateway 回执哈希均独立核验。原 Core `1796107624418_gwjgt` 的持久化历史中，两条 `tool_result` 均含对应的 `tool_use_id` 与原始数据哈希。两条业务 `NativeMcpWorkflow` 的服务端历史均通过 SDK 重放。首次参数或授权拒绝保留在原始证据中，同轮后续调用通过既有准入并成功执行。

InnoDB 主任务最终为 `FAILED`。执行轮完成取数并续跑，随后 Core 记录 `Native Agent stopped: aborted`，正式任务以 `EXECUTION_FAILED` 结束，工作区未生成报告。业务取数和同 Session 续跑通过，完整报告未交付。

| 证据（服务器子目录 `formal-agent-bindings`） | SHA-256 |
| --- | --- |
| `innodb-analysis-history.json` | `a29852b01308fd204582de9152e7acdedc507c8adf779240a82a00f1d8a8044f` |
| InnoDB STATUS Temporal 历史 `native-mcp-v1-5873d6e99007279542b92cce96fd67b0eb07e623e9a76244f475bd3850508e3a.json` | `eb3175af4bfd7e41f8e8c7b598cbb2cad3381c2ab9ede166bc34c83d27eae271` |
| InnoDB TRX Temporal 历史 `native-mcp-v1-9a7cde79768fce20483c234adb7bdb9cec83515677833a5fea44b0a9a19c0309.json` | `872b8ef6da70da872af46d336003bab987d0b366c7540458584a78c60c06b7ff` |
| `business-receipt-proof.json` | `58b58fbbf108256c002095194972df37505f565e49b0c353e47be4984adf12e7` |

## Docker 真实执行测试

原 Session 收到计划校验反馈并修订，15:28:56 写入正式计划检查点。Cline 在正式执行轮次发现已发布模板，经 Temporal 调度 `CHECK_DOCKER_PS_ALL`。工具执行请求 `0272a79a074190f60af6c2afdb28dbeb67b8da78eb4d2f9c3a78c8e222ddba8e` 在实际 SSH 派发前被 MCP 拒绝，返回 `TEMPLATE_ACCESS_DENIED`，原生回执为 `TEMPLATE_EXECUTION_REJECTED`。本次未取得容器清单。

15:30:58 供应商返回 HTTP 429，15:31:00 后续请求被网关标记为 `MODEL_ACCOUNT_UNAVAILABLE`，原生 Session 进入 `failed`。正式任务仍显示 `PLANNING` 时，使用正式取消接口收尾，仅停止本次 Docker 测试。最终 Agent 任务为 `CANCELLED`，Temporal 无待执行 Activity。三项发布均保持 `RUNNING`。18100、18477、18478 的访问探测均返回 HTTP 200。

| 证据（服务器子目录 `formal-agent-bindings`） | SHA-256 |
| --- | --- |
| `docker-provider-denial.json` | `f4b08d8efc81f84c3a8a8d0dd2699978821b3ca9dd56507fbfbbe32c5385b0a9` |
| `docker-denied-mcp-history.json` | `755ea1787b204c7db899cd93aa161a9806cc17985c6167b7e05af5a5bd021e8f` |
| `docker-analysis-final-history.json` | `5c6bb122302e7548d95687368ebc06ccba7ab6c98d312615d9e3dc1e21809ec8` |
| `test-summary.json` | `dd92b511eb44e64084514f32e35af3f395f22aec477524d7ba2e9d7670f9b7de` |

发布及 Agent 绑定 3/3 通过，实际取数 2/3 通过。Docker 正式 SSH 取数、完整报告和 Worker 故障恢复未验收。G001/G002 保持开放。
