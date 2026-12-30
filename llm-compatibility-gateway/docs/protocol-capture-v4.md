# 模型协议诊断与报文回放管理

2026-12-28，feat/native-protocol-replay，基线 3f36806d2。221 仅部署隔离实例。本轮使用现有样本和容器内回环模拟上游，真实模型调用为零。未执行客户现场、OpenCode 真实多轮或 Excel 任务。未修改生产网关、模型服务、Java 授权及 OpenCode 工具。

## 浏览器操作

- 在模型映射点击「历史协议诊断」，默认离线分析该模型最近一条留存记录。也可筛选后指定记录和解析器。只有完整、可恢复的单一候选才会提供预填入口。预填不会写配置，需核对后发布。回退使用「配置与审计」中的版本回滚。单条历史验证使用记录的配置，不能证明后来修改的其他规则也有效。
- 「手动轻量检测」单独确认后向主上游尝试发送一次流式检测。真实接入可能收费。历史查询、预填、导出、导入和离线重放均不走此接口。
- 在「请求日志 → 捕获请求」中，自动历史和原有五分钟临时预览共用入口。历史无需提前布防。输入起止时间、模型、网关或 Runtime 请求 ID、会话 ID 或会话匿名标识、正常或异常后点击「查询历史」。状态依据网关错误及 HTTP 状态判断，HTTP 200 的正文协议泄漏也可查找、诊断和导出。
- 「详情」展示脱敏原始请求、转发参数、上游响应、网关输出及协议配置。使用「导出 ZIP」「导出勾选」「按条件导出 ZIP」「导出会话」。按条件导出按点击时的筛选项重新查询全部分页。会话导出以选中行为锚点，忽略当前时间及状态过滤，按开始时间导出同客户端、同会话全部留存轮次。
- 在另一实例通过「上传 ZIP 离线验证」查看原配置、记录的网关结果、候选解析器、处理差异和异常线索。选择解析器后点击「重新验证上传包」。上传包不写入目的实例历史，也不能从包中自动发布配置。浏览器「查询历史」同步刷新最近 20 次操作审计。
- 221 上可选 demo-unconfigured 查看正文被判正常、试用 qwen 后恢复 calls/t1 的案例。会话输入 demo-session-private 可查看两轮模拟工具交互。demo-invalid 和 demo-truncated 可观察不同拒绝原因。演示实例只接受预定义的回环测试工具，不连接供应商。

## 数据和安全边界

历史从新版本启用后开始，覆盖 /v1/chat/completions 已授权、可见模型的转发。鉴权前被拒绝、无法识别模型、实验室及手动探测不入库。历史不补造旧报文。默认 168 小时、1000 条、12 MiB 的 JSON 记录总量，分别用 CAPTURE_HOURS、CAPTURE_COUNT、CAPTURE_MIB 调整，上限 8760、2000、15。新记录超过限额时先删除最旧项，定时每分钟清理。SQLite 的索引、空闲页与日志另占磁盘空间。使用独立 capture.sqlite。管理员会话鉴权、同源保护及 no-store 沿用现有机制。导入、导出、详情及诊断记匿名操作者、时间、操作、记录数、结果和包摘要或记录 ID，保留最多 30 天及最近 5000 项。额外临时 JSON 导出也记录审计。

导出为标准 ZIP STORE，唯一成员 replay.json，格式 gateway-replay-v2。包内没有请求头、认证密钥、真实业务正文、原始工具名、原始会话标识或可执行工具。请求保留消息角色、内容占位、工具调用、结果关系和常用数值参数。工具 Schema 保留匿名字段、顶层类型、必填和额外属性限制。模型、客户端、Runtime 请求、会话和工具调用使用本地密钥派生的匿名关联值，网关自产 UUID 用于定位。会话 ID 依次取 Runtime、x-runtime-session-id、x-session-id、metadata.session_id。没有会话标识时仅支持单条、勾选或条件导出。缺失、过期、已淘汰或客户端没有送达的轮次不能补全。会话 ID 必须由调用方保证同一客户端内唯一。

保留流式事件顺序、choice 分组、正文及工具分片、推理字段出现位置、结束状态和实际转换结果。原文在内存中投影后落库。替代词会改变长度，按比例重新分片。非标准事件、损坏报文、旧 function_call 和上游 HTTP 错误仅能保留部分结构或错误线索。捕获从解码后的帧开始，网关提前拒绝后不继续读取未到达的帧。故障转移只保留最后一次转发。单侧上限 512000 字节，最多 16 个 choice、每个 4096 帧，最多 128 个工具、每个 256 个顶层字段。超限显示「部分」，单条超过 1000000 字节会裁掉大字段。脱敏包仍有时间、重复模式、调用关系等元数据，请按客户数据管理。不能用它恢复业务参数原值、完整嵌套约束、精确网络字节或所有自定义规则。

