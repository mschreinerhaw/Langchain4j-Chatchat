# Runtime OS 分析可用性 P0 发布门禁

分析时限、异常降级和成果交付共用一条收尾链路。原始执行状态和用户应答状态分别保存。

| 条件 | 交付优先级 |
| --- | --- |
| 分析正常完成 | 交付完整报告 |
| 交付失败且 Workspace 有合法报告 | 校验归属、授权和完整性后恢复原报告及附属文件 |
| 中间步骤无法继续 | 优先提供已有成果，再由默认模型给出受限答复 |
| 分析达到 60 分钟 | 停止并对账，在原会话交付已有报告或阶段性 Markdown |
| 可用模型连接均失败 | 确定性展示已核验的成果，并保留合法产物下载 |
| 没有可用模型和有效成果 | 在原会话返回服务暂时不可用提示 |

用户取消、身份失效和权限拒绝沿用原有拦截。收尾通过原任务账本保证幂等，复用已有的授权数据、计算结果和归档。

## 候选验收

任务书 T01–T25 每项都要有通过回执。缩短时限可以覆盖自动化故障注入。另需一次实际运行到 60 分钟上限的 OpenCode 任务，验证停止确认、合法产物保留、阶段性 Markdown、会话刷新及唯一最终答复。核对停止后的原分析模型请求数、收尾阶段的 MCP 重放次数和替代 Worker 启动次数均为零。

```sh
python scripts/verify-runtime-analysis-evidence.py /protected/availability-evidence.json --availability <candidate-revision>
```

- `candidateRevision` 使用实际待发布的提交或镜像摘要，并与命令参数一致。
- `cases` 使用 `T01` 到 `T25` 为键。每项应有 `passed`、相对清单目录的 `evidencePath` 和文件的 `evidenceSha256`。回执应关联具体候选任务或自动化测试。
- `realOpenCodeTimeout` 记录 `environment`（`isolated`）、`engine`（`OPENCODE`）、`taskId`、`analysisBudgetMs`、`analysisElapsedMs`、`originalReason`，以及证据路径和 SHA-256。它还记录 `nativeStopConfirmed`、`legalArtifactsPreserved`、`markdownDelivered`、`conversationReloadVerified`、`originalModelRequestsAfterStop`、`mcpReplays`、`replacementWorkerStarts` 和 `finalAnswerCount`。
- 清单和回执留在受控目录。核验脚本检查证据完整性和门禁字段。实际行为及业务真实性以对应回执为准。

## 当前判定

**未通过。** 已有 59 项定向测试及 2 秒候选 Web 验证。仍缺真实 60 分钟 OpenCode 收尾、运行中成果保留、图表复用，以及部分 MCP、进程重启和跨用户并发收尾的端到端证据。18100 保持原版本。[已有验收记录](runtime-analysis-closeout-20261210.md)
