# Studio 使用 OpenCode

## 升级范围

新建的 Studio 编码任务使用 OpenCode。旧模型记录按 OpenCode 读取，原任务快照保留原引擎标记。升级前排空旧任务，旧 Cline 会话需要新开对话。模型管理拒绝保存 Cline。内部协议、历史回执及部分目录仍保留旧名称。

SQL Studio 使用 Java 核验的已采集元数据。调用 workspace_metadata 时用 LIST_BINDINGS 取得授权绑定，可按库、模式和表浏览，用 LIST_COLUMNS 分页查看宽表，用 GET_TABLE_RELATIONSHIPS 查看出向外键，用 GET_REFERENCES 查找引用本表的外键。后续页携带首次查询的快照 ID。反向查询按完整约束分页，限定在所选库及模式的可见范围。空结果不能证明数据库没有外键。同名字段只是线索，生成的 DDL 只覆盖可见字段。

## 发布与回退

1. 检查动态模型、已发布模型、独立执行器中的 OpenCode 镜像和节点开关。使用 build-local-portable.py 时通过 --opencode-image 指定本次发布的本地 Linux amd64 Worker 镜像标签。核对 API 镜像中的 /usr/bin/python3 可导入 SQLGlot 30.23.0。
2. 暂停提交，排空任务，保存原镜像标识和 Compose、节点配置。按同一版本更新 MCP、API、Temporal Worker、前端。新 API、worker1、worker2 都需要开启工作空间和统一 OpenCode 执行。新版本无需启用 Cline 适配器。
3. 用有授权的用户在 SQL Studio 询问业务表、宽表字段和双向外键。核对结果中的 engine、快照和 MCP 回执，确认没有执行 SQL。另用受限用户确认敏感表、字段和不完整外键不可见。切换快照确认旧分页失效。
4. 在 Python Studio 用多文件工程发起修改，核对 OpenCode 引擎、文件差异、取消与恢复、归档。另测禁用模型和无权限账号。失败时按同一版本恢复原服务镜像与配置。

## 验证边界

221 源码构建通过 91 项 API 和 17 项 MCP 测试。本地前端通过 62 项测试及生产构建。安装器和离线升级逻辑通过 9 项及 4 项测试。第 3、4 步仍需部署后使用真实模型验收。

9fcbf6ff4 的 r2 修复包只补现有版本的配置，需保留该版本依赖的旧开关。不得将它作为本次源码功能升级包使用。其回退恢复应用 r2 前的 Compose。
