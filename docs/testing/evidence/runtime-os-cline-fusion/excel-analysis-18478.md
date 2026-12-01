# 18478 Excel 附件分析验收

2026-12-01 在 18478 从源码构建 Excel Skill 候选。编译和镜像构建在部署服务器进行，PyPI 下载使用配置的代理，Wheel SHA-256 在构建前核验。保留隔离环境原 Compose 和 Worker 镜像用于回滚。18100 和 18477 的容器 ID 与启动时间前后一致，18100、18477、18478 均返回 HTTP 200。

| 组件 | 源码版本 | 镜像 ID |
| --- | --- | --- |
| 初始 Excel Gateway | `ab84fa8ca` | `sha256:0fdcce73968f1e289746f8989b488fa0989a555ffbdaa19ee52f1b868c2c4e79` |
| 当前 Excel Gateway | `4a7a5aaf1` | `sha256:a1693b205e9674c26319a6f7a19dc1fce05514e4c1376522204a9dca2c62d200` |
| Excel Worker | `ab84fa8ca` | `sha256:93f75b15db66c50a08b0286870b62f37872268fc96566eecc161c8b65da69249` |

## 正式附件入口

通过 `/api/v1/data-science/user-assets` 上传仓库中的两份销售样表，回读字节和 SHA-256 与原始文件相同。通过同一路由的 `/analyses` 提交对照分析。请求 `excel-accept-5add9076aea84a1f8651bd382d1d0ed6` 分配给真实 Worker `e1ae004a-ba77-4721-9d7d-09d212dec800`，审计确认发现 Skill `excel-analysis@1.0.0`。实际模型 `qwen3.8-omni-flash` 收到供应商成功响应。

两份文件均由内置 `profile_excel.py` 在该 Worker 中完成核验。结果依据 `sales!C2:C5`，每份各 4 条记录。金额按十进制数值核对，Excel 两种格式对整数的字符串表现可能不同。

| 格式 | 工作表 | 记录数 | 金额缺失 | 合计 | 最小值 | 最大值 | 均值 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| .xlsx | sales | 4 | 0 | 4,900.65 | 560.25 | 2,199.90 | 1,225.1625 |
| .xls | sales | 4 | 0 | 4,900.65 | 560.25 | 2,199.90 | 1,225.1625 |

| 格式 | 原件 SHA-256 | Python 分析调用 ID |
| --- | --- | --- |
| .xlsx | `d282de4a48bd720e5640e7d3f954b6940baefcf7758959d7fdeb18a44d6adc95` | `916b1a9f-3a8d-4449-8893-a9d660d9ed47` |
| .xls | `a2774a501948f976d6bd518f9ec4e01f3dc545bca53ae8b1e8f377a1de096188` | `0f2a97ee-18a1-4a9c-8ffb-2642efd31348` |

新 Worker 镜像中还验证了多工作表、非第一行表头、空值、公式、错误单元格、列和行扫描上限、哈希不匹配和损坏的 XLS。

正式任务 `temporal-native-9bae9032a711518da7c58d88c284a396c1633c1ba6465782d97d86600606d48f` 以 `COMPLETED` 结束。通过正式 API 回读并核验了 Markdown 和 JSON 的字节哈希。独立对账确认两个交付物中对应两份文件的金额指标和原件哈希与 Worker 的 Python 输出一致。Runtime 通用业务校验字段为 `INCONCLUSIVE`。

| 已回读产物 | SHA-256 |
| --- | --- |
| Markdown 报告 | `714c0591dcef770a2de404bdf5d2107caf7733f36d786dd25a1f0029ada33f88` |
| 结构化结果 | `130e7ce7eab7200e894f658ae6cce07ff6f4ec71b2f99e8c969bfefd5df10261` |

首轮实际调用供应商 54 次，包含模型重复编写独立复算及交付检查脚本。Skill 修订版 `1.0.1` 明确指示复用已验证的统计 JSON，并按 Native 工作区清单中可用的路径、SHA-256、对象版本引用原件。修订版复测复用两份已授权附件，并使用精简的分析指令。

## 修订版正式复测

请求 `excel-flow-35b96e97e4194874887fbb8b4c615f59`，任务 `temporal-native-de3a3041e87d99689247c7605c828297676c81c00d760359b779ec372856e053`。任务 `COMPLETED`，Worker `70d78af8-5855-45f7-b1d8-d426b8d87560` 记录 `STOPPED / RUNTIME_ACCEPTED`。两个原生调用 `1c3604e0-d5d6-4bf7-b408-0ba40ad56736` 和 `23eba2a9-550f-43d7-947d-44fc63b8466f` 分别执行 XLSX 和 XLS 分析，退出码均为 0。

通过用户资产接口回读报告和结构化结果，核验字节哈希，随后逐项对照了报告、结构化结果、独立样表基准和真实命令回执。两份工作簿的数值、覆盖范围、原件哈希一致。Runtime 通用业务校验为 `INCONCLUSIVE`，独立对账结果为通过。

| 修订版已回读产物 | SHA-256 |
| --- | --- |
| Markdown 报告 | `da44b473aadc629bd0a98e22eabdf94bc3f4b4601ab293a3fe82dd6f9a0c144b` |
| 结构化结果 | `c13436b2fb4f5b624f987d75cbc1fa3fd6f0a235464f6c1989f8a31a19921e50` |

修订版正式任务耗时 123.22 秒，10 次供应商派发均由 `qwen3.8-omni-flash` 返回 HTTP 200。首轮正式任务耗时 823.24 秒。两轮的分析指令和 Skill 版本均有调整，耗时和请求次数仅作本次部署观测。

首轮部署及场景证据目录为 `/mnt/disk01/source-restore-82064d396/g001-ab84fa8ca-excel`，修订版证据目录为同级 `g001-4a7a5aaf1-excel`。首轮统计核验和交付核验记录为 `profiles-verified.json` 与 `delivery-verified.json`，构建和切换日志为 `build.log` 与 `deploy.log`。
