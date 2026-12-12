# OpenCode 成果收尾专项验收

当前候选 `da0dbf98025e20936a5d4b672eb2f4c1db0dbaeb` 部署于独立环境。API 镜像为 `sha256:3cb5f062cd8f7619e1e8d5fff908e77d79a3fb84773c3044b2cdec107a788f8f`，Broker 镜像为 `sha256:dbe1e480e55868e87434ee0db9ff411536efb5f7a8d14513c5a9f0bf99487783`。使用此前核验的 Web 构建产物和 OpenCode 2.5.1 Worker。受控证据目录为 `/mnt/disk01/opencode-p0-candidate.SmolVNRR`。部署回执 `closeout-release-deployment.json` SHA-256 为 `afad7730a29e53a7e38173efd7ef3e587c524c4e9c3238eed357e7dfe5a73f29`。

## 原任务对账

任务 `native-b1ce5c29200c8f78936698cc0037a9438814b085f5d13fc5b65925a64f51c03a`，原生 Session `ses_dd05dce6e7e21e8949b9353dea9ac98f`。

- Worker 记录 25 次模型调用，其中最后一次为 `RUNTIME_DEADLINE_EXCEEDED`。供应商回执记录 412,324 个总 Token。最后一次失败请求没有用量回执。
- `/usr/local/bin/python3 -I -B` 成功执行 6 次。入口为 `src/probe_env.py`、`src/analyze_snapshot.py` 和 `src/verify_delivery.py`，退出码均为 0。
- 北京时间 12:26:05.949 前后已写出最终 Markdown、PNG、JSON。随后又执行一次分析脚本和一次交付验证脚本，最后一次模型请求于 12:26:18.390 因截止时间失败。原生事件没有自然回合完成回执，随后收到取消完成。Broker 留存 `running=false` 和 `allocationFenced=true`。
- Java 最终状态为 `BUDGET_EXCEEDED`，原因 `DEADLINE_EXCEEDED`。180 秒来自该次探针的 `maxDurationSeconds`。默认业务分析配置为 `PT1H`，同时受任务截止和收尾预留时间约束。
- 该任务为普通可视化报告。旧 Broker 的任务记录没有产物基线；停止后的部分产物端点无法建立库存。正式及实时接口均无可交付文件。旧任务文件的运维留存用于对账，候选的通过证据仅从授权接口获取。
- 原任务没有进入正式交付和补交调度。文件生成后的额外调用来自原生回合中的计算与验证。当前普通 OpenCode 交付校验会记录拒绝并进入收尾，Java 不会为格式问题再发起同一回合的补交。

| 旧工作区文件 | 字节数 | SHA-256 |
| --- | ---: | --- |
| `output/report/report.md` | 1830 | `aa5eb2a41e975e3ee3735df5efb0142e5105ce2ee8d5cf5b365a41e9760c44a8` |
| `output/report/charts/fixture_count.png` | 62706 | `f87420264c753d4c63e3ecc07eb802c76066d6204f61669fe0f1a336aa91926d` |
| `output/analysis/fixture_summary.json` | 598 | `15175f1832aee5d824c507909a45cc49db848a6be1bcbb2dba28a387e14a8ee4` |

## 整改

Java 控制器在模型运行时对受签名任务契约约束的产物定期取样。两次观察的路径和摘要一致后，通过现有工作区、权限、Silo 不可变对象及内容校验写入阶段版本。原始 Markdown 和 PNG 即可查询，显式要求 RESULT 的图文任务还可归档 `output/result/` 内的 JSON。经执行回执或成功写入事件验证的源码可按已授权 SOURCE 契约归档。任务所有者能通过已有成果 API 发现和读取阶段版本。

停止后沿用同一不可变原件身份和版本，字节不变时幂等复用。临时存储错误触发有界的同文件归档重试。阶段版本可在 Worker 不可达时从 Silo 读取，任务终态仍由执行回执决定。正常交付继续走现有封存流程。

Java 定向测试 23 项通过。Linux Node 定向测试 20 项通过。

## 真实模型回归

以下均使用相同三行合成 CSV 和 `qwen3.8-27b`。正式文件从授权交付接口取回，阶段版本从授权实时成果接口发现后再下载。

| 验收项 | 候选 | 观察结果 |
| --- | --- | --- |
| 正常完成 | `e141497d` | 原提示及 180 秒预算的原样复跑任务 `native-a45db57b4b692672bbd923bf1679403cc8c4ddc27636f5eef3482ac5e9c6bd94` 在 163.6 秒完成，Markdown、PNG、JSON 均可下载，下载摘要等于登记摘要。 |
| 主动取消 | `6fa0db24` | 任务 `native-aec63415591660afddcc6bfa8ad5d7e0e832708284d7860edfa1a68178942f78` 在运行中归档三件文件。取消回执为 `CANCELLED`，从 Silo 下载的文件 ID 和哈希全部保持一致，停止后没有模型请求。 |
| Worker 异常退出 | `6fa0db24` | 任务 `native-bdfde597e52980bcf24390d3226c2abe910def94b68f155cf984f42f649b9142` 在 Silo 有三件阶段版本后终止原容器，替换 Worker 以 `NATIVE_HISTORY` 续接同一个 Session `ses_aa3c0ebba311c5228e8215d9ae27c029`。最终预算到期，旧版本仍能下载。原 Worker 停止后没有继续发请求。替换代次发现了相同字节，形成重复归档 ID，后续提交把原件身份改为任务、路径及摘要。 |
| 候选 Silo 暂断 | `6fa0db24` | 任务 `native-0113c268fa10912279915a9558540e5a70e55aac1d7ed5f7bb89ac17b738a079` 已写出 Markdown 且阶段版本尚未登记时，对独立 Silo 注入约 10 秒网络断开。服务恢复后，阶段原件和正式文件均可下载，Markdown 的 SHA-256 与断开前工作区文件相同。原生任务完成，始终使用同一个原生 Session。 |

