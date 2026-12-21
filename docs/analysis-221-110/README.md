# 221 部分实验记录

用户要求停止全量对照并清理隔离实例，后续长任务由用户验证。原计划 36 次首问和 12 次续问，实际跑完 26 次首问和 10 次续问，另有两次在调用模型前失败的启动记录。停排时第 36 项已提交，清理前已结束。保留脱敏记录，隔离实例和原始数据已按要求删除。

## 版本与边界

现场 A 为 sdk109-dev，见 A.sha。实验代码 4b4c6d2dc，基于 499fa926f。未核实生产当前提交。A 已包含四个 Excel 工具。B 增加 runtime_python_analysis_catalog、profile、discover、explore、query（后四项也带相同前缀）。C 再增加四份 Skills 方法说明。D 再开启已验证 Parquet 快照的延迟扫描和同进程 Excel 派生表复用。聚合 SQL 仍经 DuckDB。合并单元格会回退到原件，本次模拟工作簿含合并标题，不据此推断跨轮缓存收益。工程基准见 *.bench。

36 次真实任务共 564 个有用量回执的模型请求，7,101,833 Token。观察到 catalog、profile、explore 的自主调用，未观察到 discover、query 的自主调用。工具完成事件不能证明获得了有效数据。每条记录按隔离库单并发任务时间窗关联，包括路由回合。runId 使用平台任务 ID。平台 SUCCESS 仅表示终态。最后两项未完成下载验收，相关字段留空。已检查的 34 项按授权下载 JSON、离线 Chromium 可见表格及绘图元素做有限检查，11 项同时通过。未覆盖所有图表语义、CSS 绘图和交互。Excel 续问多次返回明细，部分首问把金额合计写成计数，另有 HTML 依赖外部脚本。禁止用本记录宣称性能收益或生产验收通过。

实验基线回归运行于 221，补齐测试注入和中文字体后 62 + 7 项 Node、39 项 Java 通过。以实验基线运行的总门禁仍返回 1，真实场景证据不全。补丁 b8407b8ad 单独验证，两种开关配置分别 75 项 Python 和 20 项 Node 通过。

## 18100 验证环境

用户调整范围后部署 sdk111-dev，Worker 镜像 sha256:47b0229677e9878e8b0616c38228370f0fca759b24edee810c5a4e5cbcfda437。实验镜像构建参数 ANALYSIS_TOOLS、OPTIMIZED_SKILLS、LAZY_SCAN、EXCEL_REUSE 均为 1。Broker 只读挂载四份 Skills。关闭可恢复 sdk111/original 备份配置并在空闲时重建 broker、executor。Java 业务代码、原生 write 和 4096 输出上限未改。已验证新镜像授权及无授权工具清单、直调、服务状态和 18100 HTTPS 入口。未在 18100 发起长任务。
