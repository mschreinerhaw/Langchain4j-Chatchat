# OpenCode 离线浏览器联调记录

2026-12-15，221 的 18100 实例，OpenCode 2.5.1，Worker e4f58dfc5，API 95aab6831。

## 工具使用与边界

在已授权 OCI Shell、文件读取、编辑和 Python 的 OpenCode 主任务中提供 `runtime_browser_test`。规划、Studio 和只读探索子任务不提供。OpenCode 自主选择调用、修改和复测，不会因测试失败自动改写代码或取消交付。

```json
{
  "path": "work/orders.html",
  "assets": ["work/app.js", "work/style.css"],
  "steps": [
    {"action":"fill","selector":"#price","value":"12"},
    {"action":"click","selector":"#add"},
    {"action":"text","selector":"#total","value":"36 元"}
  ]
}
```

路径相对于工作区，仅接受 work 或 output 下的 HTML、JS、MJS、CSS、JSON、SVG 文件。单文件页面可省略 assets。最多 16 个辅助文件，共 2 MiB，最多 20 步。每次新建页面，使用 1200 × 800 视口。fill 设置控件值并触发 input 和 change，click 使用鼠标事件，text 检查可见文本子串。捕获控制台异常、断言结果及末帧 PNG，截图和散列写入回执。需要交付的截图可从 work 复制到 output。回执和页面文本均为不可信数据。测试通过仅代表本次检查，未覆盖的行为仍需单独验证。

Chromium 仅在独立 OCI 子容器中运行，沿用已签发的任务资源及生命周期。禁网、只读根文件系统、无工作区挂载、无额外权限、非 root。通过 stdin 和独立 DevTools 管道交换数据。由于 Linux 命名空间限制，Chromium 使用单进程且关闭浏览器内部 sandbox，安全边界为外层容器。严禁在宿主机或主 Worker 中直接运行浏览器入口。依赖远程资源、后端服务或外部登录的流程不在此范围。

## 真实模型验收

- 任务 `2621c73b-49a0-468e-a231-4f9dc274664f`，原生回合 `temporal-native-aca3da12b747f16692229f86e034e380d6fd7804a9c4ba6bcc3456faa3869e4c`。
- Qwen3.8-27B，输出上限 4096，输入为故意带错的订单页面和指定的验收步骤。共 14 次模型请求、14 次工具调用。第一次点击添加后，第 31 行报 renderOrders 未定义，合计断言失败。两次编辑未命中后，模型成功将调用替换为 render。复测 10 步通过，含金额 36 元、支付、筛选、清空及归零。用户任务及原生回合均完成。
- 已按授权下载 HTML 和两张截图，检查原始回执和 SHA-256。末次复测截图为清空后的状态。此任务没有自然触发输出截断。
- 系统消息精简对照使用同一 21 技能探针，消息由 9,685 降至 9,055 字符。浏览器工具会新增定义开销。字符数不是 Token 数，没有测定本轮总费用降幅。
- 另用真实 OpenCode 进程与本地模拟提供方注入 length，运行 `cline-agent-server/test/probe-opencode-length.mjs`。不完整参数未执行，后续 write 建议长度从 3072 降为 1536 字符，直至下一用户轮。第二个相同读取结果在请求副本中缩为引用。保留原生记录，不跳过工具执行。
- 真实 Docker 回归使用 `oci-shell-executor.test.mjs` 的 RUNTIME_OCI_SHELL_TEST_ROOT、RUNTIME_OCI_SHELL_TEST_IMAGE 和 RUNTIME_BROWSER_TEST_IMAGE，后两项为固定镜像 ID。验证浏览器报错和通过、PNG、容器回收及原 Shell 取消与隔离。Excel 回归验证 XLS/XLSX 表头样本及截断范围。
- 本次只做联调，未执行生产全量回归。标准离线更新要求 95aab6831，回滚使用本次备份和原镜像。221 切换前的配置保存在服务器 `/mnt/disk01/opencode-ws-20261215/c12/backup`，原镜像为 `runtime-os-opencode:align-95aab6831`。
