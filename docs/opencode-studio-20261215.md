# OpenCode 与 Python Studio 联调记录

2026 年 12 月 15 日，221 的 18100 实例。API 镜像为 chatchat-api:card-biz1215d，Worker 为 runtime-os-opencode:align-biz1215a。仅供联调，未通过生产验收。

## 接入方式

1. 在 Python Studio 的已发布环境测试和发布程序。通过 Python 分析父工具创建受控模板服务，选择可访问的用户或角色及程序，启动服务。
2. 在工具智能体中绑定该服务并发布 Agent。角色或用户仍需拥有 Agent、MCP 工具、模板及执行权限。新任务按当前发布版本生成目录。新增模板无需改 Worker 代码。历史任务不会自动扩大授权范围。
3. OpenCode 通过任务的 MCP 连接使用 python_programs。search 支持 query 和 offset，describe 返回输入定义，source 返回至多 6000 个字符并支持 offset，run 接收 id 和 parameters。源码只向程序所有者开放。任务内相同程序和参数使用同一执行记录。执行回执缺失时不自动重跑。结果超过 12000 个字符会标注截断。
4. 在协作 Agent 中选择已发布对象并重新发布主 Agent。Java 在会话启动时验证主、子 Agent 和版本，Worker 生成以 business- 开头的 OpenCode 子代理。子代理依据委派问题和发布指令回答，不能调用父任务的数据工具。配置最多 12 个。已运行的子会话不会因目录变化自动替换指令。
5. 纯附件上下文、专用规划、工作区审核及固定程序执行沿用原有范围。权限变更、撤回或发布版本不匹配时，不允许在原任务中继续调用变更的程序。

## 实查结果

- Qwen3.8-27B 任务 temporal-native-da8460caa0185326acff2cfb563add156a9ae7aaba66a7a1d15d63a45a7c419f 完成文本回合，但程序未完成执行。已定位到 Studio 保留 READY 而 MCP 环境为 DISABLED，原镜像缺失。修正后未知环境不再显示就绪，运行目录排除不可用程序。
- Qwen3.8-27B 任务 temporal-native-a1cac5e24d54f7672ec1b8dcdf0a19623afb17eb82676d98b56018debb3ea82f 的事件 11、15、16、17 记录目录读取、原生委派、子会话创建及调用完成。交付状态 COMPLETED。测试 Agent 已撤回，临时授权规则已清除。
- 首次撤回测试暴露通用任务入口接受历史发布记录的问题。增加当前市场状态校验后，重新提交返回 HTTP 403。最终版本再次验证为 403。
- docs/studio-sql-python-e2e/produced-tpcds-reconcile.py 的 SHA-256 与发布快照一致。使用同目录 fresh-jdbc.json 中 1999 年的年度记录和月度记录，在 221 的断网 Python 3.11.18 容器独立复算，年度净支付 136947.06，月度合计 136714.55，差额 232.51，缺少 3 月。以上为历史 JDBC 数据复算，未实时查询业务数据库。
- Java 10 项、Agent 管理界面 15 项通过。OpenCode 相关 Node 测试 Windows 通过 46 项，唯一跳过的 Linux SQLite WAL 用例在服务器通过。Windows CLI 和平台 OpenCode 均为 2.5.1，本轮未做相同业务任务的桌面模型耗时对比。

## 剩余验收

在取得环境变更授权后，为对账程序配置经过验证的断网环境，重新测试、同步并校验程序及授权。用专用 Agent 复测 MCP 执行，核对两端执行记录、差额与月份，验证运行中撤权及非所有者访问拒绝。不得以历史执行、独立容器复算或文本回合完成代替本次联调成功。生产发布前还需完整回归及权限矩阵。
