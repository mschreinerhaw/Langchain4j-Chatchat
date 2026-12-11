# 国都智策 Windows 业务工作空间

桌面包构建自仓库中的 Vue 工作空间。安装包内包含前端静态资源及 Chromium 运行依赖。桌面壳经 HTTPS 调用 Java Runtime OS，业务逻辑、会话、任务、权限、报告和产物继续由同一个服务管理。

## 使用方式

1. 安装 Windows x64 包并打开国都智策。
2. 填写完整的 HTTPS 服务地址。选择「获取验证码」时会自动连接服务，已记住的服务会在启动时自动连接。对安装包已配置的 18100 服务，客户端从 Java 下载公开 CA，按随包发布的企业 CA 指纹核验，登录成功后将 CA 保存到本机应用配置。同一 CA 签发的新服务证书会自动通过校验。更换企业 CA 时，由管理员更新安装包中的可信指纹或提前更新组织配置。
3. 选择系统启用的认证来源。平台账号使用用户名和密码。外部认证使用与外部身份绑定的用户名及颁发的 AccessKey。
4. 选择「获取验证码」，按图输入并登录。服务或用户名变化时需获取新的验证码。
5. 从工作空间原有入口使用授权业务功能。通过客户端菜单退出或切换服务，查看最近下载位置，或清除最近服务记录。

客户现场可以通过 Windows 受信任根证书存储集中部署企业 CA，也可以在交付构建的 `server-trust.cjs` 中配置现场 HTTPS 地址及可信指纹。若二者都未配置，首次连接可使用管理员通过独立可信渠道提供的 CA SHA-256 指纹。客户端在发送登录凭据前验证 HTTPS 证书和主机名。

Java 部署设置 `CHATCHAT_AUTH_DESKTOP_ENABLED=true`，按现行登录策略提供平台账号或已启用的 JWT、TICKET、SESSION_TOKEN 认证来源。容器内设置 `CHATCHAT_AUTH_DESKTOP_CA_FILE=/run/enterprise-ca.pem`，把单张有效的公开根 CA 证书以只读方式挂载到该路径。网关在同一 HTTPS 地址转发 `GET /api/v1/enterprise/auth/desktop/ca.pem`。下载接口公开提供根证书 PEM，无需用户凭据。应用容器只需公开证书，CA 私钥由签发环境保管。

## Windows 构建、安装及回滚

需要 Node.js 22.12 或更新版本。首次从包源安装构建依赖，生成的安装包可离线安装。

```powershell
cd chatchat-api/web-app
npm.cmd ci
cd ../../desktop-client
npm.cmd ci
npm.cmd test
npm.cmd run package:win
```

产物在 `desktop-client/release/`。发布人员核对 SHA-256 后使用企业代码签名证书签名，再生成最终分发校验值。当前候选包未签名。可通过 Windows「已安装的应用」或开始菜单「国都智策 → 卸载国都智策」卸载。卸载会移除程序、快捷方式及卸载注册，保留当前 Windows 用户的 SQLite 配置。可在应用菜单清除最近服务和单独信任的 CA。回滚时保留已核验的旧包与本地配置备份。

[审查、接口和测试记录](DESIGN.md)
