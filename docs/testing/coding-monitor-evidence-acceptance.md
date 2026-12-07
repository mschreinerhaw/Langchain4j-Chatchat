# 任务监控的四项证据验收指标

任务详情页显示四个独立计数。结果送达与决策调整以本次任务的实际原生审计事件计算，并按会话关联。历史任务缺少这类事件时保留未知状态。

| 指标 | 计数范围 |
| --- | --- |
| 工具执行率 | 已登记应调用的任务中，存在原生证据工具调用的任务数 |
| 结果送达率 | Tool Call ID 和回执哈希均出现在实际模型请求审计中的回执数，占有证据工具回执记录的比例。重复发送同一回执只计一次 |
| 决策调整率 | 已送达的 `UNKNOWN` 或 `MISMATCH` 回执中，同一任务和问题后来移除原问题候选，并新增核对为 `MATCH` 的候选所占的比例。可跨会话跟踪。源码采纳需要单独验证 |
| 业务正确率 | 独立判分通过的任务数，占有通过或失败结论的独立判分记录的比例 |

## 应调用及独立判分记录

可通过服务端属性 `chatchat.coding.monitor.assessment-file` 指定只读文件。由信任的验收流程维护文件，并以原子替换方式更新。账户、运行、任务和输入快照必须与任务一致。独立判分还必须绑定当前结果版本并提供 `judgmentRef`。Java 自身的交付验收状态继续在原位置单独显示。重复记录、缺失记录和结果版本不一致都保留未知。

```json
{
  "schemaVersion": "coding-monitor.assessments.v1",
  "assessments": [{
    "tenantId": "tenant-id",
    "userId": "user-id",
    "runId": "run-id",
    "taskId": "task-id",
    "inputSnapshotRef": "input-snapshot-ref",
    "evidenceExpected": true,
    "resultDatasetRef": "result-dataset-ref",
    "judgmentRef": "reviewed-judgment-identifier",
    "verdict": "FAILED"
  }]
}
```

仅登记应调用时可省略结果和判分字段。验收流程取得独立结论后用 `PASSED` 或 `FAILED` 登记，其他值均保留未知。打开任务后可使用「刷新指标」读取最新记录。

只有终态且没有结果的任务可使用 `noResult: true` 登记 `FAILED`，同时仍需提供 `judgmentRef`。有结果的任务必须绑定实际 `resultDatasetRef`。

判分记录可以附带以下结构化字段。

```json
{
  "scores": {"requirements": 85, "evidence": 70},
  "causes": [{"category": "DATA_QUALITY", "evidenceRef": "reviewed-cause-identifier"}],
  "findings": [{"metricId": "observed_metric", "code": "SOURCE_MISMATCH"}],
  "repair": {"passed": 1, "entered": 2},
  "evidenceUse": {"passed": 2, "judged": 4}
}
```

评分取值为 0 至 100，能力键为 `requirements`、`planning`、`discovery`、`evidence`、`reasoning`、`coding`、`tools`、`repair`、`delivery`。原因只有独立记录提供相应证据引用时才展示。证据候选变更、随后文件改动、命令重跑与独立复核分别展示。

独立验收流程可以附加 `verifiedCorrections`。每条记录包含 `metricId`、`sessionId`、`toolCallId`、`receiptSha256`、`beforeSourceSha256`、`afterSourceSha256`、`sourceOrScopeChanged` 和 `calculationVerified`。只有独立复核确认来源或口径已纠正、计算正确，才将后两个字段设为 `true`。页面按会话、调用 ID 和回执哈希核对已送达的 `UNKNOWN` 或 `MISMATCH`，同一指标只计一次。已评估且没有有效纠错时显示 0。缺少独立纠错评估时显示待评估。

顶部完成数与平均耗时按结束时间筛选。其余累计卡片以时段内创建的任务为统计范围，当前运行数是授权范围内的实时投影。选择模型后，请求与 Token 只累计该模型的回执。Runtime 和 Skill 版本用可核对版本归入任务组，跨版本任务可能同时属于多个组。Skill 版本表示已交付的声明版本。没有可证实版本的历史记录保留未知。Token 用量按提供方回执统计，并列出覆盖次数。结算 Token 通过同任务的已结算账本记录取得。

新启动的隔离 Worker 记录 Executor 实际选中的镜像摘要。能够取得摘要时，Runtime 版本筛选使用该摘要。首 Token 延迟使用网关的首个模型增量时间。

普通监控页面只显示结构化事件细节。授权产物、源码与单独的执行输出继续通过已有任务权限读取。
