# OpenCode v2.6.3 第三阶段首轮实现

2026-12-18 在 dev 上实现同任务内的两级委派和父子会话追问。沿用 OpenCode 原生 subagent 工具、后台通知和 Session 历史。不开放任意 Session 寻址、兄弟互发、跨任务通信或跨租户访问。

## 启用范围

专用 Executor 的 tenants[tenantId].openCodeCollaboration 严格为 true 时，才给相应的 OpenCode 原生分析 Worker 下发开关。默认关闭。任务还需已有 read_files 和 python_execute 权限，Studio 不参与。开关不从用户 prompt 或工具参数读取。没有新增模型、额外网关密钥或独立子任务预算。

| 来源 | 接收方 | 权限范围 |
| --- | --- | --- |
| runtime-analysis | 原有授权的子角色 | 可以向已创建的直属子会话继续追问，不能切换其角色或指定其他模型 |
| runtime-explore | runtime-review | 在原有只读范围内委派证据复核 |
| runtime-review | 无 | 仅保留原授权中的读取、搜索及技能读取，不授予 Shell、写入或委派 |
| runtime-shell 和业务子角色 | 无 | 保持原有权限，无继续委派权 |

## 生命周期

- 每轮由 Worker 在配置目录发布只读授权文件，新会话关系取自成功的原生工具回执。模型输入和活动事件不能创建授权。无授权文件时拒绝委派。轮次结束后删除文件。
- 续接时按原生目录中的直接父子关系与历史创建回执交叉校验角色。只有匹配的关系可以追问。按来源 Session、助手消息 ID 和工具调用 ID 去重。不同调用 ID 的同文追问保留。历史压缩导致创建回执缺失时，旧子会话不能再次接收追问。
- 父会话空闲后检查后代运行状态，从活跃的后代向上等待各级汇总。最终交付只读取主会话绑定轮次。沿用原有 Worker 终止和模型准入链路。
- 目录最多容纳 256 个会话，单页达到 255 项时拒绝不确定的分页结果，调用去重记录上限为 4096。达到边界时不继续扩大权限。

## 验证

在服务器以源码增量构建候选镜像 runtime-os-opencode:phase3-dev，摘要前缀 3af8297d45d9，构建配置使用指定代理并关闭构建网络。未切换 18100。Linux 回归 113 项通过。以下命令在隔离 Linux 测试环境执行。

```sh
node --test cline-agent-server/test/opencode-collaboration.test.mjs
node cline-agent-server/test/probe-opencode-collaboration.mjs /opt/runtime-os/opencode/opencode
```

候选镜像内以非 root 用户运行真实 OpenCode v2.6.3，固定回复由容器内模拟模型提供。越权探测被拒绝，正常两级任务完成后主会话成功追问原子会话。原生目录中只有两个后代，会话历史可恢复两个绑定。单元测试覆盖角色切换、越级、伪造来源、回放、授权关闭和取消信号。

后续联调还需验证业务模型自主协作、真实 Java 令牌与共享预算、跨租户并发隔离、父任务运行中取消和 Worker 跨进程恢复。当前探针只从真实历史重建授权，未模拟整机恢复。业务环境仍使用二阶段镜像。
