# Docker 复验声明核对

正式任务 `3e0c8460-0978-3721-8ef4-e89c8e600498` 的业务响应为 `PARTIAL_SUCCESS`。原报告包 SHA-256 为 `0be501151d1ebb103a5c7e2ace38316ecf2e51e86c9eb8383a5280429b046251`。本次逐条复核使用该任务的原始冻结快照。8 条声明得到支持，2 条声明因归属错误标记为未验证。本次复核保留原报告及其业务终态。

## 核对结果

| 声明 | 原报告要点 | 状态 | 对应原始证据 |
| --- | --- | --- | --- |
| C2 | Docker 版本 27.3.1 | 已核对 | `source-4` 第 55 行 `Server Version: 27.3.1` |
| C3 | Docker 运行自 2026-03-18 16:54:24 CST | 未验证，服务归属错误 | `source-1` 第 27–29 行将 16:54:24 归属 `containerd.service`。第 5–7 行记录 `docker.service` 于 09:04:09 CST 启动 |
| C4 | Docker 守护进程内存 92.4M | 未验证，服务归属错误 | `source-1` 第 27–33 行记录 `containerd.service` 内存 92.4M。第 5–12 行记录 `docker.service` 内存 1.2G |
| C5 | 存储驱动 overlay2 | 已核对 | `source-4` 第 56 行 `Storage Driver: overlay2` |
| C6 | 容器总数 11 | 已核对 | `source-4` 第 53 行 `Containers: 11`，与 `source-5` 第 3–13 行的 11 条记录一致 |
| C7 | 4 个运行中的容器及其名称 | 已核对 | `source-5` 第 3、4、5、7 行。与原报告的 4 个容器名称一致 |
| C8 | 7 个已停止的容器及其名称 | 已核对 | `source-5` 第 6、8–13 行。与原报告的 7 个容器名称一致 |
| C9 | 镜像 15.16GB，可回收 9.376GB | 已核对 | `source-4` 第 61 行 `Images` |
| C10 | 容器占用 4.723GB，可回收 2.342GB | 已核对 | `source-4` 第 62 行 `Containers` |
| C11 | 数据卷占用 25.47GB，可回收 25.41GB | 已核对 | `source-4` 第 63 行 `Local Volumes` |

## 快照标识

以任务中的 `data-supply-manifest.json` 为准，对 8 个 `DELIVERED_SNAPSHOT` 原始文件重新计算 SHA-256，全部匹配。表中的行号从 1 开始，指对应 JSONL 第一条记录的 `content` 字段解码后的文本行。

| 快照 | 授权数据引用 | SHA-256 |
| --- | --- | --- |
| `source-1.jsonl` | `CHECK_CONTAINER_RUNTIME_OVERVIEW#template-binding-1-binding-1#stdout` | `75884fce08b074438846f97de819993fb782b7150b2d731ef01446b6e729ed25` |
| `source-4.jsonl` | `CHECK_DOCKER_OVERVIEW#template-binding-4-binding-4#stdout` | `3805a08bde04b9c21f329e1ab1bbfd6fdb1034580e2df3271626c35b3246cf9c` |
| `source-5.jsonl` | `CHECK_DOCKER_PS_ALL#template-binding-5-binding-5#stdout` | `8edd81218b69e242dc538e8226b3313376413925be2fb3bf2e5c3adb16cef00f` |


## 新版正式复验

候选 `7a75dccec` 的正式任务 `1bb4c545-c37c-3001-aac2-f7b03438d6d7` 完成授权资产查询、模板查询、参数提案及真实只读采集。Native 封存 HTML、JSON 和三张 SVG。业务终态为 `PARTIAL_SUCCESS`。以授权接口下载的报告包 SHA-256 为 `4878e5cefdcb5915deda4964da4e1c2c366887b9b0c8edacda93bb1c61219099`。

重新哈希的 8 个输入快照均与清单匹配。报告的单独来源行没有伪造快照地址，但原审计将这类行计为通过，并漏掉短数字行。报告写了容器总数 0。当前任务 `source-4.jsonl` 的 `content` 第 53 行为 `Containers: 11`，快照 SHA-256 为 `c4a54022ba97d8a504e9db3dc2ab1dfe974821b36f799589885ad7ad30eef051`。独立容器清单 `source-5.jsonl` 有 11 行容器记录，快照 SHA-256 为 `b51b660161cb09053f7f7f6367b71a8fa1cc66ec9d2b889035d0494547e2c13e`。

用最新的封存前审计重放本次已下载的 RESULT 与真实快照，结果为 `REPORT_EVIDENCE_UNVERIFIED`。10 条高风险声明缺少核验，未知引用数为 0。该结果属于离线复核。原任务状态和原始制品保持历史交付记录。HTML、CSV 和图表内容一致性暂未通过强制验收。