导入只接受网关生成的规范 ZIP。限制 JSON 载荷 16 MiB，逐字节验证规范头、成员、CRC 和目录，拒绝路径、额外文件、重压缩、重复记录及未知结构。CRC 用于损坏检测，不能证明来源。服务端在单独工作线程中运行受限数据投影、ResponseProtocol 和已安装的 Symphony，无模型、工具、脚本或文件解压入口。单实例同时一个回放，超时 30 秒，工作线程老生代上限 192 MiB。结果比对覆盖工具别名顺序、顶层参数字段与类型、推理分离及结束完整性。未通过、未完成、无输出和无法加载解析器须分别排查。

## 离线回归

已编译的网关目录可用下列命令。--archive 跳过编译及其他测试，只读取指定包。省略文件则发现 replay/field/ 中的 ZIP 和旧版 JSON。--expect 对所有 choice 做指定结果断言。完整运行 sh replay/offline.sh 会另行执行原始矩阵、脱敏结构矩阵和历史功能测试，需要已准备的 Node 与 Rust 离线构建环境。

```sh
sh replay/offline.sh --archive example.zip
sh replay/offline.sh --archive --parser=qwen --expect=calls/t1 example.zip
sh replay/offline.sh --archive --parser=openai --expect=text example.zip
```

221 路径 /opt/gw-replay-f16，最终构建为 gw-replay:history-v4.2，SHA256 d1a91b8af1b5de4a18c6f5a475b879c9f78590c6a21cc1a32d0f6ecbf2b1cedd。221 编译 TypeScript 和管理前端，复用本机同版 Rust 源码编译的 N-API 模块。单镜像构建使用指定 225 代理参数、本地基础层和断网构建。离线脚本作为只读挂载。隔离演示容器 gw-field-isolated 保留原数据卷、内部网络与地址，无宿主机端口发布。可通过 SSH 本地转发后访问 http://127.0.0.1:28081 ，管理口令保存在 221 上仅 root 可读的 field-isolated.env 的 ADMIN_PASSWORD 字段。回滚镜像为 gw-replay:field-v3.1。

```sh
ssh -N -L 127.0.0.1:28081:10.254.221.34:18081 -p 5221 root@192.168.195.221
```

221 复跑浏览器导出包可在上述网关目录执行

```sh
docker run --rm --network none --no-healthcheck --read-only --cpus 1 --memory 640m \
  -v "$PWD/replay:/app/replay:ro" -v "$PWD/evidence8/verified:/fixtures:ro" \
  --entrypoint sh gw-replay:history-v4.2 -c 'sh replay/offline.sh --archive /fixtures/*.zip'
```

## 验收证据

在 221 的 evidence8/ 下保留以下文件。所有报文来自已有离线样本或回环演示。

|文件|实测内容|
|---|---|
|unit.log、test.log|41 项单元测试，另有 9 项 HTTP、结构、归属、过期、容量及 ZIP 校验测试通过|
|matrix.json|610 条原始样本 × 20 种组合，工具语义 12200/12200。2099 项截断保护通过。原版 DeepSeek V3 缺外层闭合仍安全拒绝|
|http.log|610 条经捕获、投影、ZIP、导入后结构匹配 610/610。另有 404 次 SSE、4 条非流式、645 次异常拦截，16/32/80 并发、取消、多轮、回滚通过|
|ui.json、verified/|独立源和目的实例，源 9 条、目的 0 条。Playwright 实际下载正常、异常、两条勾选、筛选、两轮会话与配置修复六个包，另一实例浏览器逐一上传，核对关联 ID、历史推荐和解析器切换。目的端历史仍为 0。未登录被拒绝，篡改 ZIP 返回 422|
|cli.log|断网 CLI 六包全部通过。修复样本 openai 回放为 text，qwen 为 calls/t1|
|image.log、health.txt、deployed-demo.json|镜像 ID、运行状态及隔离演示七个场景|

复验脚本 replay/history-seed.mjs 只在载入 stand.mjs 的独立演示容器中运行。replay/history-ui.mjs 使用指向两个独立测试管理端的本机回环地址 DEMO_URL_35、DEMO_URL_36 及对应 DEMO_PASS_35、DEMO_PASS_36。不要将测试脚本指向客户或生产实例。
