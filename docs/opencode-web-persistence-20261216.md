# 订单看板的刷新恢复与工程导出对照

2026-12-16 在 Windows 原生 OpenCode 2.5.1 和 221 的 18100 联调环境使用 qwen3.8-27b。平台基线 Worker 为 align-reuse1216a，更新为 align-web1216g。工程下载使用 chatchat-api:card-web1216i。未执行生产发布。

## 固定输入

任务文本 SHA-256 为 5b88bfcd502f98d0f1b82f1fe6ec1e5dd9d9cde66079e01f6e932db08c2ea7c0。以下按 UTF-8 编码，不带尾部换行。

> 请实现离线订单分析看板，只交付 output/index.html，内联 CSS 和原生 JS，禁止外部依赖。页面使用中文，桌面和手机均无水平溢出，含卡片、订单表和柱状图。订单明细（编号、区域、单价、数量）：A01 东区 12.35 3；A02 西区 8.20 4；A03 东区 20.00 1；A04 西区 0.10 3。使用分计算避免误差。区域下拉 select#region 的 value 为 all/east/west，默认 all；最低订单金额 input#min 默认 0，按订单单价乘数量 >= 最低金额筛选。两个控件变化时立即联动，localStorage 保存条件，刷新后恢复。按钮 button#reset 恢复默认并清除筛选记忆。表 tbody#rows 仅显示匹配行，#count 仅显示匹配数，#total 仅显示合计（格式 ¥0.00）。svg#bars 内恰有两个 rect，按东、西顺序，data-value 为筛选后的区域金额（元），高度与金额成正比，零值高度为 0。无结果显示 #empty 文本“暂无订单”。如有浏览器工具请实际检查筛选、刷新恢复和重置。

## 实测成本

|样本|步骤或模型请求|工具调用|输入 Token 含缓存|耗时秒|
|---|---:|---:|---:|---:|
|Windows ses_d82efe68effe189CqJ6V7y2hp0|5|4|37,053|142.26|
|Windows ses_d82e7c269ffek3VzWe8JMdFkcA|5|4|34,541|138.12|
|平台基线 41ac3c4a|36|38|1,241,298|772.76|
|平台更新 435e092b|11|10|243,447|429.05|

Windows 使用 opencode.exe run --standalone --archived，统计 step_finish 记录和 CLI 墙钟时间。只配置读写和检索工具，未接入浏览器。平台使用 /coding/tasks 的 SOURCE 交付，900 秒预算，含原生工具、浏览器、Shell、Python 和交付流程。平台计时从首次模型请求至末次完成，含并发请求和工具等待。使用全部供应商回执。两端模型标识一致，入口、原生系统提示、权限、推理控制和计时边界有差异。

两次平台任务均请求 4096 输出上限。基线有一轮供应商记录输出 20,032 Token，其中推理 18,990，非推理 1,042。基线和更新的历史推理峰值分别为 96,313 和 60,099 字符。Windows 两次首步均记录 4096 推理 Token。不能将请求上限当作实际总输出或假定思考关闭。平台更新相对基线的单样本输入降幅约 80.4%，仍约为 Windows 两次平均输入的 6.8 倍。每版平台仅一次，不足以推断稳定收益或因果关系。

## 行为与验收

基线 10 次浏览器调用中 6 次报错。两次独立调用始终使用全新会话。模型尝试通过额外脚本和页面副本模拟刷新。更新后可在一次调用中用 fill、reload、value 验证保存和恢复。刷新等待 Chromium 加载新文档，未开放自由执行表达式或外部网络。全零柱状图也能核对，表单拒绝非法选项时返回错误。更新任务共 5 次浏览器调用，前 3 次分别遇到选项点击、方向键未改变选中项、预期金额错误。模型改用 fill 和正确的过滤条件，事件 75 同一次调用中完成两次刷新、四次表单值核对，事件 82 再次通过。

独立验收从工程 ZIP 中取得 index.html。两个平台任务均用监控接口 current 作为 expected 下载，文件摘要与原资产一致，过期版本请求均返回 409。历史工作脚本 work/cleanup.py 保留为证据，不进入工程包。封存时末尾附加的执行器停止回执不占用工程文件索引。

- 基线 temporal-native-41ac3c4a6c1ac13e1b4d553f10303820485b657ca56c88cfda22425b9990386e
- 更新 temporal-native-435e092be741984fbd42823bfb12d1a93f53a86f03bc787a1762a354487fcf47

复测命令使用两个独立工程目录。每种视口均由断网 Chromium 检查，场景定义不提供给生成任务。可打开新建目录的 index.html 并排查看最后一步截图。

```sh
python3 scripts/compare-opencode-web-projects.py desktop updated --image runtime-os-opencode:align-web1216g --scenario scripts/opencode-orders-persistence.json --screenshots review
```

两份 Windows 工程、平台基线和平台更新共四份独立页面，各通过桌面、平板、手机三种视口的 26 步检查，合计 312 步。检查包含合计金额、筛选、空结果、柱高、刷新恢复及键盘重置。另复测旧版订单键盘流程 78 步、跨页计价流程 42 步。Worker 定向测试 29 项和工程归档测试 4 项通过。测试覆盖 Chromium 的模拟视口，未覆盖实体设备和其他浏览器。
