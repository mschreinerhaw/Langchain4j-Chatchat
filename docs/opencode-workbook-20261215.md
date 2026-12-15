# OpenCode 多表工作簿对照记录

2026-12-15，Windows 原生 CLI 与 221 的 18100 实例均使用 OpenCode 2.5.1，模型标识为 qwen3.8-27b。平台基线为 API 3a78967e3、Worker 3e400412e，更新为 95aab6831。每组运行一次，仅用于定位问题。

| 指标 | Windows 原生 | 平台基线 | 平台更新后 |
|---|---:|---:|---:|
| 核对通过的数值 | 15/15 | 15/15 | 15/15 |
| 原生步骤或平台模型请求 | 8 | 17 | 12 |
| 工具调用 | 8 | 16 | 12 |
| Python 执行 / 非零退出 | 3 / 1 | 6 / 2 | 4 / 1 |
| 累计输入 Token（含缓存） | 30,652 | 237,659 | 127,157 |
| 输出 Token（各端原始口径） | 1,248 | 2,948 | 2,031 |
| 推理 Token | 391 | 未上报 | 未上报 |
| 首次模型请求开始至最后请求结束（秒） | 未采集 | 74.19 | 53.10 |
| 系统消息字符 / 工具定义字符 | 未采集 | 11,582 / 10,777 | 9,980 / 10,228 |
| 原件的附加传输行文件大小（字节） | 无 | 1,875,556 | 139 |

Windows 使用 opencode.exe run --standalone --archived，启用受限文件工具和隔离 Docker Python MCP，CLI 进程耗时 30.79 秒，包含启动开销。未测试桌面 GUI。原生输入为 input、cache.read、cache.write 之和，平台 inputTokens 已含缓存。平台只统计分析任务，排除前置路由，时间跨越工具执行。两端请求关闭思考，Windows 仍报告推理用量。供应商入口、执行权限、提示词和回执口径有差异，无法据此归因到引擎本身，也不能把输入降幅当成费用降幅。

平台基线出现重复重建原件。更新后从 attachments[].path 直接读取，附加文件只包含元数据，原件仍为 1,406,021 字节。剩余一次 Python 失败因只读工作表无预存尺寸，模型自行恢复。此次聚合由模型写 Python 完成。独立测量内置 profile_excel.py 时，用同一镜像依次执行 --all-sheets 和五次 --sheet，再反向执行。共用一次校验和打开后分别耗时 7.39、7.33 秒，逐表耗时 17.50、17.13 秒。五表各字段统计一致。此数据不计入任务提速。

## 复测

使用安装 openpyxl 的 Python 生成一次样本，将同一个 ledger.xlsx 和 question.txt 分发给两端。不要分别生成，XLSX 的时间戳会改变哈希。工作簿包含四张季度表共 50,042 条明细和一张说明页。仅计 paid，全年 44,483 行，销售额 53,915,019，利润 43,238,996。

```sh
python scripts/benchmark-opencode-workbook.py sample --generate
# 将原生 --format json 输出保存为 native.log
# 将监控分析任务详情保存为 before.json、after.json，分别配同名 .md 最终回答
python scripts/benchmark-opencode-workbook.py sample --native native.log --runtime before.json after.json
```

比较脚本校验中文 Markdown 表格的季度、合计及三列整数，打印工作簿和问题摘要、原生步骤和平台回执统计。需另行核对两端实际投递文件、模型和运行配置。请勿提交原始会话日志。

- 文件 SHA-256 `6f7affe1bfc8227b83ca5180a64839007531c3d80cde59e6e28ced5d87d002fc`
- 问题 SHA-256 `e4d91ed59c8ab0555977e670e1675102d510e96d855b219b38b6be5d6b69c82b`
- Windows 会话 `ses_d869ec981ffeUkN3JaY2moZAF2`
- 平台基线 `a7e284fc-7105-49e6-8f51-77b3499742dd`
- 平台更新后 `d6f2740e-0a4e-4712-8e15-6aec954264d8`
