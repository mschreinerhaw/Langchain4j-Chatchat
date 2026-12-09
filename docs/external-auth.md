# 第三方认证代码审查与设计

## 入口及复用范围

| 环节 | 现有实现及改造边界 |
|---|---|
| 密码登录 | 主应用的 LoginView 调用 /api/v1/enterprise/auth/login。EnterpriseAdminController 调用 EnterpriseAdminService.login，验证密码及用户、租户的生效状态。密码仍由 PasswordHashCodec 校验。 |
| 会话及上下文 | 本地登录使用进程内 Bearer token，重启失效，无独立刷新接口。ApiAuthenticationFilter 解析会话并写入本地用户 ID、用户名、租户及用户视图。Agent API Token 和嵌入凭证分别有自己的用途。 |
| 权限及菜单 | EnterpriseAdminService 基于 SysUser、SysRole、SysPermission、SysMenu 及关联表生成用户视图和菜单。ApiPermissionAuthorizationFilter 使用已启用的 API 权限规则。ObjectAccessInterceptor 进一步核验资源归属。 |
| 前端 | App 根据本地会话加载当前用户、菜单及工作空间清单。LoginView 发出 login-success 事件。第三方登录复用这条路径。 |
| 执行及资产 | Java API 将 CURRENT_USER_ID 和租户带入 Runtime OS。CodingInvocationContext 校验运行范围，Cline 回调使用同一范围。Python 与用户空间资产由本地用户上下文约束。Agent、Skill 和 MCP 走 ResourceAuthorizationService 及各自的目录和授予策略。 |
| 数据隔离 | ObjectAccessInterceptor、用户资产接口、会话和报告接口基于本地租户及所有者进行检查。外部身份仅用于登录、映射和审计。 |
| 配置 | 未发现主应用已有通用认证源、发布版本或登录策略。MCP 管理端和许可证中心有独立入口，后者的 Spring Security 过滤链属于独立模块。 |

发布配置写入共享数据库并通过事务切换版本。各实例按请求直接读取，避免依赖进程内缓存通知。本地密码入口保留已有内部服务账号用途。外部会话使用同一 Bearer 解析入口及用户视图，持久化校验依赖实例共享数据库。

## 配置操作

1. 用平台超级管理员打开「权限管理 → 认证管理」。新建认证源，选择本地租户并输入认证源编码。编码和归属租户在创建后固定。
2. 选择会话 Token、JWT、Ticket 或 OIDC，按对应表单配置协议参数。字段路径支持点分隔的 JSON 属性，例如 data.userId。JWT 和 OIDC 的 AI 准入字段必须是已签名的布尔值 true，Ticket 的准入由受信任的后端校验响应确认。
3. 保存草稿后分别测试端点连通性和凭证校验。本地 PEM 签名校验无需网络。JWT 和 Ticket 使用独立签发的一次性样本测试，OIDC 点击「在浏览器中测试草稿」，完成提供方认证后返回管理页查看结果。连通性测试仅表示端点可达或 JWKS 格式可读取。
4. 发布通过验证的草稿，在「权限管理 → 认证管理 → 外部账号映射」选择认证源，按账号、姓名或本地用户 ID 查询本地账号，再配置对接系统返回的稳定用户标识。也可在「用户管理 → 编辑账户 → 外部身份绑定」操作。绑定要求同一租户，保护账号不能绑定。预绑定是默认策略。自动创建会使用随机本地账号及不可知的随机初始密码，角色列表为空。
5. 在登录策略中选择 LOCAL、MIXED 或 EXTERNAL。升级默认 LOCAL。设置默认源及应用内落地路由。EXTERNAL 拒绝普通密码登录，保留既有内部服务账号用于机器调用。第三方不可用时登录失败。
6. 编辑会产生新的草稿版本。测试失败保留生效版本。历史版本可查看和回滚。发布、停用、回滚、修改或解绑身份都会撤销受影响的外部会话。可以在认证管理查看配置及绑定记录，在安全审计查看登录记录。认证管理提供最近 15 分钟的成功、拒绝与认证服务异常统计，服务异常时显示提示。

管理员应急入口采用 `POST /api/v1/enterprise/auth/emergency`，请求体为用户名和密码。默认未启用。通过 `CHATCHAT_AUTH_EMERGENCY_ALLOWED_ADDRESSES` 配置独立管理网络的精确对端地址，使用逗号分隔。仅具备认证管理权限的内置 admin 可使用。在部署边界将该路径限制为管理网直连，避免公共反向代理转发该路径或把公共代理地址加入允许列表。先在隔离环境验证应急入口再切换到 EXTERNAL。

