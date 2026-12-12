# P0 生产可用性实测复核

2026 年 12 月 10 日，使用 18100 当前运行版本执行两条真实只读任务。原始事件留在部署主机的受控验证目录 `/opt/analysis-answer-fallback.vvKd1JwO/`。候选测试清单与生产基线证据使用不同归属。

| 18100 任务 | 实际回执 |
| --- | --- |
| 行情分析 `c1e69bc9-067d-37ce-93dc-511c7194d25e` | Native 解释计划完成，授权能力匹配以 `NO_MATCHING_AUTHORIZED_CAPABILITY` 结束。无可核验行情快照。 |
| 仓储分析 `dc4580be-1c8e-3261-83e1-b19b445be19f` | 授权 MCP 目录查询成功，匹配两份授权模板。Java 最终以 `BUSINESS_DATA_UNAVAILABLE` 结束，未取得可验证的业务数据。 |
| 仓储任务 Native 计划 `native-d1ab25490a7b1ad9f0bfc82911aa0b073ada94e4fb841b142bdffaffb991cccc` | `COMPLETED`，44 条事件，无待对账。`interpretation_plan.json` 为 4723 字节，经原接口下载后的 SHA-256 与归档回执一致。原会话重读成功。 |

仓储任务第 21、23、24、26、28 条观察中的 `CORE_DISCONNECTED` 属于解释计划的 `MODEL_REQUEST_COMPLETED` 对账记录。计划最终完成。上层失败原因来自后续数据阶段。缺少业务快照，因此无可核验的 Python 指标、PNG 或业务报告。

## 阻塞与门禁判定

- 18100 当前 API 镜像为 `sha256:7d9528f3cfe2ba474ed8c784446eeaf82ab930aefca599c41c44f0ad7a84a0d6`，数据库没有候选使用的 `analysis_started_at` 或 `analysis_deadline_at` 列。
- 隔离候选 API 镜像为 `sha256:3d649039b52b39672ad802cc42d3ae5e0064849324bdc44a46bec84ab7aa8f91`。部署关闭 Coding、Native Unified 和资产存储，候选库只有一个数据源且运行时工具绑定为零。现有候选无法建立真实授权取数到 Native 分析的链路。
- 已运行现有核验脚本，退出码为 1，结果文件保留在同一证据目录。两项生产基线记录没有填报为候选 T01–T25 通过项。60 分钟候选长任务尚未启动。

## 部署回滚方案

生产切换前，保留当前 API 镜像摘要、正在运行的 JAR 哈希、启动参数、网关上游映射和卷清单。数据库迁移只增加两个可空列，先在候选复核，再按现有发布流程应用。回退应用时保留新增列及已生成的 Silo 产物。

若上线后触发回退，使用已核对的原镜像和网关上游恢复流量，沿用原有数据库、Silo 和 Temporal 配置。通过已发布的健康和认证接口、旧会话重读及已有报告下载确认回退。对候选已认领任务由现有停止和对账机制处理，保留原任务 ID 与归档清单。本轮未切换或重启生产服务。
