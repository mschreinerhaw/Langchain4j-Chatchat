# 18100 统一收尾与降级缩短时限验收

2026-12-11 在 18100 以 100 秒运行时上限验收。使用 Chrome、OpenCode v2.4.5、平台现有 qwen3.8-27b 和用户授权上传的合成 CSV。真实模型、执行器、工作区、归档和会话均参与。采用临时配置触发真实时限，无人为休眠、模拟模型回执或模拟终态。候选 Java 镜像为 `sha256:f1058dd1e9f9dfaffd1cfd449ceeab662d57dc6902413d198e296f917f3a3f60`。

| 测试 | 用户任务 ID | 核验结果 |
| --- | --- | --- |
| 整改前 A100 | `6b00b612-cb86-4647-928f-a72c0cd77e92` | OpenCode 确认停止，Java 附件分析入口将超时回执转换为 `IllegalStateException`，用户只收到失败提示。 |
| 候选 B100 | `cbbe3deb-b116-4302-930b-3a14e5098bbd` | 超时后默认模型 deepseek-v4-pro 调用一次，14.485 秒后交付带数据限制的答复，刷新可见。 |
| 候选 C100 | `79bce10b-5cdc-4973-acd4-016fb5985fd2` | 同一附件分析入口记录 `ANALYSIS_TIMEOUT`，15.882 秒后确认停止，26.134 秒后交付。默认模型仅调用一次，使用 789 Token。授权输入快照保持可下载，大小和 SHA-256 均匹配归档信息。 |
| 候选 D100 | `d75a043b-eec7-4a17-a028-0340a9c99d85` | 超时前 Python 成功执行一次，结果是 3 条记录、金额合计 47.5。超时后 0.732 秒确认停止，1.412 秒后直接交付归档的原 Markdown，未调用降级模型。 |

C100 与 D100 的原任务租约均释放。各候选样本在原生停止后第二次读取时事件序号不变，也未观察到新分析模型请求或替代 Worker。每个样本只产生一个最终结果，`RESULT` 和 `COMPLETE` 携带相同内容摘要。回滚并重启 Java API 后，重新登录并打开 C100、D100 历史会话，两轮各只显示一份与原展示一致的最终内容。D100 重启后仍可下载同一份 563 字节报告，SHA-256 为 `a8fb2588eb73799d4df24a9df8e7d0bd685f5851b1382c38b7f3d4713286866d`，与 Workspace 文件一致。D100 报告仅包含已计算的行数和金额合计。类别占比、空值和重复行复查尚未完成。

附件分析入口现在将已确认停止的超时结果交给统一收尾。没有可展示报告时触发默认模型，已有经 Runtime 校验并归档的 Markdown 时直接复用。用户取消或仍需对账的执行维持原状态。服务器从源码构建候选镜像，51 项定向 Java 测试和 3 项门禁脚本测试通过。

本次通过按用户确认的缩短时限验收。试验只使用合成附件，未覆盖真实业务 MCP 取数、完整 T01–T25 或持续整 60 分钟运行。正式门禁脚本保持原有条件，对本次证据返回 1。部分 Workspace 留存的 `session.json` 仍显示历史 `running` 快照，停止判定使用原生执行控制回执、稳定事件序号和工作区关闭标记。

临时配置和候选镜像均已撤回。18100 恢复原 Compose 配置及原镜像 `sha256:c4d863eb1e758ae4354d45568419d694d163bd15184c4aff5ca9972377ab8b2f`，正式时限 60 分钟。服务器验证了镜像、Spring 配置及 HTTPS 健康检查。若复用此候选镜像验收，仅覆盖 API 服务，沿用原 Compose 配置保存镜像与 Spring 配置，测试后撤除覆盖并重新创建 API 服务。

- [结构化验收数据](evidence/runtime-analysis-closeout-short-18100-20261211/short-acceptance.json)
- [重启后会话与下载验证](evidence/runtime-analysis-closeout-short-18100-20261211/post-restore-browser.json)
- [下载的 Markdown 原件](evidence/runtime-analysis-closeout-short-18100-20261211/D100-report.md)
- [正式门禁结果](evidence/runtime-analysis-closeout-short-18100-20261211/strict-gate-result.txt)
- [证据文件 SHA-256](evidence/runtime-analysis-closeout-short-18100-20261211/SHA256SUMS.txt)