## 认证端点与密钥

通过 CHATCHAT_AUTH_TRUSTED_ENDPOINTS 登记允许访问的认证端点，格式为以逗号分隔的「域名[:端口]=IP」。只使用实际认证系统的 HTTPS 接口和部署网络内已批准的 IP。端点的路径、协议参数、签发方、受众及身份映射由页面发布生效。信任清单是部署网络边界，在 JVM 启动时装载。出站请求使用固定 IP 建立连接，同时以域名验证 TLS 证书。重定向会被拒绝。对于内部 CA，由部署方将 CA 加入 JVM 信任库。

会话 Token 校验也支持 HTTP。HTTP 端点必须显式登记协议，例如 `http://auth.partner.example:8080=192.0.2.30`。使用 IPv4 地址时，端点地址必须等于固定 IP，例如 `http://192.0.2.30:8080=192.0.2.30`。旧的无协议登记继续表示 HTTPS。协议、主机及端口分别匹配，固定 IP 和禁止重定向的限制同时适用于 HTTP。HTTP 会以明文传输会话凭证，应在受控内网使用。Ticket、远程 JWKS 和 OIDC 继续使用 HTTPS。

通过 CHATCHAT_AUTH_CLIENT_SECRET_DIRECTORY 指向只读挂载的密钥目录。管理页录入密钥文件名引用，密钥内容从该目录读取。文件更新后的新请求读取新内容。普通配置、历史记录和审计保存引用或事件。配置中的固定参数和自定义请求头仅用于非敏感值。

## 已实现的协议交换

会话 Token、JWT 和 Ticket 通过 POST /api/v1/enterprise/auth/external 交换凭证。请求体为 JSON，providerCode 选择已发布的认证源，credential 携带一次性凭证。成功响应使用现有 AuthResult，业务请求使用本地 Bearer token。应用主动退出使用 POST /api/v1/enterprise/auth/external/logout。

