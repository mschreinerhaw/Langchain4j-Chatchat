package com.chatchat.mcpserver.templatepublication.catalog;

import com.chatchat.mcpserver.api.registry.ApiServiceConfig;
import com.chatchat.mcpserver.api.registry.ApiServiceConfigService;
import com.chatchat.mcpserver.category.BusinessCategory;
import com.chatchat.mcpserver.category.BusinessCategoryService;
import com.chatchat.mcpserver.database.definition.DatabaseQueryConfigService;
import com.chatchat.mcpserver.external.ExternalMcpRegistryService;
import com.chatchat.mcpserver.external.ExternalMcpService;
import com.chatchat.mcpserver.external.ExternalMcpToolPublisher;
import com.chatchat.mcpserver.ops.command.CommandTemplateService;
import com.chatchat.mcpserver.ops.http.HttpEndpointConfigService;
import com.chatchat.mcpserver.ops.ssh.SshHostConfigService;
import com.chatchat.mcpserver.python.PythonTemplateCatalog;
import com.chatchat.mcpserver.python.PythonTemplate;
import com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfigService;
import com.chatchat.mcpserver.sql.template.SqlTemplateService;
import com.chatchat.mcpserver.authorization.McpAuthorizationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TemplateAssetCatalogServiceTest {
    @Test
    void assignmentNarrowsQueriesAndDoesNotReplaceCallerGrants() {
        var authorization=mock(McpAuthorizationService.class);
        var queries=mock(DatabaseQueryConfigService.class);
        var sources=mock(SqlDatasourceConfigService.class);
        var db=new com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig();
        db.setId("asset");
        db.setName("Source");
        db.setDatabaseType("mysql");
        when(sources.listEnabled()).thenReturn(List.of(db));
        var service=new TemplateAssetCatalogService(mock(CommandTemplateService.class),mock(SqlTemplateService.class),
            mock(HttpEndpointConfigService.class),queries,mock(ApiServiceConfigService.class),
            mock(PythonTemplateCatalog.class),mock(BusinessCategoryService.class),mock(SshHostConfigService.class),
            sources,authorization,new ObjectMapper());
        var keys=java.util.Set.of("database_query:example");
        assertThat(service.assignedTemplates(java.util.Set.of())).isEmpty();
        assertThat(service.assignedTemplates(keys)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(queries);
        when(authorization.currentCallerContext()).thenReturn(new McpAuthorizationService.CallerAuthorizationContext(
            "tenant-1","user-1","member",List.of("role-1")));
        var query=new com.chatchat.mcpserver.database.definition.DatabaseQueryConfig();
        query.setToolName("example");
        query.setDatasourceId("asset");
        when(queries.listAssigned(java.util.Set.of("example"))).thenReturn(List.of(query));
        assertThat(service.assignedTemplates(keys)).isEmpty();
        org.mockito.Mockito.verify(queries).listAssigned(java.util.Set.of("example"));
        org.mockito.Mockito.verifyNoMoreInteractions(queries);
        var grants=mock(com.chatchat.common.retrieval.ResourceAuthorizationPort.class);
        ReflectionTestUtils.setField(service,"templateAuthorization",grants);
        when(grants.allowedIds(com.chatchat.common.retrieval.ResourceAuthorizationPort.TEMPLATE,
            "tenant-1","user-1",java.util.Set.of(),keys)).thenReturn(keys);
        assertThat(service.assignedTemplates(keys)).isEmpty();
        when(authorization.callerAllows(org.mockito.ArgumentMatchers.eq("sql_query_execute"),
            org.mockito.ArgumentMatchers.notNull())).thenReturn(true);
        assertThat(service.assignedTemplates(keys)).extracting(TemplateAssetCatalogService.BoundTemplate::templateKey)
            .containsExactly("database_query:example");
        org.mockito.Mockito.verify(sources,org.mockito.Mockito.times(3)).listEnabled();
        when(sources.listEnabled()).thenReturn(List.of());
        assertThat(service.assignedTemplates(keys)).isEmpty();
        when(queries.hasManagedSource(query)).thenReturn(true);
        assertThat(service.assignedTemplates(keys)).extracting(TemplateAssetCatalogService.BoundTemplate::key)
            .containsExactly("database_query:example@asset");
        when(authorization.callerAllows(org.mockito.ArgumentMatchers.eq("sql_query_execute"),
            org.mockito.ArgumentMatchers.notNull())).thenReturn(false);
        assertThat(service.assignedTemplates(keys)).isEmpty();
    }

    @Test
    void resolvesOnlyOneRegisteredHostInTheRequestedEnvironment() {
        var hosts = mock(SshHostConfigService.class);
        var docker = new com.chatchat.mcpserver.ops.ssh.SshHostConfig();
        docker.setId("docker"); docker.setName("Docker 数据库模拟服务器"); docker.setEnvironment("DEV");
        var other = new com.chatchat.mcpserver.ops.ssh.SshHostConfig();
        other.setId("other"); other.setName("另一台测试服务器"); other.setEnvironment("DEV");
        when(hosts.listEnabled()).thenReturn(List.of(docker, other));
        var service = new TemplateAssetCatalogService(mock(CommandTemplateService.class), mock(SqlTemplateService.class),
            mock(HttpEndpointConfigService.class), mock(DatabaseQueryConfigService.class), mock(ApiServiceConfigService.class),
            mock(PythonTemplateCatalog.class), mock(BusinessCategoryService.class), hosts,
            mock(SqlDatasourceConfigService.class), mock(McpAuthorizationService.class), new ObjectMapper());
        assertThat(service.namedSshTarget(null, "dev", "分析 Docker 数据库模拟服务器管理的镜像")).containsExactly("docker");
        assertThat(service.namedSshTarget(null, "DEV", "分析 Docker 数据库模拟服务器和另一台测试服务器")).isEmpty();
        assertThat(service.namedSshTarget("另一台测试服务器", "PROD", null)).isEmpty();
    }

    @Test
    void studioQueryFamilyPreservesIdentityAndRequiresPublishedCompatibleEnabledSource() {
        var sql = mock(SqlTemplateService.class);
        var sources = mock(SqlDatasourceConfigService.class);
        var template = new com.chatchat.mcpserver.sql.template.SqlTemplateConfig();
        template.setCode("STUDIO_A"); template.setTitle("Studio query");
        template.setPublicationGroupId("group-a"); template.setPublicationState("PUBLISHED");
        template.setDatasourceId("source-a"); template.setAuthorTenantId("tenant-a");
        var source = new com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig();
        source.setId("source-a"); source.setDatabaseType("mysql");
        when(sql.listEnabled()).thenReturn(List.of(template));
        when(sources.listEnabled()).thenReturn(List.of(source));
        when(sql.isCompatible(template, source)).thenReturn(true);
        var service = new TemplateAssetCatalogService(mock(CommandTemplateService.class), sql,
            mock(HttpEndpointConfigService.class), mock(DatabaseQueryConfigService.class), mock(ApiServiceConfigService.class),
            mock(PythonTemplateCatalog.class), mock(BusinessCategoryService.class), mock(SshHostConfigService.class),
            sources, mock(McpAuthorizationService.class), new ObjectMapper());
        assertThat(service.listEnabled()).singleElement().satisfies(asset -> {
            assertThat(asset.key()).isEqualTo("sql_datasource:STUDIO_A");
            assertThat(asset.queryFamily()).isEqualTo("relational");
        });
        when(sql.isCompatible(template, source)).thenReturn(false);
        assertThat(service.listEnabled()).isEmpty();
        when(sql.isCompatible(template, source)).thenReturn(true);
        template.setPublicationState("DRAFT");
        assertThat(service.listEnabled()).isEmpty();
        template.setPublicationState("PUBLISHED");
        when(sources.listEnabled()).thenReturn(List.of());
        assertThat(service.listEnabled()).isEmpty();
    }
    @Test
    void newNullableAuthorColumnsDoNotChangeLegacySqlRevision() {
        var mapper=new ObjectMapper();var sql=mock(SqlTemplateService.class);var row=new com.chatchat.mcpserver.sql.template.SqlTemplateConfig();row.setId("legacy");row.setCode("LEGACY");row.setTitle("Legacy SQL");row.setSqlTemplate("SELECT 1");row.setEnabled(true);row.setParameterSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        when(sql.listEnabled()).thenReturn(List.of(row));
        var service=new TemplateAssetCatalogService(mock(CommandTemplateService.class),sql,mock(HttpEndpointConfigService.class),mock(DatabaseQueryConfigService.class),mock(ApiServiceConfigService.class),mock(PythonTemplateCatalog.class),mock(BusinessCategoryService.class),mock(SshHostConfigService.class),mock(SqlDatasourceConfigService.class),mock(McpAuthorizationService.class),mapper);
        var template=service.listEnabled().get(0);var datasource=new com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig();datasource.setId("db");datasource.setName("Db");datasource.setJdbcUrl("jdbc:h2:mem:legacy");
        var oldDefinition=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(row);
        oldDefinition.remove(List.of("publicationGroupId","publicationVersion","authorTenantId","authorId","publicationState","publicationLock","authoringSourceJson","sqlTestEvidenceJson","releasedCapabilityId","draftRequestDigest"));
        var binding=java.util.Map.<String,Object>of("datasourceId","db","template","LEGACY","permissionLevel","read");
        TemplateAssetCatalogService.BoundTemplate before=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",template,"db","Db","sql_query_execute",binding,new Object[]{oldDefinition,datasource});
        TemplateAssetCatalogService.BoundTemplate after=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",template,"db","Db","sql_query_execute",binding,new Object[]{row,datasource});
        assertThat(after.revision()).isEqualTo(before.revision());
        var reordered = new java.util.LinkedHashMap<String, Object>();
        binding.keySet().stream().sorted().forEach(key -> reordered.put(key, binding.get(key)));
        var reversed = new java.util.LinkedHashMap<String, Object>();
        binding.keySet().stream().sorted(java.util.Comparator.reverseOrder()).forEach(key -> reversed.put(key, binding.get(key)));
        TemplateAssetCatalogService.BoundTemplate sortedRevision = ReflectionTestUtils.invokeMethod(service, "bound",
            template, "db", "Db", "sql_query_execute", reordered, new Object[]{row, datasource});
        TemplateAssetCatalogService.BoundTemplate reversedRevision = ReflectionTestUtils.invokeMethod(service, "bound",
            template, "db", "Db", "sql_query_execute", reversed, new Object[]{row, datasource});
        assertThat(sortedRevision.revision()).isEqualTo(reversedRevision.revision());
        assertThat(sortedRevision.legacyRevision()).isNotEqualTo(reversedRevision.legacyRevision());
        assertThat(sortedRevision.matchesRevision(sortedRevision.legacyRevision())).isTrue();
        row.setParameterSchemaJson("{\"properties\":{}, \"type\":\"object\"}");
        TemplateAssetCatalogService.BoundTemplate reorderedSchema = ReflectionTestUtils.invokeMethod(service, "bound",
            template, "db", "Db", "sql_query_execute", reordered, new Object[]{row, datasource});
        assertThat(reorderedSchema.revision()).isEqualTo(sortedRevision.revision());
        row.setParameterSchemaJson("{\"properties\":{}, \"type\":\"object\", \"additionalProperties\":false}");
        TemplateAssetCatalogService.BoundTemplate modifiedSchema = ReflectionTestUtils.invokeMethod(service, "bound",
            template, "db", "Db", "sql_query_execute", reordered, new Object[]{row, datasource});
        assertThat(modifiedSchema.revision()).isNotEqualTo(sortedRevision.revision());
    }
    @Test
    void studioSqlRevisionIgnoresMapOrderAndMutableLifecycleMetadata() {
        var sql=mock(SqlTemplateService.class);
        var row=new com.chatchat.mcpserver.sql.template.SqlTemplateConfig();row.setId("revision");row.setCode("STUDIO_REVISION");row.setTitle("Controlled SQL");row.setSqlTemplate("SELECT 1");row.setEnabled(true);row.setPublicationGroupId("group");row.setPublicationVersion(1);row.setAuthorTenantId("tenant");row.setAuthorId("author");row.setPublicationState("PUBLISHED");row.setParameterSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        when(sql.listEnabled()).thenReturn(List.of(row));
        var service=new TemplateAssetCatalogService(mock(CommandTemplateService.class),sql,mock(HttpEndpointConfigService.class),mock(DatabaseQueryConfigService.class),mock(ApiServiceConfigService.class),mock(PythonTemplateCatalog.class),mock(BusinessCategoryService.class),mock(SshHostConfigService.class),mock(SqlDatasourceConfigService.class),mock(McpAuthorizationService.class),new ObjectMapper());
        var asset=new TemplateAssetCatalogService.TemplateAsset("sql_datasource:STUDIO_REVISION","sql_datasource","STUDIO_REVISION","Controlled SQL","","","","",java.util.Map.of()).withQueryFamily("relational");var datasource=new com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig();datasource.setId("db");datasource.setName("Db");datasource.setJdbcUrl("jdbc:h2:mem:revision");
        var firstBinding=new java.util.LinkedHashMap<String,Object>();firstBinding.put("datasourceId","db");firstBinding.put("template",row.getCode());firstBinding.put("permissionLevel","read");firstBinding.put("sqlRevisionId",row.getId());
        var secondBinding=new java.util.LinkedHashMap<String,Object>();secondBinding.put("sqlRevisionId",row.getId());secondBinding.put("permissionLevel","read");secondBinding.put("template",row.getCode());secondBinding.put("datasourceId","db");
        TemplateAssetCatalogService.BoundTemplate first=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",asset,"db","Db","sql_query_execute",firstBinding,new Object[]{row,datasource});
        TemplateAssetCatalogService.BoundTemplate legacyFamily=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",asset.withQueryFamily(null),"db","Db","sql_query_execute",firstBinding,new Object[]{row,datasource});
        assertThat(first.revision()).isEqualTo(legacyFamily.revision());
        row.setPublicationLock(99L);row.setReleasedCapabilityId("new-release");row.setSqlTestEvidenceJson("{\"success\":true}");
        TemplateAssetCatalogService.BoundTemplate second=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",asset,"db","Db","sql_query_execute",secondBinding,new Object[]{row,datasource});
        assertThat(second.revision()).isEqualTo(first.revision());
        row.setSqlTemplate("SELECT 2");
        TemplateAssetCatalogService.BoundTemplate changed=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"bound",asset,"db","Db","sql_query_execute",secondBinding,new Object[]{row,datasource});
        assertThat(changed.revision()).isNotEqualTo(first.revision());
    }

    @Test
    void databaseFamiliesFollowCurrentCentralDatasourceType() {
        var queries = mock(DatabaseQueryConfigService.class);
        var datasources = mock(SqlDatasourceConfigService.class);
        var query = new com.chatchat.mcpserver.database.definition.DatabaseQueryConfig();
        query.setToolName("graph_query"); query.setTitle("Graph"); query.setDatasourceId("graph"); query.setDatabaseType("mysql");
        var asset = new com.chatchat.mcpserver.sql.datasource.SqlDatasourceConfig();
        asset.setId("graph"); asset.setDatabaseType("neo4j"); asset.setDriverClass("neo4j-http"); asset.setJdbcUrl("bolt://localhost:7687");
        when(queries.listEnabled()).thenReturn(List.of(query)); when(datasources.listEnabled()).thenReturn(List.of(asset));
        var service = new TemplateAssetCatalogService(mock(CommandTemplateService.class), mock(SqlTemplateService.class),
            mock(HttpEndpointConfigService.class), queries, mock(ApiServiceConfigService.class), mock(PythonTemplateCatalog.class),
            mock(BusinessCategoryService.class), mock(SshHostConfigService.class), datasources,
            mock(McpAuthorizationService.class), new ObjectMapper());
        assertThat(service.listEnabled()).singleElement().satisfies(template -> assertThat(template.queryFamily()).isEqualTo("neo4j"));
        asset.setDatabaseType("elasticsearch"); asset.setDriverClass("elasticsearch-http");
        assertThat(service.listEnabled()).singleElement().satisfies(template -> assertThat(template.queryFamily()).isEqualTo("elasticsearch"));
    }

    @Test
    void callerDiscoveryUsesEffectiveCallerPolicyWithoutPublicationBindings() {
        var authorization = mock(McpAuthorizationService.class);
        var sql = mock(SqlTemplateService.class);
        var allowed = new com.chatchat.mcpserver.sql.template.SqlTemplateConfig();
        allowed.setCode("METRICS_ALLOWED"); allowed.setTitle("Metrics");
        var denied = new com.chatchat.mcpserver.sql.template.SqlTemplateConfig();
        denied.setCode("METRICS_DENIED"); denied.setTitle("Denied metrics");
        when(sql.listEnabled()).thenReturn(List.of(allowed, denied));
        var service = new TemplateAssetCatalogService(
            mock(CommandTemplateService.class), sql, mock(HttpEndpointConfigService.class),
            mock(DatabaseQueryConfigService.class), mock(ApiServiceConfigService.class), mock(PythonTemplateCatalog.class),
            mock(BusinessCategoryService.class), mock(SshHostConfigService.class), mock(SqlDatasourceConfigService.class),
            authorization, new ObjectMapper());
        when(authorization.currentCallerContext()).thenReturn(new McpAuthorizationService.CallerAuthorizationContext(
            "tenant-1", "user-1", "member", List.of("role-1")));
        when(authorization.callerAllows("METRICS_ALLOWED", null)).thenReturn(true);
        when(authorization.currentCallerContext()).thenReturn(new McpAuthorizationService.CallerAuthorizationContext(
            "tenant-1", "user-1", "member", List.of()));
        assertThat(service.listAuthorizedForCallerAndType("sql_datasource"))
            .extracting(TemplateAssetCatalogService.TemplateAsset::templateId).containsExactly("METRICS_ALLOWED");
        when(authorization.callerAllows("METRICS_ALLOWED", null)).thenReturn(false);
        assertThat(service.listAuthorizedForCallerAndType("sql_datasource")).isEmpty();
        when(authorization.currentCallerContext()).thenReturn(null);
        assertThat(service.listAuthorizedForCallerAndType("sql_datasource")).isEmpty();
    }
    @Test
    void exposesCanonicalBusinessCategoryForTemplateFiltering() {
        CommandTemplateService commands = mock(CommandTemplateService.class);
        SqlTemplateService sql = mock(SqlTemplateService.class);
        HttpEndpointConfigService http = mock(HttpEndpointConfigService.class);
        DatabaseQueryConfigService databaseQueries = mock(DatabaseQueryConfigService.class);
        ApiServiceConfigService apis = mock(ApiServiceConfigService.class);
        PythonTemplateCatalog pythonTemplates = mock(PythonTemplateCatalog.class);
        BusinessCategoryService categories = mock(BusinessCategoryService.class);
        SshHostConfigService sshHosts = mock(SshHostConfigService.class);
        SqlDatasourceConfigService datasources = mock(SqlDatasourceConfigService.class);
        McpAuthorizationService authorization = mock(McpAuthorizationService.class);
        when(commands.listEnabled()).thenReturn(List.of());
        when(sql.listEnabled()).thenReturn(List.of());
        when(http.listEnabled()).thenReturn(List.of());
        when(databaseQueries.listEnabled()).thenReturn(List.of());
        when(pythonTemplates.listPublished()).thenReturn(List.of());
        when(sshHosts.listEnabled()).thenReturn(List.of());
        when(datasources.listEnabled()).thenReturn(List.of());

        BusinessCategory category = new BusinessCategory();
        category.setId("category-customer");
        category.setCode("customer_service");
        category.setName("客户服务");
        when(categories.listEnabled()).thenReturn(List.of(category));
        ApiServiceConfig api = new ApiServiceConfig();
        api.setId("api-1");
        api.setToolName("customer_profile_query");
        api.setTitle("客户画像查询");
        api.setCategoryId(category.getId());
        api.setBusinessGroup("legacy_customer_group");
        api.setInputSchemaJson("{\"type\":\"object\",\"required\":[\"customer_id\"]}");
        api.setEnabled(true);
        when(apis.listEnabled()).thenReturn(List.of(api));

        TemplateAssetCatalogService service = new TemplateAssetCatalogService(
            commands, sql, http, databaseQueries, apis, pythonTemplates, categories, sshHosts, datasources,
            authorization, new ObjectMapper());

        assertThat(service.listEnabled()).singleElement().satisfies(asset -> {
            assertThat(asset.businessCategoryCode()).isEqualTo("customer_service");
            assertThat(asset.parameterSchema()).containsEntry("type", "object");
            assertThat(asset.parameterSchema().get("required")).isEqualTo(List.of("customer_id"));
            assertThat(asset.businessCategoryName()).isEqualTo("客户服务");
        });

        when(authorization.roles(null)).thenReturn(List.of(new McpAuthorizationService.RoleView(
            "role-1", "tenant-1", "CUSTOMER", "客户人员", "BUSINESS", "ACTIVE")));
        when(authorization.roleAllows("role-1", "tenant-1", "customer_profile_query", null))
            .thenReturn(true);
        assertThat(service.listAuthorizedForRole("role-1"))
            .extracting(TemplateAssetCatalogService.TemplateAsset::templateId)
            .containsExactly("customer_profile_query");

        PythonTemplate ownTemplate = pythonTemplate("python-1", "tenant-1", "Sales analysis");
        PythonTemplate otherTenantTemplate = pythonTemplate("python-2", "tenant-2", "Hidden analysis");
        when(pythonTemplates.listPublished()).thenReturn(List.of(ownTemplate, otherTenantTemplate));
        when(authorization.roleAllows("role-1", "tenant-1", "python_analysis_query", null))
            .thenReturn(true);

        assertThat(service.listAuthorizedForRoleAndType("role-1", TemplateAssetCatalogService.PYTHON))
            .extracting(TemplateAssetCatalogService.TemplateAsset::templateId)
            .containsExactly("python-1");

        ExternalMcpRegistryService external = mock(ExternalMcpRegistryService.class);
        ExternalMcpService partner = new ExternalMcpService();
        partner.setId("partner-1");
        partner.setName("集团服务");
        partner.setEnabled(true);
        when(external.list()).thenReturn(List.of(partner));
        when(external.parentAssetType(partner)).thenReturn(TemplateAssetCatalogService.API);
        when(external.templates(partner)).thenReturn(List.of(
            new ExternalMcpRegistryService.ToolTemplate("read_data", "远端查询", "说明",
                Map.of("type", "object", "properties", Map.of()), true)));
        ReflectionTestUtils.setField(service, "externalMcpRegistry", external);
        String published = ExternalMcpToolPublisher.publishedName("partner-1", "read_data");
        when(authorization.roleAllows("role-1", "tenant-1", published, null)).thenReturn(true);
        assertThat(service.listEnabledForType(TemplateAssetCatalogService.API))
            .extracting(TemplateAssetCatalogService.TemplateAsset::templateId)
            .contains(published);
        assertThat(service.listAuthorizedForRoleAndType("role-1", TemplateAssetCatalogService.API))
            .extracting(TemplateAssetCatalogService.TemplateAsset::templateId)
            .contains(published);
    }

    private PythonTemplate pythonTemplate(String id, String tenantId, String name) {
        PythonTemplate template = new PythonTemplate();
        template.setId(id);
        template.setTenantId(tenantId);
        template.setTemplateName(name);
        template.setDescription(name);
        template.setDomain("analytics");
        return template;
    }
}
