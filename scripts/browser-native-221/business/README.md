# 业务系统接入候选版本

该目录提供 Linux 预览侧车、只读策略及验收任务桥。PC 管理页面与 REST 管理入口由 chatchat-mcp-server 发布。生产开关默认关闭。

## 配置与启动

1. 在目标 MCP PostgreSQL 库使用应用表所有者执行上一级 migrate.sql。脚本新增资产、模板、审计表，可重复执行。回滚时停用工具和开关，保留表及密钥供恢复。
2. Java 的 browser.key-file 指向仅服务账号可读的 32 字节随机密钥。账号和密码一并使用 AES-GCM 加密，资产 ID 作为附加认证数据。密钥放在只读挂载且独立备份。未实现自动轮换。browser.socket 指向侧车 Unix 套接字。仅独立验收环境可启用 browser.admin-test，普通 Worker 禁止拿到服务账号或管理令牌。
3. 使用本目录锁文件在构建环境运行 npm ci --ignore-scripts --no-audit --no-fund，Playwright 和微软 MCP 依赖使用上一级锁文件。运行环境需要 Linux Chromium、Node 22 以上。221 复用已有 Linux 基础镜像，通过只读挂载交付源码及 graphql 依赖。
4. 为每个获准源独立部署。配置 BROWSER_ORIGIN 为准确 HTTPS 源，BROWSER_SPKI 为审核过的服务公钥 SHA-256 的 Base64。网络侧以专用非特权账号执行 python3 tunnel.py /run/biz/upstream.sock 目标IP 目标端口，参数仅由部署人员配置。使用相同 UID 在独立容器运行 node server.cjs，共享专属 0700 目录 /run/biz，Java 侧只读挂载。容器禁止外网、只读根、临时 /tmp、禁提权、丢弃全部能力，221 使用 UID 10001、2 CPU、2 GiB、480 PID、320 MiB 临时目录。必须保留禁网约束，浏览器本身禁用了内部 sandbox。单实例只支持一个源。异源和重定向均拒绝，证书更换需重新确认公钥。
5. 管理员在业务系统 Tab 新建资产。登录方式 PASSWORD 或 NONE，验证码 NONE、IMAGE 或 SMS。policy 为 JSON 对象。username、password、submit 是 CSS 定位器。image、code 用于人工验证码。static 是经审核的静态目录数组，read 是含查询串的精确 GET 路径列表。graphql 为精确 GraphQL 路径，query 为允许查询的布尔值，loginHash 为审核过的登录 mutation 文本 SHA-256。其他 POST 登录只能用专用的 loginPost 路径。不得将通用数据接口配置成登录地址。业务写请求及混合 GraphQL 操作默认拒绝。仍需系统所有者审核 GET 与 query 的真实语义，优先配置上游只读账号。
6. 在执行模板中创建业务系统父模板，指定租户、资产、说明与经验。维护授权时同时约束模板及 business_browser_execute 资产执行范围。运行时 business_system_template_query 提供目录，调用前重新核验调用者和资产。应用现有的授权快照同步和 Agent 资源分配仍是完整运行前提。
7. OpenCode 的本地 business-worker.cjs 需要由受信任的启动器提供 /io/business.sock，单任务独占。RUNTIME_BUSINESS_BROWSER=1 和原有 OCI 分析权限同时满足才启用。任务桥向受信任 Java 端传递动作，不得从模型输入解析用户、模板或目标地址。任务 input 以只读方式挂载，下载原件和编辑器选区用 origin 区分。禁止将服务端 browser.sock 挂入模型容器。RUNTIME_BROWSER_DESKTOP_ONLY=1 限定离线桌面，RUNTIME_BROWSER_DIAGNOSTICS=1 开诊断，RUNTIME_BROWSER_CODEGEN=1 增加可选测试。
8. task_bridge.py 为隔离验收适配器，需要调用方传入已绑定授权的 invoke 回调。正式 Java 任务调度器自动挂载、人工验证码待办、跨任务经验审核和下载归档尚未完整接线。验证码只提供 HUMAN_REQUIRED 及同一管理测试会话的 captcha、answer 接口，不得将验证码、图片或凭据交给模型。

## 对话中使用

管理员先登记 HTTPS 系统、登录选择器、静态资源与只读接口，发布业务模板并给用户和 Agent 授权。用户在 PC 智能对话选择已绑定的 Agent，例如请它“打开已授权系统，告诉我当前页面有哪些入口，遇到多个选择先问我”。无需在对话中输入密码。

- 首次访问显示系统名和模板名。选“允许本次任务”或“拒绝”，再提交。授权仅限当前用户、任务和模板版本。读取模板操作说明不会打开网站。
- 用户可以停止本轮，新的任务会重新请求授权。停止任务不会撤销已完成的查询，空闲浏览器由侧车回收。
- 卡片按浏览器操作更新，显示最近观察到的标题、最多 10 个导航或控件名称和最近 6 次操作。标题和标签可能因过滤、页面结构或加载时机而缺失。卡片不会展示输入框、地址、原始快照或文件正文。页面内容应视为外部信息。
- 验证码或登录失败时先检查站点登录配置。不要把验证码、账户或密码作为普通聊天消息发给模型。

## 多系统隔离部署

保留现有单系统配置时，侧车继续校验 BROWSER_ORIGIN。部署多个站点时，每个 HTTPS 来源使用一个独立侧车、独立转发通道和独立套接字目录。只将对应目录挂载为该侧车的 /run/biz。MCP 服务挂载所有目录的共同父目录，侧车之间不可共用可写目录。

例如 MCP 的 BROWSER_SOCKET 为 /run/biz/browser.sock，BROWSER_ROUTES 为 `https://one.example=one,https://two.example:8443=two`。MCP 将分别使用 /run/biz/one/browser.sock 和 /run/biz/two/browser.sock。左侧为小写域名的精确来源，省略默认 443 端口，不含路径。右侧为唯一目录名。启用路由后请列全站点，未匹配的站点会被拒绝。每个侧车的 BROWSER_ORIGIN、证书和上游仍需匹配本站点。改变路由后重启 MCP，并分别验证拒绝和允许分支。

## 边界

启动前运行 node test-policy.cjs。代码仅支持桌面会话。动作提示和回放 ID 有进程边界。原生代码片段只供参考，禁止执行。每次打开建立独立 Chromium 进程，闲置三分钟后回收，最多四个会话。临时文件最多五份、每份四百万字节。上传、任意 JS、任意导航、原始网络正文均未向模型开放。大文件、跨域单点登录、复杂验证码需独立验证。
