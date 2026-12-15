# 多文件 Web 应用验收记录

2026-12-15 在 221 的 18100 联调实例用 Qwen3.8-27B 及 OpenCode 2.5.1 验证。应用代码版本 d8478de57，上一版 Worker e4f58dfc5、API 95aab6831。联调任务 9678cb85-e1f9-4780-bb78-19b64c41909c，分析回合 temporal-native-376143898c671025ac9fd294192b2dfeab11c34ceef77578fd7393c45a35ca90。

## 执行与结果

两端使用相同 UTF-8 需求与 spec.txt，附件 SHA-256 为 3bc0440de9a3be48fe2bef77932428b297d8fbf838020843d5e613d1f0a96618。首次 Windows 输入被终端替换为问号，保留为无效运行记录，不纳入比较。Windows 使用原生 CLI 和 Python MCP，平台还提供受限浏览器。每端一次有效样本。

| 观测 | Windows 原生 CLI | 221 平台 |
|---|---:|---:|
| 输入 Token（含缓存） | 50,885 | 112,243 |
| 输出 Token（原始口径） | 4,195 | 12,106 |
| 原生步骤或分析回合模型请求 | 8 | 11 |
| 运行时间（秒） | 138.86 | 199.29 |
| HTML / CSS / JS 独立文件 | 3 | 3 |
| 任务内浏览器截图 | 0 | 3 |
| 下载后独立检查 | 21/21 | 21/21 |

Windows 为 CLI 进程时间，平台为首个分析模型请求开始至末个结束，不含路由。模型入口、工具集与计量口径不同，不能直接推算平台额外开销。平台三次验收均指向工程 f4f9d09eb01e，每次检查 10 步，先后核验金额 36 和 72、订单数量、列表与清空归零。三张 PNG 与回执 SHA-256 相符，工作台实际显示三个截图按钮，打开首张成功。截图为最后一步清空后的页面。

## 复测

```sh
python scripts/compare-opencode-web-projects.py desktop platform --image runtime-os-ros21/opencode:1.4.0-d8478de57-hotfix
```

两个目录都需包含 index.html、app.js、app.css。独立检查使用同一隔离容器和相同步骤。三个视口为 1200×800、768×1024、390×844。模拟尺寸无法覆盖真实移动端触摸、系统字体及设备浏览器差异。chart 只检查 SVG 图元或 Canvas 像素变化，数据正确性仍需独立断言。

原生 runtime_browser_chunk 在 work 或 output 直接子文件中分段创建和追加 HTML、CSS、JS、MJS。每段最多 1800 字符，省略 content 可获取哈希及末尾 480 字节，续写需提供上一次的 sha256。单工具串行写入，禁止与其他编辑器同时写同一文件。probe-web-project.mjs 通过重启 MCP、拒绝旧哈希、拒绝越界输入、三视口正例、横向溢出与空白画布反例。真实模型此次使用原生 write，未触发中断。

## 发布范围

221 已从源码编译和构建，备份目录为 /mnt/disk01/opencode-ws-20261215/c13 和其 worker/backup。API 五项测试、服务器真实 Docker 四项测试通过。旧 scripts/test-coding-monitor-controls.mjs 假设默认进入节点列表且等待旧批量停止提示，未通过；本次未改动该脚本或停止逻辑。未运行生产全量验收。

离线包以 e4f58dfc5 Worker 和 95aab6831 API 为基线。已验证压缩包、重建两种 Worker 镜像、核验原类哈希并在本地旧 JAR 副本验证替换。缺少本地完整 API 基线镜像，未验证整套离线安装与回退。标准挂载须已有 workbench.js；自定义 Nginx 静态别名需单独核对实际文件路径，221 已根据其别名更新并核对服务响应。
