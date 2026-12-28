# 协议诊断、结构回放与运行监控

2026-12-28，基于 feat/native-protocol-replay 的 2e8cbfe93。保留 Symphony 和既有安全拒绝策略。没有新增真实模型请求，未运行客户现场、真实 OpenCode 或 Excel 任务。未切换生产网关、模型服务或 Java 授权。

## 在 221 查看隔离实例

容器 gw-field-isolated 使用独立数据卷 gw-field-data、内部网络 gw-field-private 和回环模拟上游，无宿主机发布端口。CPU 上限 0.5 核，内存上限 512 MiB。管理端可从 221 访问 10.254.221.34 的 18081 端口。工作站可用 SSH 本地转发。

```sh
ssh -N -L 127.0.0.1:28081:10.254.221.34:18081 -p 5221 root@192.168.195.221
```

打开 http://127.0.0.1:28081 。独立管理密码由 221 随机生成，保存在 /opt/gw-replay-f16/field-isolated.env 的 ADMIN_PASSWORD 字段，仅 root 可读。请勿上传或转发环境文件。网关管理密码至少 16 位。该实例仅供隔离演示，重启实例可用 docker start gw-field-isolated，停用可用 docker stop gw-field-isolated。演示启动参数额外预加载 replay/stand.mjs，生产启动命令未改。

## 管理员操作

1. 打开模型映射，选择 demo-unconfigured 的协议兼容性检测。确认后通过通用配置向主上游发送一次流式请求，不走模型故障转移。检测目标为一次 gateway_echo，参数仅含 value 且值为 OK。不执行工具。配置过期、能力受限等可能在发送前终止。
2. 确认检测到 qwen，当前配置未通过。候选配置只回放已收到的响应。点击预填配置，核对 CUSTOM、工具解析器、推理选项及已有规则，再按需发布。预填和取消均不写配置。可在配置与审计中回滚。检测时遇到错误、混合协议、超限或无法恢复预期调用时不推荐切换。LiteLLM 不自动预填。单条工具报文可能无法区分 qwen25 和 qwen-json，建议只代表本次响应。
3. demo-qwen、demo-deepseek、demo-glm 用于观察恢复成功。demo-truncated、demo-invalid、demo-unknown 分别用于观察缺少闭合、参数错误和陌生标记。模拟上游只接受约定的诊断工具。请求日志已留有隔离验证的普通转发记录。单次诊断不计入业务请求监控。
4. 在请求日志选择模型和可选客户端，点击捕获下一条。两分钟内匹配一条正常转发，等待请求结束，点击导出脱敏协议结构。只允许发起会话读取，匹配后五分钟到期，清除和退出会撤销访问。诊断和实验室请求不消耗捕获名额。切勿将旧的请求预览、原始报文或环境文件加入回放库。

## 数据边界与复跑

响应捕获仅在管理员启用后暂存于内存。保留最终上游的单个 choice 0、JSON 或 SSE 内容帧、协议标签、推理字段存在性、结束状态和工具别名。最多 512000 字节、4096 个内容帧和 128 个工具。超限、多候选、旧 function_call 等不导出。没有可解析帧的 HTTP 错误和损坏的 SSE 不能用于结构回放。脱敏会改变内容长度，按比例重新分片。原始偏移、未知标签名称、参数值、客户 schema 和精确业务语义无法据此还原。标点、重复模式、长度及结构仍可能有识别性，外发前需审核。

导出时用 ResponseProtocol 重新计算脱敏结构的基线 expected。回放只比较返回正文、拒绝、未完成或工具别名序列和推理分离状态。基线自身可能记录拒绝。修复前应独立核定目标结果，避免把旧错误当成正确行为。严格参数一致性沿用既有原生夹具测试。离线 CLI 不执行任何工具，不访问模型。把已审核 JSON 放到网关目录 replay/field/ 后，replay/offline.sh 会自动发现。该目录默认不进 Git。也可指定单个文件。

```sh
node replay/field.mjs replay/field/example.json
node replay/field.mjs
```

在 221 已构建镜像中复跑，当前目录为 /opt/gw-replay-f16 。

