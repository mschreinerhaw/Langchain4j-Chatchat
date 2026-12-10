# 页面开放应用接入指南

在「权限管理 → 认证管理 → 页面开放管理」新建应用。选择实际开放页面、活动的本地租户和普通本地用户，再选择该用户已有的角色及权限。每个应用配置一个准确的 HTTP 或 HTTPS 门户 Origin，包含非默认端口。

平台按应用配置、绑定用户和所选角色的权限交集授权。每次独立申请都会获得新的资源归属标识。第三方业务系统仍负责自己的登录、访问准入和门户退出。

## 门户后端申请及续期

`POST /api/v1/open-pages/token` 接收 JSON。

```json
{
  "appId": "<App ID>",
  "appSecret": "<仅保存在门户后端的密钥>"
}
```

响应的 `data` 包含 `token`、`resumeToken` 和 `expiresAt`。向已完成本系统登录校验的门户浏览器只返回 `token`。门户后端应为每个独立门户访问保存自己的 `resumeToken`，并校验调用者的门户会话。不要将这些凭证放进 URL 或日志。

续期时从同一个门户访问上下文取得原 `resumeToken` 并作为同名字段提交。成功续期替换原 Token，资源归属标识保持稳定，最长可恢复时间为 24 小时。向同一用户开启独立访问时省略 `resumeToken`。平台停用、修改应用或重置密钥将使原版本会话失效。

门户如果需要在同一访问上下文重新登录后恢复历史，可由后端调用 `POST /api/v1/open-pages/logout?preserveHistory=true`，在 Authorization 请求头携带当前访问 Token。接口会立即使该访问 Token 失效。门户仍须结束自己的登录态，重新验证用户后，才能使用后端保存的续期凭证恢复同一访问上下文。常规退出接口会同时撤销续期凭证。

## 浏览器嵌入

授权入口为 `/embed/{appCode}`，例如 `https://ai.example.com/embed/partner-chat`。管理员可在应用管理页面复制基于实际平台入口生成的 HTML 和消息示例。

门户先注册 `message` 监听，再设置 iframe 地址。收到 `lingdong:login-ready` 或 `lingdong:refresh-required` 后，检查平台 Origin、发送窗口、应用编码和随机 nonce。向门户后端提出申请，再把 `lingdong:session-token` 发给 iframe 的准确 Origin，附上原始 `providerCode`、`nonce` 和新 `token`。认证结果使用 `lingdong:login-success` 或 `lingdong:login-error` 回执。退出使用 `lingdong:logout` 和最近一次成功握手的 nonce，并清理门户后端保存的续期凭证。

平台通过 CSP 只允许已登记门户加载开放页。HTTPS 门户须嵌入 HTTPS 平台入口。访问凭证存放在 iframe 内存，页面刷新后重新握手。

## 隔离验收

隔离实例使用独立数据库。设置 `OPEN_PAGE_PLATFORM` 和 `OPEN_PAGE_ADMIN_PASSWORD`，运行 `node tests/open-pages/verify.mjs`。脚本启动两个不同 Origin 的门户，调用真实的应用管理、申请、续期和业务 API，并通过 Chromium 和 Firefox 验证 iframe 加载。脚本创建的角色、用户及应用只应存在于隔离环境。

验收实例需要有效的工作空间许可。配置隔离对象存储并执行项目既有资产迁移后，可设置 `OPEN_PAGE_TEST_ASSETS=1` 测试真实上传、下载以及跨会话拒绝。设置 `OPEN_PAGE_REAL_MODEL` 为可用的隔离模型名称后，脚本会发起真实问答，并在续期后继续同一对话的流式请求。

## 数据库与回滚

启动时以幂等 SQL 创建 `sys_open_page_app` 和 `sys_open_page_session`，不修改既有认证源、身份映射及本地登录表结构。回退前可停用新增应用并保留表用于审计和以后恢复。需要彻底清理时，备份后依次删除会话表、应用表。业务对象沿用各自的保留策略。
