# 18100 报告输出模式部署验收

验收日期为 2026-12-09（北京时间）。生产运行源码提交为 `67afff24953a1f21d5f90c54875be58512868c04`。该提交包含报告模式改造、双引擎代码及当前生产的开放页面和证据交付补丁。18100 的 `/version.json` 返回 `reportOutputCommit=67afff249`、`serverBuilt=true`。

在 192.168.195.221 上校验 Git 源码归档、构建 Web 前端、以 JDK 17 和 Maven 编译打包 API，并构建 Broker、Executor 和 Worker 镜像。构建代理为 `http://192.168.195.225:18118`。代理拒绝 Git 拉取后，通过 SSH 上传已推送提交的源码归档并在服务器校验 SHA-256。前端复用服务器的锁定构建依赖，并从锁文件安装新增的 KaTeX 依赖。生产切换前确认两套专用 Docker daemon 无执行中的 Worker，留存原 API、Broker、Executor、Worker 配置和网关回滚基线。

| 镜像 | 运行摘要 |
| --- | --- |
| API | `sha256:3bafa41506ff274fd2b3f3768b6e97e2dc7747997fff6b4a6c6bccf8c58c1828` |
| Cline Broker | `sha256:4633e23a3c4d2cc0259ced4a3056e61add266e47ce8eb8cd90605f281478a870` |
| OpenCode Broker | `sha256:ca788e0a38438db4f12b27e36db340493b9e7aa26e408f97e95fb035bab6fff7` |
| Executor | `sha256:76bee6610b54971c6e98f7b2decab20b309866674f9b9bfeec803663519e8a83` |
| Cline Worker | `sha256:0c4f3f752b12ebc127a8022b0e2bb730db4512a2c4a82bb9ddec3ecd11fcb641` |
| OpenCode Worker | `sha256:c140772bb27803be6b7a737aa785223968f94e1f7efada31c75594c6095092a0` |

部署回执、构建日志及回滚文件存放在服务器 `/mnt/disk01/report-output-release-67afff249/`。回滚入口为 `python3 /mnt/disk01/report-output-release-67afff249/rollout.py rollback`，执行时检查运行中的 Worker。切换后核对网关与直连 API 响应一致、两套执行器资源限制就绪、MCP 管理页 HTTP 200。本次没有执行回滚。

## 生产联机验证

使用已经发布的两类 Agent 模型分析一份四行合成 CSV。各轮均实际执行模型调用和数据计算。归档报告的记录数、总和和均值分别为 4、42 和 10.5。请求和 Token 从任务监控取值，时长以任务开始和结束时间为准。

| Agent 和模型 | 输出模式 | 请求 | Token | 用时 | 结果 |
| --- | --- | ---: | ---: | ---: | --- |
| Cline · qwen3.7-plus | Markdown + PNG | 6 | 36,815 | 80.6 秒 | 中文 PNG 在浏览器正文中展示，报告可重新打开并下载 ZIP |
| OpenCode · qwen3.8-27b | Markdown + PNG | 18 | 209,283 | 140.4 秒 | PNG 内嵌、放大、全屏和历史重开通过 |
| Cline · qwen3.7-plus | HTML + PNG | 7 | 55,241 | 118.3 秒 | 已授权的隔离预览加载静态 PNG |
| OpenCode · qwen3.8-27b | HTML + JS | 14 | 358,622 | 383.9 秒 | 隔离预览中的按钮实际切换原始行显示 |
| Cline · qwen3.8-omni-flash | Markdown + PNG | 38 | 531,458 | 超过 450 秒 | 验收脚本通过产品入口取消任务，未交付报告 |

Cline 首次使用当前默认模型时，对原始 CSV 多次检查分析 SDK 和 Python 环境。复测换用已发布的 `qwen3.7-plus` 并在问题中明确直接读取 CSV。此次保留生产的已有默认模型选择，表中观察值用于验收记录。相同模型、相同执行条件的多轮对照仍待单独执行。

Chrome 会话输入区实际核对了 Markdown + PNG 默认值及三种切换选项。通过该输入区提交了普通算术问答，真实 `/api/v1/agent/tasks` 请求携带 `MARKDOWN_PNG`，回答为纯文本 `43`。校验两份 Markdown ZIP 的目录，报告正文和 PNG 字节与授权接口读取的内容一致。匿名读取图片返回 401，通过错误任务读取返回 403，匹配任务读取返回 200，非法模式返回 400。

Linux 定向测试通过 Node 25 项和 Java 24 项。实际报告、截图、ZIP 和验证记录保存在开发工作区 `target/report-output-18100/`。生产样本覆盖上传 CSV 与普通问答。真实 MCP 数据分析、多文件与连续追问、跨 Worker 恢复、Markdown 图文 PDF/Word 导出未纳入本次生产联机测试。
