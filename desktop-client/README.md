# 国都智策 Windows 业务工作空间

桌面包构建自仓库中的 Vue 工作空间。安装包内包含前端静态资源及 Chromium 运行依赖。桌面壳经 HTTPS 调用 Java Runtime OS，业务逻辑、会话、任务、权限、报告和产物继续由同一个服务管理。

## 使用方式

1. 安装 Windows x64 包并打开国都智策。
2. 填写完整的 HTTPS 服务地址，选择「测试连接」。
3. 选择管理员已启用的认证来源，填写与外部身份绑定的本地用户名及颁发的 AccessKey。
4. 选择「获取验证码」，按图输入并登录。服务或用户名变化时需获取新的验证码。
5. 从工作空间原有入口使用授权业务功能。通过客户端菜单退出或切换服务，查看最近下载位置，或清除最近服务记录。

企业 CA 由组织通过 Windows 受信任根证书存储部署。客户端使用严格的 HTTPS 校验和主机名检查。服务端需要设置 `chatchat.auth.desktop.enabled=true`，并通过现有认证管理启用 JWT、TICKET 或 SESSION_TOKEN 认证来源，为桌面用户配置既有身份绑定、工作空间授权和业务权限。登录过期后使用新的凭证重新认证。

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

产物在 `desktop-client/release/`。发布人员核对 SHA-256 后使用企业代码签名证书签名，再生成最终分发校验值。首版候选包未签名。保留已核验旧包及用户数据目录备份，以便测试升级失败时卸载当前版本、安装旧版本并恢复可兼容的本地配置。卸载会移除应用，SQLite 配置由当前 Windows 用户按企业策略保留或清理。通过客户端菜单可清除最近服务记录。

[审查、接口和测试记录](DESIGN.md)