```sh
docker run --rm --no-healthcheck --network none --read-only --tmpfs /tmp --cpus 2 --memory 1g \
  -v "$PWD/replay:/app/replay:ro" -v "$PWD/tests:/app/tests:ro" \
  --entrypoint sh gw-replay:field-v3.1 -c 'node --test tests/field.test.mjs && node replay/field.mjs && node replay/check.mjs && node replay/http.mjs'
```

监控每六秒刷新，按最近 1000 条转发记录的最终路由分组。已启用原生解析器且检测到标记的请求进入分母，完整结束并恢复调用的请求进入分子。恢复调用数按工具计。P95 为这批请求各自累计的协议规范化耗时，不含上游等待。未识别统计匹配已知工具特征但无法判断方言的记录，截断包括长度限制、外层未闭合及未结束的中断。代码示例可能触发正文标记，客户端取消可能计入中断。监控是排查线索，不能据此认定工具已经执行。

## 验证依据

221 从源码编译 TypeScript 和管理页，复用该机此前从相同 Rust 源码编译的 N-API 模块。镜像构建使用指定 225 代理参数和本机已有基础层，构建网络关闭。镜像 gw-replay:field-v3.1 的 SHA256 为 380e76ea8fb56febce73d35f61a78638e5804ab4132edd78075d50af9e8c1479。证据位于 /opt/gw-replay-f16/evidence5/ 。

- 41 项单元测试、1 项 Runtime HTTP 测试、4 组结构捕获、校验器与指标测试通过，包括归属校验、超限、脱敏、CLI 正反例、异常分类。浏览器在本地用模拟诊断响应检查确认、预填、未发布、监控、导出禁用和回滚弹窗，脚本为 replay/field-ui.mjs。
- 404 次既有 SSE 回放、4 个非流式样本、645 项异常拦截和 1 条历史标准协议回放通过。已有 Excel 历史报文离线审计结果与旧文件逐字节相同。未获取新客户原始响应。客户回放目录为空，未计为客户验收。
- 隔离演示的七个场景见 demo.json。容器网关端到端回环验证使用独立模拟上游，覆盖当前配置正确、预填推荐、标准响应、混合协议、截断、错误解析器、过期版本拒绝、多轮、取消与配置回滚。运行记录见 container.log。

## 内存复核

初版在 210 秒内用 8 并发重复既有四条样本 6664 次，调用顺序和参数均通过。网关进程 RSS 从 151.6 MiB 增至 243.7 MiB，记录保存在 evidence4/container.log。驱动进程的 GC 不作用于网关进程。

在独立进程中执行 node --expose-gc replay/validator-memory.mjs，对相同 schema 副本分四批各调用 compileTool 1000 次。每批结束强制回收并记录 V8 已用堆。旧版从首批 15931880 字节增至末批 23729936 字节。新版从 11442544 字节到 11440648 字节。两份记录为 evidence5/field-v3.json 和 evidence5/field-v3.1.json。

新版按 JSON Schema 方言独立复用 Ajv。单个编译器累计达到 64 次编译尝试或下次加入后将超过 512 KiB 的 schema 源数据时，整体替换编译器和缓存。命中要求序列化内容完全一致。校验器使用 schema 副本，工具实参不进缓存。源数据限额不等于实际堆上限，仍在处理中的请求可继续引用旧校验器。此调整不改变工具白名单、闭合要求或重复调用拦截。

最终镜像在 2 核、1 GiB、断网环境中通过 16、32、80 并发和 128 次稳定回放。另以 REPLAY_SECONDS=95 REPLAY_PAUSE_MS=50 运行 node --expose-gc replay/http.mjs，8 并发重复相同四条样本 8168 次全部通过，覆盖 5000 条日志轮换。网关 RSS 起始为 158904 KiB，第 50 至 90 秒各采样点均为 180476 KiB。两版的时间和发送间隔不同，不能直接比较吞吐。该短测无法排除长时间或高基数 schema 负载下的内存问题。stand.mjs 的模拟上游未调用真实模型。
