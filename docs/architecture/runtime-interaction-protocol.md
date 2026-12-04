# Runtime 动态交互协议

## 仓库审查

| 现有能力 | 本轮接入方式 |
| --- | --- |
| `AgentStageReviewService`、`agent_stage_checkpoint` | 沿用阶段结果及执行尝试标识。自动执行和智能协作保存阶段结果后继续运行。逐步确认沿用阶段确认接口。 |
| `AgentTaskEventStreamService`、任务事件表 | 结构化展示载荷随 `STAGE_OUTPUT` 保存，经相同的所有者检查和 SSE 回放。 |
| 原生解释计划 Skill、`node-validation.py` | 在当前解释计划契约中增加可选卡片，复用原有提交前校验和有限修复流程。 |
| Catalog、模板绑定、权限确认 | 交互卡片只包含展示用数据。资产授权、参数绑定和风险处理继续由原有执行链完成。 |
| 对话阶段视图 | 继续使用阶段成果、可折叠事件记录和确认组件，新增协议类型注册入口。 |

## 接口与兼容

- `POST /api/v1/agent/tasks` 支持可选 `collaborationMode`，值为 `AUTOMATIC`、`SMART` 或 `STEP_BY_STEP`。新对话页默认使用 `SMART`。旧客户端及旧任务省略字段时沿用逐步确认。
- Cline 在当前解释计划中可选提交 [交互契约 1.0](../../coding-agent-node/skills/interpretation-plan-builder/interaction.schema.json)。`INFORMATION` 用于推荐方向和预期成果。`TEXT_INPUT` 用于取数前缺少必要业务输入的场景，限具有可恢复检查点的 Java 编排路径。Java 从任务执行上下文绑定身份和版本，以 `STAGE_OUTPUT` 持久化并推送 `OPEN`、`RESPONDED`、`APPLIED` 状态。模型不得指定任务身份、状态、执行权限或浏览器代码。
- `POST /api/v1/agent/tasks/{taskId}/interactions/{interactionId}/response?tenantId=...` 接收 `attemptId`、`revision: 1`、32 位小写十六进制 `requestId` 和最多 2000 字符的 `value`。同一请求标识和内容可重试。Java 在任务锁内校验当前用户、租户、执行尝试和版本，拒绝已关闭交互的新响应。响应和解释成果保存在同一检查点，当前尝试恢复时复用解释成果，把用户补充内容交给 Catalog 选择、参数绑定和分析计划。
- 当前阶段的既有输出、进度及确认事件按原协议回放。未知展示类型由客户端忽略。自动执行模式忽略建议卡片。

## 数据预览

- 已保存的授权模板 JSONL 快照可从对话阶段中展开分页。文件预览沿用同一接口。每页最多 10 行、每次读取不超过 512 KiB 的 MinIO 字节范围。SQL 保存身份、归属和版本元数据。游标按行边界前进，表格应用现有字段过滤和单元格截断规则。
- 已索引文档通过现有 OpenSearch 索引按文件、租户、用户及原件哈希读取，每页最多 3 个片段。不受支持或尚未索引的文件继续使用小文件预览或显式下载。
- 新增 `GET /api/v1/data-science/user-assets/{id}/rows?cursor=0&limit=10` 和 `GET /api/v1/data-science/user-assets/knowledge/{id}/text?cursor=0`。客户端使用响应的 `nextCursor` 继续请求，游标为空表示结束。

## 尚待实现与验收

多字段与选择类交互组件、按时间过期和主动跳过仍待实现。取数开始后的补充要求、报告局部修订和复用、四阶段视图和右侧面板仍待接入。当前功能未完成真实业务验收及同条件的耗时和 Token 对比。

隔离环境验证时应先发布支持可选字段的 Cline 校验器和 Skill，再发布 Java API 和前端。当前切片复用原表，无数据库迁移。可切回旧控制台或回退上述服务镜像。回退时，旧客户端会忽略结构化展示字段。生产上线需独立确认。
