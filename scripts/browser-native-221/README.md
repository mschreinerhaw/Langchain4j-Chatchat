# 离线预览实验

仅用于隔离实验。Java 侧原授权、Worker 资源和挂载策略均保持原值。两个变量缺省关闭。请在受信任的 Worker 配置中设置，禁止从任务输入透传。

* `RUNTIME_BROWSER_DIAGNOSTICS=1` 在已有浏览器权限下返回裁剪、SVG 实际字号、控制台及资源诊断。提示需要结合页面目标核实。
* `RUNTIME_BROWSER_CODEGEN=1` 包含上述诊断，在同一离线预览子容器内额外用 Playwright MCP 生成操作片段，以 Playwright Test 的 expect 核验断言。片段只供阅读。重放使用原有受限步骤，每次重新校验当前文件和依赖。

## 测试镜像

Worker 需要本分支的 opencode-worker.mjs 和 opencode-browser.mjs。确保离线预览镜像的 service/src 同时包含本分支 browser-preview.mjs 和 browser-codegen.mjs，保留 /usr/bin/chromium。部分旧的增量镜像脚本只复制 preview 文件，需要单独补齐 codegen 文件。启用增强 Skill 时同步发布 frontend-design 和 catalog.json。

仅 D 组需要额外依赖。在有网络的独立构建阶段使用此目录的清单运行 `npm ci --ignore-scripts --no-audit --no-fund`。将其 node_modules 复制到隔离预览镜像的 service/src/node_modules，勿覆盖服务自身的依赖。221 实验使用相同版本及 SHA-512 的预下载包，未改动生产镜像。不需要浏览器下载或联网 MCP。运行阶段必须禁网，使用原有只读文件系统、进程上限和超时机制。

在禁网、无业务挂载的预览测试镜像中，从 cline-agent-server 目录运行 `node test/probe-browser-diagnostics.mjs --native`。在带原有受限预览套接字的 Worker 测试环境，向 `node test/probe-browser-replay.mjs` 的标准输入提供当前授权 HTML 的真实 test 参数 JSON。探针核对路径、ID、步骤替换限制和两次独立截图。

## 使用边界

单文件单视口，最多 40 步，只支持 click、text、exact，其中点击 1 至 4 次，最后为非空文本断言。双重校验通过后可将返回的 nativeReplay.replay 与同一路径、视口交给 test，省略 steps。同一 MCP 进程最多缓存 16 个案例，进程退出后失效。禁止执行返回的 TypeScript 文本。主检查和 nativeReplay 分开判断，缺少依赖、超时、超出范围均不代表通过原生回归。

该实验没有接入跨任务案例库、CLI 录制器或完整测试运行器。MCP 输出格式和预发布版 Playwright 均有版本风险。升级时重新验证探针和资源开销。
