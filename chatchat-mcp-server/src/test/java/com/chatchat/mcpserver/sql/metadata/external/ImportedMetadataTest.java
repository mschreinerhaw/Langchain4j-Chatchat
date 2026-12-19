package com.chatchat.mcpserver.sql.metadata.external;

import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import com.chatchat.mcpserver.sql.datasource.*;
import com.chatchat.mcpserver.sql.metadata.*;
import com.chatchat.mcpserver.search.engine.LuceneMcpSearchService;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ImportedMetadataTest {
    final DriverManagerDataSource ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    final JdbcTemplate db=new JdbcTemplate(ds);
    final SqlDatasourceConfigService assets=mock(SqlDatasourceConfigService.class);
    final DynamicJdbcDriverLoader drivers=mock(DynamicJdbcDriverLoader.class);
    final ImportedMetadataStore store=new ImportedMetadataStore(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),
        new ObjectMapper(),new MetadataInputs(assets,drivers),assets);
    final SqlDatasourceConfig asset=new SqlDatasourceConfig();
    static final String SQL="""
        insert into ld_datasource (id,name,type,status,properties,keytab) values (1,'Demo','mysql','0','private-value','private-value');
        insert into ld_rs_table (id,datasource_id,name,status,db_name,table_comment) values
         (2,1,'labels','0','db','表注释'),(3,1,'off','1','db','disabled'),(4,1,'other','0','outside','other');
        insert into ld_rs_table_column (id,table_id,name,data_type,column_comment,default_value) values
         (10,2,'label','varchar','字段备注','private-value'),(11,2,'hidden','varchar','hidden','private-value');
        """;
    @BeforeEach void setup(){
        store.init();
        asset.setId("local");asset.setName("Local");asset.setDatabaseType("mysql");asset.setEnabled(true);
        asset.setPassword("local-only");asset.setMetadataScopeValue("db");asset.setSensitiveFieldsJson("[\"hidden\"]");
        when(assets.getEnabled("local")).thenReturn(asset);
        when(assets.listEnabled()).thenReturn(List.of(asset));
    }
    String create(){
        return store.create(new ImportedMetadataStore.Config("demo","SQL",null,null,0),MetadataInputs.sql(SQL),"admin");
    }
    @Test void importsOnlySafeFieldsAndRollsBackBadLinks(){
        var id=create();
        assertFalse(store.sources(id).toString().contains("private-value"));
        assertFalse(store.search(id,"1","",1).toString().contains("private-value"));
        assertEquals(1,store.search(id,"1","字段备注",1).size());
        assertThrows(IllegalArgumentException.class,()->store.reload(id,MetadataInputs.sql(SQL.replace("(10,2","(10,99")),"admin"));
        assertEquals(3,store.search(id,"1","",1).size());
        assertThrows(IllegalArgumentException.class,()->MetadataInputs.sql("drop table ld_datasource"));
        assertThrows(IllegalArgumentException.class,()->MetadataInputs.sql(SQL.replace("表注释","password=example")));
        assertThrows(IllegalArgumentException.class,()->MetadataInputs.sql(SQL+SQL));
        store.remove(id,"admin");
        assertTrue(store.sources(id).isEmpty());
    }
    @Test void discoveryRequiresFreshBindingAndExistingVisibility() throws Exception {
        String id=create(),revision=store.list().get(0).revision();
        assertNull(store.discovery(asset));
        assertThrows(IllegalArgumentException.class,()->store.bind(id,"1",new ImportedMetadataStore.Binding("local","wrong",revision),"admin"));
        store.bind(id,"1",new ImportedMetadataStore.Binding("local","local-only",revision),"admin");
        assertEquals(1,store.discovery(asset).tables().size());
        var discovery=new SqlMetadataDiscoveryService(assets,mock(MetadataIndexService.class),mock(LuceneMcpSearchService.class));
        var f=SqlMetadataDiscoveryService.class.getDeclaredField("imports"); f.setAccessible(true); f.set(discovery,store);
        Map<String,Object> args=Map.of("contractVersion",SqlMetadataDiscoveryService.CONTRACT,"operation","DESCRIBE","assetId","local","tableName","labels");
        assertThrows(SecurityException.class,()->discovery.discover(args,x->false));
        String response=discovery.discover(args,x->true).toString();
        assertTrue(response.contains("字段备注") && response.contains("external_metadata_snapshot"),response);
        assertFalse(response.contains("hidden"));
        asset.setPassword("changed");
        assertNull(store.discovery(asset));
        asset.setPassword("local-only");
        store.reload(id,MetadataInputs.sql(SQL),"admin");
        assertNotNull(store.discovery(asset));
        store.reload(id,MetadataInputs.sql(SQL.replace("表注释","new")),"admin");
        assertNull(store.discovery(asset));
        assertThrows(IllegalArgumentException.class,()->store.bind(id,"1",new ImportedMetadataStore.Binding("local","local-only",revision),"admin"));
    }
    @Test void databaseOptionsAndAllThreeTablesFollowAssetScope() throws Exception {
        db.execute("create schema \"Chosen\"");
        for(var kind:MetadataBatch.Kind.values()){
            String cols=String.join("\" varchar, \"",kind.keys);
            db.execute("create table \"Chosen\".\""+kind.table+"\" (\""+cols+"\" varchar)");
        }
        db.execute("insert into \"Chosen\".\"ld_datasource\" values('1','source','mysql','info','0')");
        asset.setMetadataScopeValue("Chosen");
        when(drivers.createDataSource(any(),any(),any(),any())).thenReturn(ds);
        assertEquals(List.of("Chosen"),store.databases("local"));
        var config=new ImportedMetadataStore.Config("test","DB","local",Arrays.stream(MetadataBatch.Kind.values()).map(k->k.table).toList(),1,"Chosen");
        String id=store.create(config,null,"admin");
        store.schedule(id,5);
        assertEquals("Chosen",store.list().get(0).config().database());
        asset.setMetadataScopeValue("PUBLIC");
        assertThrows(IllegalArgumentException.class,()->store.reload(id,null,"admin"));
        assertEquals(1,store.list().get(0).sources());
    }

    @Test void jdbcReadsProjectedColumnsAndKeepsPreviousSnapshot() throws Exception {
        for(var kind:MetadataBatch.Kind.values()){
            String cols=String.join("\" varchar, \"",kind.keys);
            db.execute("create table \""+kind.table+"\" (\""+cols+"\" varchar)");
        }
        db.execute("insert into \"ld_datasource\" values('1','source','mysql','info','0')");
        when(drivers.createDataSource(any(),any(),any(),any())).thenReturn(ds);
        var config=new ImportedMetadataStore.Config("test","DB","local",Arrays.stream(MetadataBatch.Kind.values()).map(k->k.table).toList(),1);
        store.create(config,null,"admin");
        db.execute("drop table \"ld_rs_table_column\"");
        db.update("update mcp_meta_import set due=1");
        store.scheduled();
        assertEquals("FAILED",store.list().get(0).status());
        assertEquals(1,store.list().get(0).sources());
    }
    @Test void replacementAndRevocationNeverGrantAnotherSource(){
        String first=create(),second=create();
        var binding=new ImportedMetadataStore.Binding("local","local-only",store.list().get(0).revision());
        asset.setMetadataScopeValue("not_present");
        assertThrows(IllegalArgumentException.class,()->store.bind(first,"1",binding,"admin"));
        asset.setMetadataScopeValue("db");
        store.bind(first,"1",binding,"admin");
        assertThrows(IllegalArgumentException.class,()->store.bind(second,"1",binding,"admin"));
        store.bind(first,"1",null,"admin");
        assertNull(store.discovery(asset));
        store.bind(second,"1",binding,"admin");
        store.remove(first,"admin");
        assertNotNull(store.discovery(asset));
        store.remove(second,"admin");
        assertNull(store.discovery(asset));
    }
    @Test void jdbcSnapshotFeedsScopedLuceneDiscovery() throws Exception {
        String url=ds.getUrl();
        String user="sa",password="local-only";
        var source=new DriverManagerDataSource(url.replace("jdbc:h2:mem:","jdbc:h2:mem:source")+";DATABASE_TO_LOWER=TRUE",user,password);
        var fixture=new JdbcTemplate(source);
        for(var kind:MetadataBatch.Kind.values()){
            String cols=String.join("\" varchar, \"",kind.keys);
            fixture.execute("create table \""+kind.table+"\" (\""+cols+"\" varchar)");
        }
        fixture.execute("insert into ld_datasource values('1','demo','mysql','sample','0')");
        fixture.execute("insert into ld_rs_table(id,datasource_id,name,status,db_name,table_type) values('2','1','labels','0','db','TABLE')");
        fixture.execute("insert into ld_rs_table_column(id,table_id,name,data_type,column_comment) values "
            +"('3','2','label','varchar','unique_evidence'),('4','2','hidden','varchar','hidden_evidence')");
        var reader=new SqlDatasourceConfig();
        reader.setId("reader");reader.setJdbcUrl(source.getUrl());reader.setUsername(user);reader.setPassword(password);
        when(assets.getEnabled("reader")).thenReturn(reader);
        var inputs=new MetadataInputs(assets,new DynamicJdbcDriverLoader(new com.chatchat.tools.builtin.DatabaseToolProperties()));
        var target=new ImportedMetadataStore(db,new TransactionTemplate(new DataSourceTransactionManager(ds)),new ObjectMapper(),inputs,assets);
        var config=new ImportedMetadataStore.Config("test","DB","reader",Arrays.stream(MetadataBatch.Kind.values()).map(k->k.table).toList(),1);
        String id=target.create(config,null,"admin");
        target.bind(id,"1",new ImportedMetadataStore.Binding("local","local-only",target.list().get(0).revision()),"admin");
        var lucene=new LuceneMcpSearchService(new com.chatchat.mcpserver.search.engine.LuceneSearchProperties());
        var discovery=new SqlMetadataDiscoveryService(assets,mock(MetadataIndexService.class),lucene);
        var f=SqlMetadataDiscoveryService.class.getDeclaredField("imports");f.setAccessible(true);f.set(discovery,target);
        var result=discovery.discover(Map.of("contractVersion",SqlMetadataDiscoveryService.CONTRACT,
            "operation","SEARCH","query","unique_evidence","assetId","local"),"local"::equals);
        assertTrue(result.toString().contains("labels"),result.toString());
        assertFalse(result.toString().contains("hidden_evidence"));
        fixture.update("update ld_rs_table_column set column_comment='changed'");
        db.update("update mcp_meta_import set due=1");
        target.scheduled();
        assertNull(target.discovery(asset));
        assertEquals(1,target.search(id,"1","changed",1).size());
    }

    @Test void excelAndAccess() throws Exception {
        var access=mock(AdminMenuAccessService.class);
        var c=new ImportedMetadataController(store,access);
        assertThrows(ResponseStatusException.class,()->c.list(new MockHttpServletRequest()));
        var book=MetadataInputs.excel(MetadataInputs.template());
        assertThrows(IllegalArgumentException.class,book::validate);
    }

    @Test void singleTableBatchesPreserveParentsAndValidateBeforeCommit() throws Exception {
        var parts=SQL.split(";");
        var first=MetadataInputs.sql(parts[0]);
        first.requireOnly(MetadataBatch.Kind.SOURCE);
        assertThrows(IllegalArgumentException.class,()->MetadataInputs.sql(SQL).requireOnly(MetadataBatch.Kind.SOURCE));
        String id=store.create(new ImportedMetadataStore.Config("demo","SQL",null,null,0),first,"admin");
        store.merge(id,MetadataInputs.sql(parts[1]),"admin");
        store.merge(id,MetadataInputs.sql(parts[2]),"admin");
        var fields=new StringBuilder();
        for(int i=100;i<2100;i++)fields.append("insert into ld_rs_table_column (id,table_id,name) values (")
            .append(i).append(",2,'column_").append(i).append("');");
        store.merge(id,MetadataInputs.sql(fields.toString()),"admin");
        var saved=store.list().get(0);
        assertEquals(2002,saved.fields());
        assertEquals(3,saved.tables());
        assertThrows(IllegalArgumentException.class,()->store.merge(id,MetadataInputs.sql(parts[2].replace("(10,2","(10,999")),"admin"));
        assertEquals(saved,store.list().get(0));
        var bytes=MetadataInputs.template(MetadataBatch.Kind.TABLE);
        assertThrows(IllegalArgumentException.class,()->MetadataInputs.excel(bytes,MetadataBatch.Kind.FIELD));
        var empty=MetadataInputs.excel(bytes,MetadataBatch.Kind.TABLE);
        assertThrows(IllegalArgumentException.class,()->empty.requireOnly(MetadataBatch.Kind.TABLE));
    }
}
