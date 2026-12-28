# 会话捕获与离线回放验收报告

2026-12-28，feat/native-protocol-replay，基线 31be12479。221 从源码编译 TypeScript、管理页面，复用此前在同机由相同 Rust 源码编译的 Symphony N-API。离线构建使用本地基础镜像，传入指定的 225:18118 代理参数。仅更新隔离演示容器。未重启、修改生产网关及现有模型服务，未改变 Java 授权或 OpenCode。新增真实模型调用为 0。

## 现场核实

对 221 原网关运行配置和 SQLite 指标执行只读汇总，未导出客户正文及原始 ID。发现一个 ordinary 客户端、一个 runtime_managed 客户端。310 条 runtime_managed 指标中 sessionId、taskId、requestId、attemptId 均有 310 个非空值。既有指标没有独立 tenantId、userId。此结果验证四项标识曾传到网关，不能证明共享密钥能区分租户和用户。

可信范围由已认证客户端及服务端固定的单租户、单用户绑定生成。隔离演示使用独立模拟身份。未改动生产凭据；共享客户端在取得可信分区前仅可单条导出。本次没有验证客户私有模板、客户真实身份系统或生产发布。

## 结果

|项目|结果与证据|
|---|---|
|单测和集成|41 项单元测试、11 项 Runtime HTTP、历史、结构及会话测试通过，见 unit.log、test.log|
|原有矩阵|610 条 × 20 种分片共 12200/12200。2099 项截断保护通过。原版 DeepSeek V3 缺少外层闭合仍拒绝，见 matrix.json|
|结构回放|610/610 经脱敏、ZIP 导出、解包后工具顺序及顶层参数结构一致。另有 404 次 SSE、645 项异常拦截，16/32/80 并发通过，见 http.log|
|捕获策略|独立实例关闭时 0 条，8 并发单次只捕获 1 条，任务与会话各从 3 条中捕获 2 条，连续 2/2。会话按正常、异常两轮排序，见 controls.json|
|归属隔离|同名任务和会话跨客户端、同一客户端更换租户或用户，均只导出各自两条；未绑定或跨范围的批量导出被拒绝。旧版表升级保留历史，不推定旧记录身份|
|浏览器|源、目的实例分别使用独立数据和凭据。正常、异常、勾选、筛选、任务、会话、配置修复共七包下载并逐个上传成功。任务包含七条正常及异常交互，会话包两轮调用与返回 ID 对应。切换解析器、配置预填、按任务保存再恢复连续、未登录和篡改拒绝均通过，见 ui.json|
|断网回放|七个 ZIP 均通过标准 ZIP 校验和 offline.sh。repair.zip 使用 openai 得到 text，切换 qwen 得到 calls/t1，见 cli.log|
|OpenCode|复用 221 上两组已有 OpenCode 请求及回执。Qwen、DeepSeek V4.1 各四轮，分别核对三个调用及三个回执关联，ZIP 回放各 4/4。未启动 OpenCode 执行器、未执行工具或报文代码，见 workbook.log|
|敏感信息|对模拟标识、用户数据、工具名、业务正文、凭据特征和损坏包进行断言。样本通过不代表任意业务数据均无再识别风险。匿名关联、时间和结构仍需受控管理|

## 部署与复跑

镜像 gw-replay:session-v5.1，sha256:999ff088e1696bc78b67fd8cfa51acaa5b6f9d90983f27196c31d7c71c4226e1。221 路径 /opt/gw-replay-f16，证据目录 evidence10/。最终 gw-field-isolated 健康检查通过。原数据卷保留九条旧记录，新增九条模拟记录均有四项 Runtime 标识。原镜像 gw-replay:history-v4.2 保留。回退旧版本时须切回升级前的数据卷快照或使用新卷，不能让旧版按旧表结构写入已升级的捕获库。

在 221 网关目录运行以下命令可断网复验示例。完整矩阵需构建依赖，详见 [操作手册](session-guide.md)。

```sh
docker run --rm --no-healthcheck --network none --read-only --memory 640m --cpus 1 \
  -v "$PWD/replay:/app/replay:ro" -v "$PWD/evidence10/verified:/fixtures:ro" \
  --entrypoint sh gw-replay:session-v5.1 -c 'sh replay/offline.sh --archive /fixtures/*.zip'
```

replay/session-workbook.mjs 只读取已有四轮请求并核对历史结果。replay/session-controls.mjs 只用于一次性回环验收实例。replay/history-ui.mjs 需要两个独立测试管理端、各自的测试凭据和 Playwright，设置 HISTORY_SCREENSHOTS 可保存截图。
