# iframe 门户隔离验收

1. 在独立网络部署待测平台。使用独立数据库和测试管理员。平台和门户使用不同的 HTTPS Origin。
2. HTTPS 用例运行 `python server.py --cert portal.crt --key portal.key`，证书须涵盖实际校验域名。HTTP 用例运行 `python server.py`，并用带 `http://` 的测试地址设置下方变量。若通过容器运行，使用 `--bind` 指定容器监听地址并将发布端口限制在测试网络。
3. 在待测平台通过 `CHATCHAT_AUTH_TRUSTED_ENDPOINTS` 为校验域名和端口配置测试服务固定 IP，并将签发 CA 加入测试 JVM 信任库。
4. 用同一个门户端点提供两个 HTTPS Origin。将一个配置为授权门户，另一个用于检查浏览器拒绝嵌入。
5. 在 web-app 目录安装项目依赖以及 Playwright 对应的 Chromium 和 Firefox。设置以下变量后运行 `node tests/iframe-portal/verify.mjs`。

| 变量 | 值 |
| --- | --- |
| `IFRAME_PLATFORM` | 待测平台 HTTPS Origin |
| `IFRAME_PORTAL` | 授权测试门户 HTTPS Origin |
| `IFRAME_OTHER_PORTAL` | 未授权测试门户 HTTPS Origin |
| `IFRAME_VERIFY_URL` | 应用可访问的上游 HTTPS 校验 URL，路径为 `/fixture/verify` |
| `IFRAME_ADMIN_PASSWORD` | 待测实例管理员密码 |
| `IFRAME_CHROMIUM`、`IFRAME_FIREFOX` | 可选的兼容浏览器可执行文件 |

验收脚本会创建测试角色、用户、账号绑定和认证源，并将隔离实例的登录策略切换到 MIXED。每次使用新的账号和认证源编码。测试结束后用隔离环境的数据库快照或临时实例重置环境。

门户示例通过 `?platform=<平台 Origin>&provider=<认证源编码>` 指向已发布的认证源。用户可选择测试身份和准入状态、使上游会话过期或同步退出。用客户自身后端的已登录会话实现凭证签发与校验。该目录位于 Vite 应用源码及静态资源目录之外，由专用测试服务独立提供。
