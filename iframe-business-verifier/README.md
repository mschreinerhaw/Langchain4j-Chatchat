# 业务工作空间 iframe 验证门户

验证门户部署在 `http://192.168.195.93:18210`，通过 `http://192.168.195.221:18100` 的开放应用嵌入业务工作空间。

在平台创建开放应用时，选择业务工作空间，绑定专用普通用户和角色，允许来源填写门户的准确 Origin。将应用凭证和门户验证口令配置在服务端环境文件中。浏览器仅接收短期 Token，续期凭证保存在服务端，按门户登录和浏览器标签页隔离。同一标签页刷新后恢复原访问会话和历史。新开标签页使用独立访问会话。

同一浏览器标签页退出后，需重新输入验证口令才能恢复原历史。退出会使当前访问 Token 失效。历史恢复受门户会话期限和平台续期凭证期限限制，门户进程重启也会清空其内存中的续期凭证。

## 在页面上配置验证环境

登录后打开「连接配置」，选择「新建连接」，填写名称、平台地址、开放应用编码、App ID 和 App Secret。先在目标平台的开放应用中登记页面提示的门户 Origin，再点击「测试连接」或「保存并连接」。已保存的连接可以直接从列表切换；编辑同一平台应用时可以留空 App Secret。切换平台地址、应用编码或 App ID 时须填写对应应用的密钥。

平台地址支持 HTTP 和 HTTPS。内网 IPv4 可直接配置，其他地址由运维在 `PLATFORM_ALLOWED_ORIGINS` 中登记为以逗号分隔的完整 Origin。默认连接来自环境变量。门户登录用户可维护验证连接，App Secret 只在配置提交时发送到 Node 服务。配置查询不会返回密钥。连接保存在 `PORTAL_STATE_FILE` 或服务的私有状态目录。切换环境使用独立的开放访问会话；回到同一连接可以恢复该标签页在该环境的历史。

## 本地运行

安装 Node.js 22，复制 `.env.example` 到 `.env`，填写配置后执行 `node --env-file=.env server.mjs`。本地访问的地址和端口必须与平台登记的 Origin 一致。HTTPS 部署可用反向代理终止 TLS，再由 Node 提供内部 HTTP 服务。

## 容器运行

在服务器执行 `docker build -t iframe-business-verifier .`，再执行 `docker run -d --restart unless-stopped --name iframe-business-verifier --env-file /path/to/private.env -v iframe-verifier-config:/var/lib/iframe-business-verifier -p 18210:18210 iframe-business-verifier`。访问门户并输入验证口令。先确认状态变为「工作空间已连接」，再进行业务验证。

## 192.168.195.93 上的运行方式

当前部署使用 Node.js 22 和仓库内的 `iframe-business-verifier.service`。源码在 `/opt/iframe-business-verifier/app`，私有环境配置在同一部署目录的 `private.env`，仅 root 可读。更新源码后，在服务器上运行 `npm run build` 检查语法，再运行 `systemctl restart iframe-business-verifier`。服务状态可通过 `systemctl status iframe-business-verifier` 或 `GET /health` 查看。

服务重启后需要重新登录。HTTP 调试门户适用于受控网络，跨不可信网络时为平台和门户配置 HTTPS。

## 18100 验证记录

2026-12-10，Chromium 从独立门户登录，在同一标签页进入 `/embed/business-iframe-verifier#/w/business/businessHome`。未登录门户访问 Token 接口返回 401。

18100 的 `iframe-business-dd347b903` 版本修复了工作空间辅助接口与对话历史授权，并给验证应用绑定普通用户 `iframe-business-test-1210`。使用该账号实测五个业务栏目、已授权技能、真实模型回复、历史保存、文本文件上传，以及岗位工作和工作成果的草稿保存与删除。隔离实例验证了其他会话无法读取测试文件或覆盖对话历史。

18100 已按开放应用、绑定角色和独立访问会话校验 Native Runtime 授权。验证租户启用了 OpenCode 开放会话执行。真实季度示例任务跨过多次 Token 续期，完成 `runtime_python_execute` 调用及产物归档，归档版本和 SHA-256 校验通过。Chromium 从独立门户成功下载回答 PDF。使用同一应用的另一个独立访问会话导出这份 PDF 时，服务器返回 404。

版本 `open-page-native-f72006b9` 由服务器编译源码，经配置的代理构建镜像后发布到 18100。CSV 图文报告任务 `e3da82f5-2fe6-4ab6-8a82-99271803c7db` 成功。Chromium 在独立门户预览了报告正文和柱状图，下载的 ZIP 包含 `report.md` 和 `charts/quarterly_sales.png`，下载的 PDF 共两页并保留柱状图。在同一个开放应用的另一访问会话中，读取报告预览清单及图表资源均返回 HTTP 403。外部业务 MCP 服务和 Cline 执行路径仍待实测。

平台启动时幂等创建 `enterprise_token_delegation`，用于记录运行会话的计费归属。回滚 API 镜像时可保留此表和已有记录。API 和 OpenCode 执行组件分别发布，可分别恢复各自的部署快照。

版本 `open-page-native-ccbe4e7b` 修复了默认「通用对话」提交时被误按已发布 Agent 检查的问题。Chromium 使用专用验证用户，从独立门户按默认配置发送 `1+1?`，页面显示任务完成及答案 `1 + 1 = 2`。

验证门户保存标签页标识后，通过 Chromium 复测了刷新恢复。同一标签页刷新前后的开放访问会话 ID 一致，历史列表可见且能重新打开原问答。从门户新开的标签页仍显示独立历史。

18100 的 `open-page-native-2ff885c2` 配合新版验证门户，已通过 Chromium 的退出与重新登录复测。退出期间门户拒绝签发 Token，平台拒绝旧 Token。重新输入验证口令后，同一标签页恢复原开放访问会话并能打开原问答。另开的标签页仍显示独立历史。

动态连接已部署到 192.168.195.93:18210。Chromium 用 18100 应用实测了测试连接、保存连接和切回默认连接。两个连接使用不同的开放会话，切回时复用原会话。配置响应未返回 App Secret，刷新和重新登录的历史恢复复测通过。
