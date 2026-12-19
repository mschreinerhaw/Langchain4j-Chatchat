# 外部元数据导入与 SQL 元数据探索

平台管理员在「资产与执行模板 → 元数据导入」新增来源。只导入技术元数据，不创建连接、查询模板、授权或工具。外部目录可以独立检索。请在源端移除密码、证书和认证内容，也不要将这些信息写入名称、注释等自由文本。

## 三种入口

- 数据库同步。选择仅允许读取元数据的已启用数据库资产。填写三张表或同列名视图，可以使用 schema.table。列清单见 Excel 模板。定时周期 0 为仅手动，1 至 10080 为间隔分钟。读取失败保留上次快照，定时失败五分钟后重试。
- SQL 文件。上传含显式列名的 INSERT INTO … VALUES，UTF-8 编码，最多 5 MB。限三张约定表的字符串、整数和 NULL 字面量。平台不执行文件内容。建议仅导出所需列。
- Excel。下载模板，在三个同名工作表填入数据，保留第一行表头，长 ID 使用文本。仅支持不超过 5 MB 的 .xlsx。禁止宏、外链和数据公式。

每次都提交完整快照。来源独立，父子 ID 只在同一来源内关联。每个来源最多 1000 个数据源、20000 张表、100000 个字段，另有字符总量上限。来源数据变化时旧探索绑定清空，需重新核对。删除来源不会删除平台资产。

## 文件示例

```sql
INSERT INTO ld_datasource (id,name,type,status,description)
VALUES (101,'示例目录','mysql','0','示例数据源');
INSERT INTO ld_rs_table (id,datasource_id,name,status,db_name,table_type,table_comment)
VALUES (201,101,'sample_table','0','demo','TABLE','示例表');
INSERT INTO ld_rs_table_column (id,table_id,name,data_type,position,column_comment)
VALUES (301,201,'sample_field','varchar',1,'示例字段');
```

数据源、表的 status 为 0 表示正常，1 表示禁用。数据库同步仅投影允许的列。SQL 和表格解析也只将允许的列写入平台。排除 properties、advanced_properties、keytab、keytabName、default_value、file_expression 等配置。请勿把真实凭据写入上传文件。

## 登记与授权

1. 在「数据库资产」登记真实连接，手工输入账号密码，设置元数据范围并按现有流程测试和启用。仅有数据库名时填 demo，有库名和模式时填 demo.public。多个范围用逗号分隔。
2. 返回「元数据导入」，选择来源与数据源，预览表及字段，点击「绑定探索」。核对同类型资产和范围，重新输入已登记的密码。每个资产只能绑定一份快照。平台比较输入与已登记的凭据，导入表不保存密码。
3. SQL 元数据探索按已启用资产、调用主体授权、命名空间及表字段可见性过滤后，复用现有 Lucene 排序。来源标记为 external_metadata_snapshot。绑定期间普通探索使用导入快照。显式刷新、实时校验和 SQL 执行仍走原有资产链路。外部目录不能证明物理结构已验证，也不能授予查询权限。
4. 登录凭据、连接或可见策略变化时，原绑定指纹失效，需解除后重新核对。解除绑定后探索回到原有实采索引。未授权时不返回导入内容。

## 221 验证记录

2026-12-19，18101 从源码增量编译构建 chatchat-mcp:market29-dev（4e74f605064d），回滚镜像 chatchat-mcp:market28-dev。浏览器分别导入隔离 SQL 文件与回填的 Excel 模板，按字段注释检索、展开字段和检查密码输入，随后删除临时来源。未对现有业务资产登记绑定。

本地模块相关测试 58 项通过。221 专项测试 6 项通过，另用隔离 PostgreSQL 18 容器作为三表来源，验证 JDBC 读取、Lucene 探索、受限字段过滤和同步变更使原绑定失效。该专项使用测试资产配置和授权谓词，未验证真实租户及 OpenCode 业务调用。未连接真实 LiveData 业务库。
