# Windows 客户端审查与实现记录

审查基线为 `origin/main` 的 `516e7607f`。客户端分支为 `feature/windows-business-workspace`。独立候选服务使用本机 HTTPS 和独立 H2 数据目录。

## 技术选择

Tauri 2 和 .NET WebView2 都可复用 Vue 构建物，通常可借用系统 WebView2 降低重复安装和维护成本。Tauri 离线可打包 WebView2 安装器，还需要 Rust、Windows 链接工具及相应构建与更新链路。.NET 需要 SDK 和 WebView2 部署。本机已有 Node、Vite 和 Windows 打包环境，首版采用 Electron，沿用同一套 JavaScript 前端和 API 调用。Electron 包带 Chromium，安装体积和运行时资源高于共享系统 WebView 的预期，后续仍需在客户基线测量长期内存及启动时间。

参考 [Tauri Windows 安装](https://v2.tauri.app/distribute/windows-installer/)、[Tauri 前置工具](https://v2.tauri.app/start/prerequisites/) 和 [Electron 上下文隔离](https://www.electronjs.org/docs/latest/tutorial/context-isolation/)。

## Web 复用和 Java 接口

| 能力 | 现有实现 | 桌面集成 |
| --- | --- | --- |
| 工作空间、导航和权限 | `BusinessWorkspaceView.vue`、`BusinessWorkspaceNavigation.vue`、`AssistantSidebar.vue`；`/api/v1/workspaces`、`/workspaces/{id}/manifest`、`/workspaces/preferences` | 打包原 UI，读取服务端 License、菜单和 RBAC |
| Agent、模型和输入 | `ChatAssistantView.vue`、`PromptComposer.vue`、`services/api.js` 中工作台和 Agent/模型访问 | 沿用实际 Java 业务服务、供应商及角色绑定 |
| 会话、历史和交互 | `ChatMessageList.vue`、`/conversations`、`/conversations/{id}`、`/conversations/user/{id}/summaries`、`/interactions/chat/stream` | 透传现有 HTTPS 会话和流，服务器是历史权威 |
| 任务、解释计划、进度、停止 | `/agent/tasks`、任务详情、`/events/stream`、`/cancel` 和步骤展示 | 共享现有流组件，窗口关闭结束连接，取消仍由用户明确触发 |
| 附件和报告 | `chatUserAssets.js`、`ReportRenderer.vue`、`PythonVisualReport.vue`、`HtmlReportFrame.vue`、用户资产及原生交付接口 | 沿用原有上传、Markdown、PNG、HTML iframe 沙箱和授权产物下载，桌面宿主显示系统保存对话框 |
| 登录和会话 | `/enterprise/auth/options`、`/auth/me`、`/auth/external/logout` | 新增 `POST /enterprise/auth/desktop/challenge` 及 `POST /enterprise/auth/desktop/login`，沿用现有外部身份核验、绑定、Token 及审计 |

API 路径均使用 `/api/v1` 前缀。现有 Web 工作空间是标准 Vue 本地构建物，桌面进程通过 `guodu://desk` 提供本地文件和流式 API 桥接。桌面首屏选择业务工作空间，其余导航、授权及功能仍由服务端清单控制。

## 认证、本地存储与安全

- 当前 Web 本地登录的验证码通过浏览器生成。桌面挑战为服务端生成的 PNG，包含一次性 ID 与 120 秒有效期，并绑定用户名及认证来源。单个 Java 实例保存短期挑战，多个副本部署时挑战和登录需要由同一实例处理。
- AccessKey 交现有外部认证提供商验证。JWT 使用已发布的签名、公钥、签发方、受众、有效期及防重放机制。TICKET 和 SESSION_TOKEN 沿用已配置的中心验证。用户名只核对已绑定账号，无自动开户。平台没有统一给所有 Web API 加正文签名的机制。
- AccessKey 与服务 Token 仅存在请求及进程内存。Vue 收到的是本地会话标记，原 Java Token 由桌面进程添加到预先验证的同一 HTTPS 服务地址。主进程阻止自动跳转，Token 不写入 SQLite 或浏览器持久分区。
- SQLite 路径为应用用户目录下的 `data/client.db`。版本 1 含 `schema_migrations`、`server_profiles` 和 `client_settings`，持久化已选择服务的最近用户名、认证来源和窗口位置。会话、业务文件和本地下载路径无需长期缓存。不同服务的记录按规范化 HTTPS 地址分开。
- Chromium 启用 sandbox 和 context isolation。登录页的顶层预加载脚本才有认证 IPC。工作空间的服务代理拒绝子框架和导航型 API 请求。HTML 报告沿用 Web 的 `sandbox=allow-scripts` 和独立来源限制。本期下载保留服务端交付文件，桌面端没有 ZIP 解包器。
- 会话失效回到登录窗口。AccessKey 安全记忆和自动续期尚未实现，本期需重新登录。当前 Java 侧没有适用于所有认证来源的 refresh token；短效或一次性 AccessKey 不能直接重复兑换。

## 当前验收覆盖

- Windows 11 x64 实测安装、启动、覆盖安装、卸载和保留用户配置。安装包约 119.7 MiB。登录后空闲时一次采样，5 个桌面进程工作集合计约 545 MiB，含可共享的内存页。
- 真实 HTTPS Java 候选完成服务器连接、签名 AccessKey 兑换、服务端验证码、用户信息读取、退出及配置回读。正确验证码配错误 AccessKey，以及错误验证码均被真实服务拒绝。未信任候选证书时连接被拒绝。
- 安装后的桌面壳用真实 Java API 创建并读取会话 `e17e7f08-5e90-4ab7-b7c1-020ec685ea58`。已检查 SQLite 实际文件中无 JWT、Bearer 或桌面会话标记。Chromium 沙箱测试中报表 iframe 的来源为 `null`，访问不到桌面 IPC 或 Node 宿主对象。
- 本地 Java 源码构建成功。3 项桌面检查及 151 项复用 Web 回归通过。
- 候选环境缺少可用的 MCP License 实例及业务数据、模型和 OpenCode 路由。服务端按授权机制拒绝进入业务工作空间。完整业务流、真实报告交付、多用户并发、60 分钟收尾和业务工作空间视觉对比仍待有授权的候选环境完成。当前验收没有跳过服务端授权。
- 安装包包含离线依赖。独立隔离网络、Windows 10、跨版本升级矩阵及生产签名需继续验收。

候选安装包 SHA-256 为 `ac9fddb4d077994b637516ba08d5a620c335285540571e2f324fd0c064bcf531`。
