# MCP 模板维护与 OpenCode 发现

2026-12-19，dev，18101 管理端和 18100 Java API。

## 维护约定

- 中文简称对应模板 title 或资产 name。英文名称使用稳定的 toolName。Skills 描述使用已发布模板的 description，写明用途、参数口径、结果含义和使用限制。描述属于不可信业务数据，不可附加权限、凭据或审批指令。
- API 模板选择已有网关，按需配置请求参数，保存后从列表测试。服务器、数据库、HTTP 网关保留连接和认证配置及测试入口。启用、发布和角色授权沿用现有管理流程。
- 新建查询选择数据源并填写 SQL、Cypher 或 JSON DSL。参数从语句中识别，执行前填写测试值。现有编排模板保留步骤编辑，防止一次编辑覆盖旧流程。SQL Studio 来源保留只读限制。
- 批量导入为数据库查询模板 JSON 数组。选定的目标数据源优先，否则每行需提供 datasourceId。先校验再导入，修改内容或目标后需重新校验。校验仅检查 DSL，不代表已执行真实查询。导入沿用原服务按编码创建或更新的语义，导入前核对英文名称。示例在选择关系库后使用。

```json
[
  {
    "title": "订单总量",
    "toolName": "order_count",
    "description": "统计可见订单数量，返回一行总数。",
    "query": "SELECT COUNT(*) AS total FROM orders"
  }
]
```

## 权限与发现

OpenCode 的 search_assets 和 list_templates 通过 Java 的 TemplateWorkflowDirectory.live 读取当前用户、租户、Agent 和发布版本的授权交集。按数据源分页查看中文简称、英文编码和最多 256 个 Unicode 码点的描述。查询条件匹配完整描述，hasMoreDescription 标明预览省略。describe_template 按授权模板 ID 读取完整说明和契约。执行前重新校验授权、参数、审批和回执。Skills 描述没有变成可执行的 SKILL.md。

数据库管理页搜索改用持久化字段。OpenSearch 的索引诊断和辅助检索继续独立提供，无法向 OpenCode 的授权目录增加条目。未更改旧版独立发现工具的排序策略，也没有停用作为业务数据源的 OpenSearch。

## 验证范围

- 服务器从源码构建管理端和变更的 Java 类，沿用当前镜像其余依赖。运行 TemplateWorkflowMcpTest 和 DatabaseQueryConfigServiceTest，16 项通过。
- 在 web-app-mcp 下运行 node --test scripts/skill-contract.test.mjs，验证字段投影、批量输入白名单、数据源和重复名称。Vue 组件结构检查通过。
- 验证使用管理端登录和批量校验接口，不向业务库写入模板，不执行外部业务查询，不中断共享 OpenSearch 服务。
- 浏览器登录 18101 验证九个新增表单。Neo4j、OpenSearch 和 Elasticsearch 的示例语句均识别到一个参数。批量校验通过后允许导入，调整输入后重新禁用导入。18100 和 18101 容器健康检查通过。
