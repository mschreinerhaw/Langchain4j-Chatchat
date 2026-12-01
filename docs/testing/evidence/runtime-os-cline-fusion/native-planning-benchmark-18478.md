# Cline 规划增强验收基线

2026-12-01 从 18478 的 Gateway 审计和正式业务任务归档复算。两次任务均使用实际供应商模型 `qwen3.6-35b-a3b`。第二次使用加强工具名约束的 Skill，未验证 Cline 在正式任务中调用 Python Planning Helper。两次运行的部署与请求配置有差异，以下数据用于定位问题和校验统计口径。

| 指标 | 工具名被拒绝的 Docker 任务 | 加强工具名约束的 Docker 复测 |
|---|---:|---:|
| 正式业务任务 | `6ff14b0f-e58a-3a07-bbd8-38e5143fca28` | `67bd9d43-3e48-3bce-a724-c96a713f2f96` |
| Gateway 记录的不同原生计划提交 | 2 | 3 |
| 首次提交形成计划检查点 | 否 | 否 |
| 最终形成计划检查点 | 否 | 是，审计事件 `2005` |
| 规划阶段确认发往供应商的请求 | 15 | 10 |
| 规划阶段输入 / 输出 Token | 273,206 / 10,389 | 152,584 / 12,562 |
| 从首个规划模型请求到检查点 | 无检查点 | 126.762 秒 |
| 已核验的容器清单及完整报告 | 无 | 无 |
| 正式任务终态 | `FAILED` | `CANCELLED` |

第一条记录在 SSH 派发前因工具名无法匹配冻结授权目录终止。第二条记录进入执行阶段，供应商返回 HTTP 429 后出现 `MODEL_ACCOUNT_UNAVAILABLE`，任务最终取消。两条记录都没有完成业务交付。

## 复算口径

[规划审计摘要脚本](../../../../scripts/summarize-native-planning.py) 按 Worker、逻辑 Session 和租户筛选 Gateway 审计，以原生 Tool Call ID 去重计划提交，并用产物 SHA-256 与检查点关联。没有检查点时，使用执行阶段开始或 Worker 停止作为观测边界。相同产物重复提交且检查点无法区分调用时，首次提交结果记为未知。这里只统计执行阶段标记为 `PLANNING` 的模型请求，分别记录供应商派发、HTTP 状态及 Token 用量覆盖率。缺失用量保留为未知或显示为不完整的已观察合计。

在隔离服务器上用以下命令对每个样本复算。三个标识均来自目标 Worker 的审计记录，审计文件由 Gateway 写入。

```bash
python3 scripts/summarize-native-planning.py --audit "$GATEWAY_AUDIT_JSONL" \
  --worker-id "$WORKER_ID" --session-id "$SESSION_ID" --tenant-id "$TENANT_ID"
```

归档审计位于 `/opt/runtime-os/p18-d736e9f/g18478/state/audit.jsonl`。正式任务终态可从隔离验收归档 `g001-reviewed-publication` 下的 `native-receipt-candidate/docker-state.private.json` 和 `exact-tool-name-skill/docker-state.private.json` 核对。

## 对照实验与交付指标

使用同一批正式入口任务，固定部署版本、实际供应商模型及参数、授权目录版本、数据快照和任务输入。每组用独立任务与 Session，分别运行原生 Cline 与启用待测辅助能力的 Cline，记录 Skill 版本、Python 调用回执和供应商限流。沿用 [正式任务采集](../../../../scripts/benchmark-runtime-analysis.py) 和 [同工作负载比较](../../../../scripts/compare-runtime-benchmarks.py) 保存每次任务的结果、计量和耗时。

| 指标 | 分母和证据 |
|---|---|
| 首次规划通过率 | 首次提交结果可判定的任务；保留无提交和无法关联检查点的数量。按任务约束逐项复核业务规划正确性 |
| 首次结构化输出通过率 | 首次结构化输出校验结果可判定的任务；取原始校验回执，首次计划提交可能发生在一次或多次结构修订之后 |
| 数据获取成功率 | 要求取数的任务；核对执行回执、完整快照和文件哈希 |
| 分析准确率 | 可与冻结数据复核的预定义结论；保存逐项对账与分母 |
| 报告生成成功率 | 要求报告的任务；以 Runtime 接收产物且通过交付门禁为准 |
| 端到端成功率 | 所有已提交任务；正式成功终态且所需业务产物通过复核 |
| 单任务模型成本 | 每任务供应商可核对的计费或账单；Token 另行展示 |
| 单任务人工介入时间 | 人工处理时段或已核实的无人参与记录；保留缺失样本数 |

两条历史样本没有足够证据计算首次结构化输出通过率、分析准确率、货币成本或人工介入时间。规划请求与 Token 的观察差值暂不作为性能收益。
