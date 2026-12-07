# 通用 Coding Benchmark

首批 C01 至 C11 包含基础生成、缺陷修复、多文件任务、CRLF 大文件局部编辑、Kedro 扩展、从真实异常恢复、测试编写、分析、报告、重构和跨语言任务。C04 使用固定 900 函数的工程，逐字节检查变更范围。C05、C08、C09 使用既有分析运行时依赖，C11 需要 Python、Node 和 JDK。

```bash
python -B cline-agent-server/benchmark/run.py prepare C02 target/coding-benchmark/C02
python -B cline-agent-server/benchmark/run.py grade C02 target/coding-benchmark/C02 --group B --timeout 30
```

准备命令只创建新目录，并写入同源 A、B、C 三个工作区及初始哈希。把 `task.md` 的内容与相应 `workspace` 交给待测 Agent。将每个工作区单独挂载到 Sandbox，验收程序与其他组工作区保留在控制端。验收也应在隔离容器内执行，因为它会运行待测 Agent 写下的代码。验收先复制工作区，再执行独立测试并保存日志、退出码和结果文件哈希。初始失败记录只用于检验验收条件。

判分版本由验收脚本、固定输入文件及当前用例的验收代码共同计算。判分前核验原始任务与输入定义。每次判分生成组目录下的 `grades/<graderVersion>/run-*/verification.json` 和同目录日志，既有记录保留。使用修订版判分器时，应对比原始需求并用同一个版本重判所有可用组，记录版本变化原因。C05 修订了 Kedro 的输出读取和空值接收方式，原数值与空输入要求保持一致。C09 判分在副本中先清除已有 HTML/PDF，再要求程序重新生成两件产物。

A 与 B 成对时记录固定的 Cline 版本、真实模型、Provider、上下文配置、编辑工具、权限、所有预算及 Pod 或容器资源。C 单独保留实际模型和可获取的用量。计时以真实任务事件为准，验收脚本记录的 `verificationSeconds` 只覆盖独立判分。

每次模型请求保留时间戳和唯一请求 ID，以及实际输入、输出、推理和缓存 Token。工具和流程证据保留第一次有效文件写入、第一次有效运行、编辑失败与重复次数、过程退出码、异步恢复事件、测试和正式交付。回执未提供的用量保留为空值。

## 框架和编码正确性复测

框架知识对照由同一版本的 Native Worker 运行。原任务与初始工程按版本冻结，模型与网关设置保持一致。增强组只增加授权的项目 Skills。若试验显式启用 Skills，在单独的任务上下文中声明启用方式，并保留原始任务文本。分别记录已提供、已读取和工具实际调用。用相同判分器评估终态源码，原生完成、独立通过和应用交付各有独立的证据。

C16 增加 ISO 8601 时区、跨日及截止时刻的边界测试，接受项目使用原生 unittest 或 pytest。C03、C05 和 C09 的原始工程、任务和判分标准保持原版本。

C15 使用仓库的 `coding-agent-node` 冻结树 `c4957d868182d299431259edbfb44ce8279af0ff`。用 `git archive --format=tar --output=<archive> c4957d868182d299431259edbfb44ce8279af0ff` 创建一次归档，将它分别解压到各组的独立工作区。将 [C15 题面](fixtures/C15/task.md) 逐字提供给每组。交付后在断网 Sandbox 的工作区副本中使用 Node.js 24，从副本根目录运行 `python -I -B /bench/verify.py`，其中 `/bench/verify.py` 指向 [独立判分器](fixtures/C15/verify.py)。保留原生完成事件和判分结果。C12 可以复用同一个工程和题面减小上下文窗口，记录实际模型输入与原生压缩事件，再用同一判分器验证压缩后留下的产物。

将授权的 `framework-discovery` 或 `coding-workflow` Skill 目录置于工程的 `.agents/skills/`，也可通过已有的 Agent Skill 授权路径选择。Python 查询脚本使用 3.11+ 标准库。该脚本读取安装清单、声明和文档，其他工具仅在已有安装时使用。

可选 Java Worker 构建使用 [Java 工具链 Dockerfile](../../deploy/docker/production/Dockerfile.native-worker-java)。为 `NATIVE_WORKER_BASE` 和 `JAVA_TOOLCHAIN_IMAGE` 提供已验证镜像，后者提供 `/opt/java`。构建上下文的 `maven/` 使用已验证的 Maven 分发文件。Executor 可按已有镜像摘要策略选择该镜像。

## 独立 Coding 调试

使用已有应用账号的 Bearer Token、已发布的模型和自己有权限访问的任务输入资产。令牌从应用之外的本地私有文件读取。

```bash
python -B cline-agent-server/scripts/native-coding-runner.py \
  --origin https://isolated.example \
  --token-file /run/secrets/native-coding-user \
  --model published-test-model \
  --instruction task.md \
  --max-duration-seconds 300 \
  --deliverable SOURCE --deliverable TEST \
  --baseline ./original-project --output ./target/native-coding-run
```

CLI 使用现有 `/api/v1/coding/tasks` 接口。运行模型、输入资产和 Agent Skills 由服务器授权。可通过 `--input-asset` 传入已有资产 ID，也可通过 `--agent-id` 继承该 Agent 已获授权的 Skills。时限进入签名预算。重新收集已提交的任务时，使用 `--task RUN_ID/TASK_ID` 和新的输出目录，即可沿原有的会话身份领取封存的产物。

输出保存任务与 Session 回执、模型和执行监控、完整分页事件、封存清单和按 SHA-256 校验的程序产物。`--baseline` 生成已交付文本源码与本地基线的差异。原工程文件的删除无法从交付文件集合推断。CLI 差异仅覆盖实际返回的源码和测试文件。
