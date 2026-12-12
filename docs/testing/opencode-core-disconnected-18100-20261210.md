# 18100 OpenCode 模型连接回执修复

2026 年 12 月 10 日在 18100 核对原生仓储解释计划。整改前的 OpenCode 任务 `native-70c772dfed34efccf2b9426e67e97d9e3d18fa0c40a87b3e5410395ee8122e14` 成功封存并上传解释计划。Broker 却把全部 7 次模型请求记录为 `FAILED / CORE_DISCONNECTED`。这些请求均返回 HTTP 200 和完整用量，连接在最后一次收到数据后 2–7 毫秒关闭。

在 Linux 上使用相同的 HTTP/Unix Socket 测试，旧构建在客户端读取完整 SSE 后关闭连接时复现了误报。修复后，Broker 以实际已写出的协议终止帧作为完成证据。终止帧后的关闭记录为成功并标记 `downstreamClosedAfterCompletion`。终止帧前断连、上游流中断和用户取消仍保留各自的错误回执。回执继续使用供应商提供的用量，缺失用量保持未知。

生产等价候选通过 30 项定向 Node 测试。已有 `worker-exit` 用例在原生产代码和候选代码上都因停止凭证缺少 `running` 字段断言失败，该项单独保留。真实断连路径由已通过的 Broker HTTP 集成测试验证。

## 生产复测

18100 使用相同仓储请求和 `hy3` 启动任务 `553ada6c-518f-3fd1-b1db-0f0aa724fb4d`。六次模型请求都记录到已转发的 `[DONE]`，随后连接关闭。六次全部记为 `SUCCEEDED`，无 `CORE_DISCONNECTED`。原生解释计划为 `COMPLETED`，Silo 内的 `interpretation_plan.json` 可下载且 SHA-256 与归档回执一致。任务因后续 `BUSINESS_DATA_UNAVAILABLE` 以 `PARTIAL_SUCCESS` 结束，原会话可读，Broker 活跃 Worker 恢复为 0。

脱敏数据见 [core-disconnected-18100.safe.json](evidence/runtime-analysis-availability-20261210/core-disconnected-18100.safe.json)，SHA-256 为 `2ef1457d09c46f8de99b0614eb80956a9ee9c25b77f9c89bcc4522f7c45c6af0`。

## 部署与回滚

18100 使用的 OpenCode Broker 已部署镜像 `sha256:cfc4368bd37ba0ccfc47a9f3452dc29b230059c7d9857f5d3da640f5a6c9b34c`。切换前活跃 Worker 为 0。旧 Compose 残留容器引起短暂命名冲突，启动新容器后健康检查恢复。原 Broker 镜像仍保留为 `runtime-os-native-broker:core-disconnected-original`。

如需回滚，在部署主机确认活跃 Worker 为 0 后执行 `python3 /opt/analysis-answer-fallback.vvKd1JwO/core-disconnected/rollout.py rollback`，随后检查 Broker `/health/live` 和 18100 登录。