- **会话 Token** 用于第三方登录后签发并在请求头使用的会话凭证。新建认证源时选择「会话 Token」，配置可信的 HTTPS 验证端点、GET 或 POST、Token 请求头名称与可选前缀、用户标识和 AI 准入字段。可选字段包括会话有效标记、过期时间、签发方和受众。灵动智策每次兑换时都通过配置的请求头向第三方校验，收到可信用户标识及布尔准入结果后才签发本地会话。上游 Token 不持久化，也不会交给业务模块。可重复使用的上游 Token 每次都重新校验。本地会话默认 120 秒，可配置 30–300 秒，并且不会晚于已知的上游过期时间。IBOR 会话在兑换后被撤销时，已签发的本地会话仍按该期限到期。
- **JWT** 使用 RS256、2048–4096 位 RSA 公钥或动态 JWKS。JWT 需要配置专用 typ、iss、aud，以及 iat、exp、jti 和身份、准入字段。凭证最长有效期 300 秒。远程 JWKS 按 kid 匹配已配置端点的签名密钥，令牌中的远程密钥 URL 会被拒绝。参见 [RFC 7519](https://www.rfc-editor.org/rfc/rfc7519.html)、[RFC 7517](https://www.rfc-editor.org/rfc/rfc7517.html) 和 [RFC 8725](https://www.rfc-editor.org/rfc/rfc8725.html)。
- **Ticket** 支持 GET 查询参数及 POST 表单或 JSON，可配置票据参数名、非敏感固定参数、自定义 X-Auth 请求头、HTTP Basic 客户端密钥引用、连接超时及响应字段。校验响应必须包含布尔成功标记、精确匹配的签发方和受众、Unix 秒级过期时间、本地映射身份以及 AI 准入字段。剩余有效期上限 300 秒。优先使用 POST。如果第三方要求 GET，其网关日志须对票据参数脱敏。
- **OIDC** 使用授权码、PKCE S256、nonce 和一次性 state。配置提供方的授权地址、Token 地址、JWKS、客户端 ID、Scope 和可选的密钥引用及 UserInfo。设置 CHATCHAT_AUTH_PUBLIC_ORIGIN 为灵动智策公开 HTTPS 源地址，并在提供方登记精确的 /api/v1/enterprise/auth/oidc/callback/{认证源编码}。回调绑定发起登录的同一浏览器，前端清除回调参数后再兑换。本地会话只在验证签名、issuer、audience、nonce、sub、有效期和签名准入后建立。可用 userinfo.name、userinfo.email 映射补充资料，UserInfo 的 sub 必须与 ID Token 一致。参见 [OIDC Core](https://openid.net/specs/openid-connect-core-1_0.html) 和 [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html)。
- **OIDC 后通道退出** 在提供方配置 /api/v1/enterprise/auth/oidc/logout/{认证源编码}。端点接收标准 logout_token 表单字段，检查签名、时效、退出事件、受众及重放。使用 sid 或 sub 撤销该认证源的会话，其他来源和本地会话继续独立校验。参见 [OIDC Back-Channel Logout](https://openid.net/specs/openid-connect-backchannel-1_0.html)。

外部会话最长一小时，数据库保存本地 token 摘要。每次 API 解析时检查源、绑定、本地用户及租户状态。发布或撤销在共享写库提交后的请求中生效。已开始的业务请求和任务遵循原有生命周期。

## 使用对接系统账号进入灵动智策

对于会话 Token 来源，在认证配置填写对接系统门户的完整 HTTP 或 HTTPS 来源，例如 https://portal.example.com，然后发布。对接门户在用户点击入口时，用 window.open 打开灵动智策实际入口并附上 `externalProvider=认证源编码`。两个页面都需要保留浏览器的 opener 关系，门户应在用户点击前注册 message 监听。

1. 灵动智策登录页向配置的门户来源发送 lingdong:login-ready 消息，携带 providerCode 和一次性 nonce。
2. 门户验证消息来源是灵动智策的准确 origin，且 event.source 是这次打开的窗口。将原有登录流程取得的有效会话 Token 通过 lingdong:session-token 消息回传到该窗口，附上相同的 providerCode 和 nonce，并设置准确的目标 origin。
3. 灵动智策验证发送窗口、来源、认证源及 nonce，再交给服务端通过已配置的 HTTPS 接口校验 Token、取得稳定身份和 AI 准入结果。随后使用绑定的本地账号建立会话，并按本地角色加载权限。此入口在隔离环境使用模拟门户验证，IBOR 生产门户仍需按正式接口接入。

门户和校验接口分别配置协议和地址。门户地址用于浏览器来源校验，后端校验地址受部署信任清单约束。浏览器地址栏只携带认证源编码。OIDC 来源沿用其授权码登录按钮。

## 在第三方门户嵌入 iframe

1. 在会话 Token 认证源中填写门户的完整 HTTP 或 HTTPS Origin，启用 iframe 嵌入并选择导航、侧边栏和退出按钮设置。完成凭证验证并发布草稿，再启用 MIXED 或 EXTERNAL 登录策略。
2. 门户加载 `https://ai.example.com/index.html?externalProvider=partner-demo&embed=iframe`。使用认证源编码替换 `partner-demo`。门户在创建 iframe 前注册消息监听。
3. 初次加载与刷新接收 `lingdong:login-ready`，会话需要续期时接收 `lingdong:refresh-required`。每次都校验平台的准确 Origin、iframe 当前的 `contentWindow`、认证源编码及 nonce 格式。向该窗口回复 `lingdong:session-token`，原样带回本次 nonce 和第三方会话凭证。
4. 平台返回 `lingdong:login-success`、`lingdong:login-error` 或 `lingdong:session-expired`，消息携带认证源编码及本次 nonce。门户退出时，向同一窗口发送 `lingdong:logout`，携带最近一次成功登录的 nonce，等待 `lingdong:logout-success` 后移除 iframe。切换用户需建立新 iframe。

iframe 本地凭证保存在页面内存。刷新后重新握手。正常续期将保留当前工作空间和页面，兑换出的用户或租户发生变化时结束当前会话。门户通过现有登录系统获取凭证，URL 和生命周期回执均无需携带任何 Token。

应用的 iframe 入口响应携带 `Content-Security-Policy: frame-ancestors` 和 `Cache-Control: no-store`。检查所有代理向浏览器透传该策略。普通平台入口保留同源嵌入策略。HTTP 门户可以使用 HTTP 平台入口。HTTPS 门户须加载 HTTPS 平台入口，浏览器会拦截嵌入的 HTTP 页面。平台业务 API 经由 iframe 内的同源请求调用。

可运行的父页面、浏览器脚本和 HTTPS 校验接口示例位于 `chatchat-api/web-app/tests/iframe-portal/`。示例仅用于独立测试环境，身份和准入开关由测试页面控制。部署时将示例与平台部署在不同 Origin，为测试校验端点单独设置可信 IP 和 JVM 信任链。客户接入时由门户自身现有的已登录会话签发凭证。

iframe 配置复用现有已版本化的认证源 JSON。历史配置缺少 `sessionToken.embed` 字段时按未启用处理。此功能无需新增数据库列。回退前可在当前版本发布关闭 iframe 的配置或停用对应认证源，以撤销已签发会话。

## IBOR 对接待确认

IBOR 已确认由其页面完成登录，并在后续请求头发送后端返回的会话 Token。灵动智策从 Token 兑换环节接入，IBOR 的账号及加密密码继续由 IBOR 自身登录接口处理。实际联调需要 IBOR 提供可供服务端验证会话的可信接口，以及稳定用户 ID 和针对灵动智策的 AI 准入结果。真实请求头和响应字段、IBOR 门户对上述交接约定的接入以及失效通知待确认。

本次使用模拟会话校验契约。夹具将不透明 Token 放在 X-Session-Token 请求头，成功响应示例为 {"active":true,"identity":{"id":"fixture-user"},"aiAccess":true}。测试覆盖同一个有效 Token 多次兑换时每次都重新校验、过期、准入拒绝、服务不可用、以及已知上游过期时间对本地寿命的限制。该契约仅供模拟验证。

## 数据库升级与回退

H2、MySQL、PostgreSQL 对应迁移目录提供 V20261204_01、V20261204_02、V20261204_03。可由 DBA 按顺序预执行升级脚本，应用启动时也会创建所需表及默认策略。所有 API 实例应指向同一写库。认证源及策略从数据库动态读取。

回退前先切换 LOCAL 并备份认证源、版本及绑定数据，部署旧版应用并停止读取新表，然后按 03、02、01 的逆序运行对应回滚脚本。只回退本轮远程协议功能时，执行 03 和 02 即可，保留此前的认证表。回退应用前应停用 Ticket 和 OIDC 来源，并将远程 JWKS 来源切换到旧版可识别的本地 PEM 版本。既有用户、业务权限、报告、工作空间及审计记录均保留。

## 验证记录

| 验证项 | 环境与结果 |
|---|---|
| Java 编译 | API 及其 Maven 依赖模块编译通过。 |
| 认证及权限回归 | 35 项定向 API 和权限用例与 3 项端点安全及共享状态用例通过。隔离 H2、Spring Boot 和 MockMvc 使用实际生成并签名的 JWT 检查本地身份、三种策略、应急入口、绑定、自动建号、权限隔离、热发布、失败草稿保留现有配置、回滚、退出及撤销。远程协议夹具还覆盖请求头会话 Token、Ticket JSON 映射、OIDC 授权码和 PKCE、UserInfo 主体核验、JWKS 轮换，以及定向会话退出。另运行现有 API 鉴权、角色、Agent 和 MCP 授权用例。 |
| 安全验证 | 固定 IP 的隔离 HTTPS 夹具验证真实 TLS 连接、主机名校验、拒绝重定向和超时，并通过 HTTPS 模拟会话 Token 校验。覆盖明文身份、错误签名、错发方、错受众、过期、重放、准入拒绝、远程公钥 URL 头、开放跳转、重复绑定、管理接口越权及第三方角色字段。 |
| 迁移及回滚 | H2 的常规、MySQL 和 PostgreSQL 兼容模式验证脚本可以重复升级，回滚保留既有业务表数据。原生 MySQL 和 PostgreSQL 部署待验证。 |
| 前端 | Vite 生产构建及 60 个 Vitest 用例通过。Chromium 使用本地响应夹具验证三种登录模式、凭证提交和清空、会话 Token 的请求体交接，OIDC 跳转回调与浏览器证明绑定，以及权限管理工作空间内的映射和模拟门户免输入登录。 |
| 共享状态 | 独立 H2 文件连接及重建存储组件可观察热配置，OIDC state 在共享数据库中只能使用一次。会话验证覆盖解绑、禁用和退出后的撤销。真实多容器重启与滚动发布待验证。 |

完整 Maven test 反应堆在现有 chatchat-agents 测试源码编译阶段遇到缺失的 AgentAnswerReview 和 ModelNativeAnalysisHarness 等类型。定向后端验证用当前反应堆编译输出和 JUnit Platform 运行相关测试类。项目工作区只进行构建和隔离测试，生产实例未经部署。

待完成的验收包括 IBOR 正式接口与免输入流程、第三方退出通知、部署环境的多容器和故障恢复、外部告警接入，以及使用正式认证来源执行 Java Runtime OS、Cline、Python Sandbox 和数据资产访问的完整业务任务。容器引擎在本次工作环境无法连接。
