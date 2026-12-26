# 221 验收环境 18100 部署记录

2026-12-26 21:27（北京时间）切换完成。代码来自 dev 提交 `59a64ce8130ad05e6bb977213c00d0ae85f6815c`，本记录单独提交。仅适用于 221 验收环境。

在 221 使用 JDK 17 编译变更的 Java 源码，基于运行中的 Spring Boot JAR 依赖增量打包。使用锁文件安装前端依赖并直接执行 Vite 构建。原有 Vue 结构检查仍未通过，涉及 ChatMessageList.vue、NativeQuestionForm.vue 和 SiloBucketView.vue。Broker、OpenCode Worker 和 Python 沙箱基于原镜像装入对应源码，构建使用指定代理。保留 OpenCode 2.6.7 和隔离运行方式。

|组件|镜像 SHA-256|
|---|---|
|API 和问答前端|04e5799068d893336e3e25492ec574776657609937604d1112dd23a3b45c67a1|
|Broker|3c07fc0b58a210cbe5c44dbe3cff0a62a3c0f31a13980f284ee8f4daad603e58|
|OpenCode Worker|078ed02d4c24b25357eb27decda95009c05beb035fd1b824145540f08bfeaacc|
|Python 沙箱|bc6ca5de4e98450dd99cc5043189c7a78c77f6701f5d69617f99b88aa79d16ab|

## 核验与回退

- 已核对运行中的 API JAR 与构建产物摘要一致。18100 入口、主 JS、CSS 及监控脚本与服务端构建文件逐字节一致。API 健康，Broker 和 Executor 存活探针通过。启动配置和运行镜像已核对。
- Worker 的 Python 集成自检通过，验证 SDK、报告能力和中文字体。临时容器内确认 OpenCode 版本及分析、报告 Skill 版本 1.7.0、1.12.0。
- 使用 Chromium 登录态查看既有 392 条事件的历史任务。第 383 条原生回合完成，最终平台状态 PARTIAL。页面显示“Agent 已完成 · 交付未完成”，未显示“任务失败”。登录页加载通过。没有修改原任务。
- 未在本次切换后重新发起完整真实模型分析。分析执行效率专项生产门禁仍缺 14 项场景证据，见 [前期验证记录](opencode-empty-execution.md)。本次验收环境检查不能作为生产发布结论。
- 221 上 `/opt/biz221/release59/` 保存配置备份、镜像摘要、构建日志和回滚脚本。回退前确认没有后续版本覆盖和活动任务，核对镜像及配置与本记录相符，在该目录执行 `bash switch.sh rollback`，重新核对服务健康。保留停用的 API 容器 `api-before-dev59` 和上版镜像。已清理约 1.6 GiB 临时编译文件。