真实回执文件分别为 `closeout-case-B.json`、`closeout-final-case-C.json`、`closeout-final-case-D.json`、`closeout-final-case-E.json`。原生回执合集 `closeout-final-native-receipts.json` SHA-256 为 `27077be4c0d22412bd10778c42c8f152c6cecaa8d0ee857616adaffb4c3ba4d4`。独立下载验证检查 Markdown 的期望结论、PNG 块 CRC 和图像数据、JSON 结构和 SHA-256。

### 当前候选复测

- 原始任务输入的正常完成用例 `native-d9c90b14af8d6e83587d800f611b12135dab648bc8e28c4b9baac6bb8b30e5f2` 用时 124.18 秒，终态为 `COMPLETED`。Markdown、PNG 和 JSON 均通过授权接口下载并对账。回执 `closeout-release-case-A.json` SHA-256 为 `e66866309ec7d35db23ecb5bc2154c4188125227a231e0b191a9187b8b1462f8`。

- 预算到期任务 `native-432cd1664a8d5ff59f56687bed418b07c953a6b993c94ec6b34d6cc1bc6b8883` 在 115 秒预算结束后进入收尾，保持 `BUDGET_EXCEEDED / DEADLINE_EXCEEDED`，原生停止已确认。工作区截止前生成的 Markdown 可下载，文件 SHA-256 为 `9ce77d11f7dd67b7e9f83ad48070857d3c0cf112e97ca93a41f013a9ecbc6894`。该次截止时只有 Markdown，PNG 和 JSON 尚未生成。受控回执 `closeout-release-case-B.json` SHA-256 为 `792912c8ac21f5fa8c59ea580ca33634eb7e2226d4ac4f109278b4321a01f9df`。
- 主动取消任务 `native-15b562e7f4adcfc38b311c5697032a6a060f59338beca1e83eec534ada4baf7f` 在 Markdown 已可下载后通过授权 API 取消。终态为 `CANCELLED`，停止确认后仍可通过原 ID 下载，哈希一致。回执 `closeout-release-case-C.json` SHA-256 为 `2b0b2f993fd0b5dc4eed9b15fcdc01a875636a1fffc453aaf3addcc014439421`。
- Worker 异常退出任务 `native-6b393c8ceff061c414344021559c6ffd1d1548f8c20a21c2690a0350568f5896` 在三件原件归档后终止原 Worker。随后正式完成。终态仍有 3 个阶段版本，三个 ID 和 SHA-256 均与中断前一致。正式封存保留独立签名记录，因此成果接口同时列有阶段原件与正式副本。回执 `closeout-release-case-D.json` SHA-256 为 `a091f64c0f6429c577df8fc4cbbbf84a08c046983656547c2c881af9569ca5e5`。
- Silo 暂断任务 `native-726e316e2c71ec834fd30ebed49c3543deea65410a56e930e985aafe5d345c8f` 在报告写出后触发约 10 秒网络隔离，确认端点不可用后恢复连接。此前工作区的原始报告以同一 SHA-256 通过阶段文件接口可读，后续生成的正式报告另有签名回执。任务最终 `COMPLETED`。回执 `closeout-release-case-E.json` SHA-256 为 `b2533bf76e466bd61d12b25b5be08c899c5082657b6a9d6d2334630ec280809c`。

当前候选的独立下载验证清单 `closeout-release-independent-verification.json` SHA-256 为 `5c7f2f0d6ddf35e3337906e1feaa2897d3dcb64f8cc7b8ac2c9106dc1efd6228`。共验证 22 个 Markdown、PNG 或 JSON 下载项，各项 SHA-256 与登记一致。原生停止和供应商用量回执 `closeout-release-native-receipts.json` SHA-256 为 `09275ed5c39b3030dc73e75e132cb78ff2a25c7e4705563bc50854b7874c7ea8`。所有原生 Worker 均已停止，停止后新模型请求均为 0。D 的两个 Worker 使用同一原生 Session `ses_6198d5bf54291cbc946bad07926a9bfa`。E 只有一个 Worker 和一个原生 Session。终态后跨长时间 Silo 故障的后台补归档、原会话页面刷新和唯一最终答复仍需单独验收。

## 发布阻塞

候选库仍为 90 个 SQL 模板、0 个 SQL 数据源、0 个模板查询绑定。真实 InnoDB 的审批和数据交付仍缺授权配置。独立 OCI Shell 生命周期、跨主机原生检查点恢复、生产旧版本无损回滚、真实 60 分钟及完整 T01–T25 仍待验收。现有门禁脚本对当前候选返回退出码 1，结果 SHA-256 为 `e8216443fa56ecea9e8127af2a91dfe6e5a74f77430bc16c84ade0748bd22d48`。18100 继续运行原镜像，生产通用 Shell 策略未调整。
