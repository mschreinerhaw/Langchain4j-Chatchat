# 外部 API 市场首期接入指南

## 接入路径

在 18101 管理端打开「API 能力模板 → 外部 API 市场」。首期仅平台 admin 可维护全局来源，普通用户和 Agent 无权读取市场候选。生产来源请使用仅能 SELECT 指定元数据表或视图的数据库资产。不要让该资产访问业务明细、密码表或平台配置库。

1. 点「接入来源」，选数据库资产及表或视图。建议首次设置 0 分钟，先手动同步。
2. 核对读取数量，按中文简称或英文名称查找接口。打开「查看定义」核对 Skills 描述、参数和返回字段。源端状态为 0 仅表示可审核。源端公开标志、测试状态、操作类型均不能授予权限。
3. 确认接口确实只读，网关指向该接口，调用凭据在网关内管理，并能按调用主体落实字段和数据范围。缺少这些保证的接口不要注册。审核通过后指定平台英文名称并绑定已启用的查询网关，生成停用模板。当前支持 GET 和使用 POST 的只读查询。写操作不纳入首期接入。
4. 在模板目录测试并按平台规则决定是否启用。通过已有工具发布、角色授权及 Agent 绑定流程开放。模型只能经已有 MCP 授权目录发现能力，执行继续使用 API Workflow Plugin。创建候选或停用模板均不会自动发布或新增授权。
5. 调整自动同步周期。平台约每分钟检查一次到期来源。0 表示暂停。源定义变化后人工复核，按既有流程维护平台模板。不要在源端撤回后假设平台已停用。紧急撤权应直接在 Java 侧停用模板或撤销授权。

## 三种数据约定

### 标准表

在来源数据库建立下面的表，或用相同列名建立只读视图。平台不会在客户数据库建表。每个来源内部 id 必须唯一、稳定且非空。字段没有值时可以保留空列。来源与平台身份分离，同名接口可在不同来源出现，注册时需要唯一的平台英文名称。

```sql
CREATE TABLE external_api (
  id VARCHAR(180) PRIMARY KEY,
  api_id VARCHAR(128) NOT NULL,
  api_name VARCHAR(200) NOT NULL,
  description VARCHAR(2000) NOT NULL,
  params TEXT,
  response_columns TEXT,
  state INTEGER NOT NULL DEFAULT 1,
  version VARCHAR(100)
);

INSERT INTO external_api
  (id, api_id, api_name, description, params, response_columns, state, version)
VALUES
  ('001', 'example_lookup', '示例查询', '按编号查询示例记录',
   '{"type":"object","properties":{"code":{"type":"string"}},"required":["code"],"additionalProperties":false}',
   '{"type":"object","properties":{"value":{"type":"number"}}}',
   0, '1');
```

标准合约支持平面 object，字段支持 string、number、integer、boolean。声明必填字段用 required。不会把示例、默认参数、请求头或执行内容作为网关配置。列表格式可使用 LiveData 字段声明。复杂嵌套结构、约束或自定义转换建议先在受控网关与适配视图中规范化。不要在名称、描述和字段定义中放入凭据或内部地址。

### LiveData 兼容表

选择 LiveData 兼容模式和 ld_dataservice_api。物理唯一标识采用 dedup_row_id，避免重复 id 或不同组同名 API 相互覆盖。其余字段读取 api_id、api_name、description、params、response_columns、state、version。复用现有 LiveData 参数解析。重建来源时如果 dedup_row_id 会重新编号，应改用带稳定标识的关联视图。

兼容管理保留现有网关接入和手动参数同步。旧批量注册不再覆盖同名服务或网关，新生成的网关和模板均停用。原有启动时直接改写已注册契约的行为已取消。手动同步仍会更新已有契约，操作前需评审来源变更。

### 关联表或视图

主表字段可以映射到 id、name、title、description、state，另可指定 input、output、version。支持一次左等值关联，关联表的连接键需唯一。比如主表记录含 meta_id，关联表 api_meta 以 id 为键，描述映射到 related.notes。下面是发送给 POST /api/v1/api-services/external-sources 的配置示例。datasourceId 替换为已有的只读资产 ID。

```json
{
  "name": "示例系统",
  "datasourceId": "asset-id",
  "format": "MAPPED",
  "tableName": "api_registry",
  "join": {"tableName":"api_meta","localColumn":"meta_id","remoteColumn":"id"},
  "columns": {
    "id":"entry_id","name":"code","title":"label","description":"related.notes",
    "state":"publish_state","input":"related.inputs","output":"related.outputs"
  },
  "intervalMinutes": 30
}
```

仅支持简单标识符和 schema.table。不接受 SQL 片段或任意连接表达式。复杂关联、状态翻译、字段重命名请在来源视图完成。来源绑定不可在同步中被替换。未生成模板的来源可移除后重新配置，已生成模板的来源只可暂停。

## 同步和安全边界

- 每次完整扫描最多 100000 行，按来源和行标识定位候选，比较规范化定义摘要，只更新变化的候选。源端没有 CDC 或更新时间水位。10 万是保护上限，尚未完成该规模的性能验收。
- 未发布、缺失、异常条目无法注册。重复 ID、超限、查询失败回滚该批次，保留上次快照。审核时再次检查快照版本。来源状态反映上一次成功同步，无法替代执行时 Java 的权限判断。
- 平台库新增 mcp_external_source 和 mcp_external_candidate。定时任务只写候选，不能覆盖已有模板、网关、审批和权限。管理端分页每页 30 项，不将市场全量定义注入模型。OpenSearch 无需参与本次同步。
- 下游是否真正只读及能否按主体过滤数据需要管理员核验。当前勾选审核确认仅记录人工决定，不能替代目标系统的访问控制。未开放可信源自动发布。

## 221 联调记录

2026-12-19，18101 使用服务器增量编译的镜像 chatchat-mcp:market23-dev，镜像摘要前缀 2210fca8ca76。18100 未替换。回滚所需原容器 runtime-os-app-stage-mcp-1-before-market23 和启动配置备份位于服务器，配置备份目录为 /mnt/disk01/phase2-abb94/market23/backup。回滚应恢复原启动配置和容器，检查 ros-emb22 网络与健康状态，保留新增表。

使用隔离 PostgreSQL 与只读测试资产，标准视图、LiveData 兼容表和关联表分别读取 10000 条合成定义。只修改一个版本后，定时任务报告读取 10000、变更 1。浏览器验证分页、搜索、详情和审核前按钮禁用。源端未发布记录保持不可注册。清理后来源、候选和测试数据源均为零，原有 API 服务仍为 98 个。未调用客户接口，未向真实 Agent 发布测试模板。此轮不包含真实业务模型调用、生产行列权限或 MySQL 驱动兼容验收。
