# 18478 三项模板发布审核材料

以下正文来自 18478 的正式模板内容接口。资产绑定、参数 Schema 和完整指纹来自同一环境的兼容预览。三项均处于 `REVIEW_REQUIRED`，本次取证记录不包含发布人的审批。

## Docker 数据库模拟服务器

- 模板 `CHECK_DOCKER_PS_ALL`
- 资产绑定键 `ssh_host:CHECK_DOCKER_PS_ALL@cdd1fdb8-88b6-48e3-875c-ad9ee888e009`
- 完整指纹 `664d8924562c3740ca6a256c57d12533ea0e2285c9702c0fdc6c8d2402afc328`
- 对应 Agent `server_ops_assistant`
- 历史目录发布 `06d4c863-109b-4059-ac69-764b4b13c57a`

```sh
docker ps -a
```

操作范围为读取目标主机的容器清单，包含已停止的容器。模板没有可由调用方填写的命令参数。

## LiveData 测试库 223

两项发布时均指定 `db_ops_assistant`。历史目录发布为 `bbba8e73-a238-4d2b-ac68-0c23251f948c`。

### MYSQL_INNODB_STATUS

- 资产绑定键 `sql_datasource:MYSQL_INNODB_STATUS@c5c085c4-067b-4a0f-876c-e1c4f808232f`
- 完整指纹 `044ae7c3177bcf09661bb93a57e3a19cd3ff83856430cda03f35cda03d112d02`

```sql
SHOW ENGINE INNODB STATUS
```

### MYSQL_INNODB_TRX

- 资产绑定键 `sql_datasource:MYSQL_INNODB_TRX@c5c085c4-067b-4a0f-876c-e1c4f808232f`
- 完整指纹 `4404bbeb00adf57bebdaca1d6e5162a1fdc85e423e268f61867d37400516d794`

```sql
SELECT * FROM information_schema.INNODB_TRX
```

两条 SQL 均为只读，审核范围包括数据库账号可见的引擎诊断和事务元数据。

## 参数与正式发布

三个模板当前均声明 `{"type":"object","properties":{},"required":[]}`，正式调用传入空参数对象。历史记录证明各模板被编入已测试的目录，现有证据中缺少对上述完整执行修订的审批。

具备模板发布和 Agent 分配权限的审核人登录 18478 后，从现有模板发布页面核对正文、资产和完整指纹。正式发布接口为 `POST /api/v1/tool-publications/capabilities/publications`，请求字段为 `key`、`revision` 和 `agentId`。只提交上面列出的资产绑定。发布后使用 `GET /api/v1/tool-publications/capabilities/agents/{id}/tools` 核验绑定。

原始取证文件保存在隔离服务器 `/mnt/disk01/source-restore-82064d396/g001-b819cb1b9/after-restart.private.json`。SHA-256 为 `b5b2b2e1c5b85fe7eb65bc84f4695da598f1839b819222ce3bb07b22eb113991`。
