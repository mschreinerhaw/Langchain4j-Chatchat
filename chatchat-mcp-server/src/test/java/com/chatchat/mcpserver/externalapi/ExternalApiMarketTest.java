package com.chatchat.mcpserver.externalapi;

import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import com.chatchat.mcpserver.api.registry.*;
import com.chatchat.mcpserver.livedata.LivedataApiConfigMapper;
import com.chatchat.mcpserver.ops.http.*;
import com.chatchat.mcpserver.sql.datasource.*;
import com.chatchat.tools.builtin.DynamicJdbcDriverLoader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExternalApiMarketTest {
    final DriverManagerDataSource data=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    final JdbcTemplate db=new JdbcTemplate(data);
    final ApiServiceConfigService services=mock(ApiServiceConfigService.class);
    final HttpEndpointConfigService gateways=mock(HttpEndpointConfigService.class);
    final ObjectMapper json=new ObjectMapper();
    ExternalApiMarket market;
    final ExternalApiSource source=new ExternalApiSource("demo","ds","apis",ExternalApiSource.Format.STANDARD,null,null,1);

    @BeforeEach void setup() {
        var assets=mock(SqlDatasourceConfigService.class);
        var driver=mock(DynamicJdbcDriverLoader.class);
        var asset=new SqlDatasourceConfig();
        asset.setJdbcUrl("jdbc:unused");
        when(assets.getEnabled("ds")).thenReturn(asset);
        when(driver.createDataSource(any(),any(),any(),any())).thenReturn(data);
        market=new ExternalApiMarket(db,new TransactionTemplate(new DataSourceTransactionManager(data)),json,
            new ExternalApiReader(assets,driver),new ExternalApiContract(json,new LivedataApiConfigMapper(json,null)),services,gateways);
        market.init();
        db.execute("""
            create table apis(dedup_row_id bigint,id bigint,api_id varchar,api_name varchar,description varchar,
                state int,params varchar,response_columns varchar,version varchar,is_public int,sql_content varchar)
            """);
        db.update("insert into apis values(1,42,'quote','行情','只读行情',0,?,?,'1',0,'never execute')",
            "[{\"key\":\"ticker\",\"name\":\"代码\",\"required\":true}]","[{\"name\":\"price\",\"type\":\"double\"}]");
    }

    @Test void sqlSourceUsesSelectedSchemaAndAliasesAcrossScheduledAndManualSync() {
        String sql="SELECT a.api_name, a.state, b.description, a.id AS id, a.api_id, a.params, a.response_columns "
            +"FROM apis a LEFT JOIN apis b ON a.id=b.id WHERE a.state=0 ORDER BY a.id;";
        var source=new ExternalApiSource("SQL","ds",null,ExternalApiSource.Format.SQL,null,null,5,"PUBLIC",sql);
        var id=market.add(source,"admin");
        assertEquals(sql,market.sources().get(0).config().querySql());
        market.poll();
        var item=market.list(id,"quo",1).items().get(0);
        assertEquals("REVIEW",item.status());
        assertTrue(market.detail(id,item.id(),item.revision()).input().at("/properties/ticker").isObject());
        assertEquals(0,market.sync(id,"admin",false).changed());
    }

    @Test void rejectsUnsafeSqlAndInvalidResultColumns() {
        for(String sql:List.of("","delete from apis","select * from apis; delete from apis",
                "select * from other.apis","select * into copy from apis","select * from apis for update",
                "select dangerous() from apis","select * from apis where id in (select id from other.apis)"))
            assertThrows(IllegalArgumentException.class,()->ExternalApiQuery.compile(sql,""),sql);
        for(String sql:List.of("select id from apis","select id,id,api_id,api_name,description,state from apis")){
            var id=market.add(new ExternalApiSource("SQL","ds",null,ExternalApiSource.Format.SQL,null,null,0,"PUBLIC",sql),"admin");
            assertThrows(IllegalStateException.class,()->market.sync(id,"admin",false));
        }
    }

    @Test void scheduledImportIsIsolatedAndAtomic() {
        var id=market.add(source,"admin");
        market.poll();
        var item=market.list(id,"quo",1).items().get(0);
        assertEquals("REVIEW",item.status());
        var detail=market.detail(id,item.id(),item.revision());
        assertTrue(detail.input().at("/properties/ticker").isObject());
        assertTrue(detail.output().at("/properties/price").isObject());
        assertFalse(detail.toString().contains("never execute"));
        assertEquals(0,market.sync(id,"admin",false).changed());
        db.update("update apis set description='changed'");
        db.update("insert into apis select * from apis");
        assertThrows(IllegalStateException.class,()->market.sync(id,"admin",false));
        assertEquals("FAILED",market.sources().get(0).result());
        assertEquals(item,market.list(id,"",1).items().get(0));
        market.schedule(id,0,"admin");
        db.update("delete from apis");
        market.poll();
        assertEquals(1,market.sync(id,"admin",false).missing());
        assertEquals("MISSING",market.list(id,"",1).items().get(0).status());
        assertThrows(RuntimeException.class,()->market.detail(id,item.id(),item.revision()));
        verifyNoInteractions(services,gateways);
    }

    @Test void selectedDatabaseControlsManualAndScheduledApiReads() {
        db.execute("create schema IMPORT_DB");
        db.execute("create table IMPORT_DB.ld_dataservice_api as select * from apis");
        db.update("update IMPORT_DB.ld_dataservice_api set api_id='selected_only'");
        var input=new ExternalApiSource("selection","ds","ld_dataservice_api",ExternalApiSource.Format.LIVEDATA,null,null,1,"IMPORT_DB");
        String id=market.add(input,"admin");
        assertEquals(1,market.sync(id,"admin",false).received());
        assertEquals("IMPORT_DB",market.sources().get(0).config().database());
        assertEquals("selected_only",market.list(id,"",1).items().get(0).name());
        db.update("update IMPORT_DB.ld_dataservice_api set api_id='scheduled'");
        db.update("update mcp_external_source set next_due=1");
        market.poll();
        assertEquals("scheduled",market.list(id,"",1).items().get(0).name());
        assertThrows(IllegalArgumentException.class,()->new ExternalApiSource("bad","ds","other.apis",
            ExternalApiSource.Format.STANDARD,null,null,0,"IMPORT_DB"));
    }

    @Test void legacyRowsUsePhysicalIdentityAndNeverAutoEnable() {
        db.update("insert into apis select 2,id,api_id,api_name,description,1,params,response_columns,version,0,null from apis");
        String id=market.add(new ExternalApiSource("old","ds","apis",ExternalApiSource.Format.LIVEDATA,null,null,0),"admin");
        assertEquals(2,market.sync(id,"admin",false).changed());
        var page=market.list(id,"",1);
        assertEquals(2,page.total());
        var item=page.items().stream().filter(i->i.status().equals("UNPUBLISHED")).findFirst().orElseThrow();
        assertThrows(IllegalArgumentException.class,()->market.register(id,item.id(),
            new ExternalApiMarket.Review(item.revision(),"gateway","quote",true),"admin"));
        verifyNoInteractions(services,gateways);
    }

    @Test void joinsOnlyAllowExplicitIdentifiers() {
        db.execute("create table labels(ref bigint,label varchar)");
        db.execute("insert into labels values(42,'关联说明')");
        var join=new ExternalApiSource.Join("labels","id","ref");
        var mapped=new ExternalApiSource("joined","ds","apis",ExternalApiSource.Format.MAPPED,
            Map.of("id","id","name","api_id","title","api_name","description","related.label","state","state"),join,0);
        String id=market.add(mapped,"admin");
        market.sync(id,"admin",false);
        var item=market.list(id,"",1).items().get(0);
        assertEquals("关联说明",market.detail(id,item.id(),item.revision()).description());
        assertThrows(IllegalArgumentException.class,()->new ExternalApiSource("x","ds","apis; drop table apis",
            ExternalApiSource.Format.STANDARD,null,null,0));
        assertThrows(IllegalArgumentException.class,()->new ExternalApiSource("x","ds","apis",
            ExternalApiSource.Format.MAPPED,mapped.columns(),new ExternalApiSource.Join("labels","id","ref or true"),0));
    }

    @Test void draftPinnedToRevisionAndNeverUpdatedBySync() {
        String id=market.add(source,"admin");
        market.sync(id,"admin",false);
        var old=market.list(id,"",1).items().get(0);
        db.update("update apis set version='2'");
        market.sync(id,"admin",false);
        assertThrows(RuntimeException.class,()->market.register(id,old.id(),
            new ExternalApiMarket.Review(old.revision(),"g","tool",true),"admin"));
        var item=market.list(id,"",1).items().get(0);
        var gateway=new HttpEndpointConfig();
        gateway.setId("g"); gateway.setEnabled(true); gateway.setSharedGateway(true);
        when(gateways.getById("g")).thenReturn(gateway);
        when(services.createExternalDraft(any())).thenAnswer(i->{
            ApiServiceConfig draft=i.getArgument(0);
            assertFalse(draft.isEnabled());assertEquals("g",draft.getGatewayId());
            assertEquals("/tool",draft.getUrlTemplate());assertEquals("POST",draft.getMethod());assertNull(draft.getHeadersJson());
            draft.setId("new");return draft;
        });
        var review=new ExternalApiMarket.Review(item.revision(),"g","tool",true,"POST","/tool","{}");
        assertEquals("new",market.register(id,item.id(),review,"admin"));
        var captured=org.mockito.ArgumentCaptor.forClass(ApiServiceConfig.class);
        verify(services).createExternalDraft(captured.capture());
        var guard=new ExternalApiReview(db);
        assertTrue(guard.reviewed(captured.getValue(),gateway));
        captured.getValue().setUrlTemplate("/other");
        assertThrows(SecurityException.class,()->guard.reviewed(captured.getValue(),gateway));
        captured.getValue().setUrlTemplate("/tool");
        gateway.setUrlTemplate("https://changed.invalid");
        assertThrows(SecurityException.class,()->guard.reviewed(captured.getValue(),gateway));
        assertThrows(SecurityException.class,()->guard.reviewed(captured.getValue(),null));
        assertThrows(IllegalArgumentException.class,()->market.register(id,item.id(),review,"admin"));
        db.update("update apis set description='updated'");
        market.sync(id,"admin",false);
        assertTrue(market.list(id,"",1).items().get(0).changed());
        assertThrows(IllegalStateException.class,()->market.remove(id,"admin"));
        guard.detach("new");
        assertNull(market.list(id,"",1).items().get(0).serviceId());
        verifyNoMoreInteractions(services);
    }

    @Test void missingSkillsTextPreservesIdentityButCannotRegister() {
        db.update("update apis set api_id='example.v2',description=null");
        var id=market.add(source,"admin");
        market.sync(id,"admin",false);
        var item=market.list(id,"example.v2",1).items().get(0);
        assertEquals("INCOMPLETE",item.status());
        assertThrows(IllegalArgumentException.class,()->market.register(id,item.id(),
            new ExternalApiMarket.Review(item.revision(),"g","tool",true),"admin"));
    }

    @Test void invalidAndCredentialFieldsNeverEnterCandidateDescriptions() {
        String id=market.add(source,"admin");
        for(String bad:List.of("not-json","[{\"key\":\"access_token\"}]","{\"properties\":[],\"type\":\"object\"}")) {
            db.update("update apis set params=?",bad);
            assertEquals(1,market.sync(id,"admin",false).invalid());
            assertEquals("INVALID",market.list(id,"",1).items().get(0).status());
        }
    }

    @Test void inboxIsScopedAtomicAndVisibleOnlyAfterSync() throws Exception {
        var push=new ExternalApiSource("system",null,null,ExternalApiSource.Format.PUSH,null,null,0);
        String id=market.add(push,"admin"), other=market.add(push,"admin");
        var rows=json.readTree("""
            [{"id":1,"api_id":"lookup","api_name":"Lookup","description":"Read","state":0,
              "params":{"type":"object","properties":{}},"version":"v1"}]
            """);
        assertThrows(IllegalArgumentException.class,()->market.receive(market.add(source,"admin"),rows,"admin"));
        assertThrows(IllegalArgumentException.class,()->market.schedule(id,1,"admin"));
        assertEquals(1,market.receive(id,rows,"admin"));
        assertEquals(0,market.list(id,"",1).total());
        assertEquals(0,market.sync(other,"admin",false).received());
        assertEquals(1,market.sync(id,"admin",false).changed());
        assertEquals("v1",market.list(id,"",1,"available").items().get(0).version());
        market.receive(id,rows,"admin");
        assertEquals(0,market.sync(id,"admin",false).changed());
        var batch=json.createArrayNode();
        batch.addObject().put("id",1).put("api_id","lookup").put("api_name","Lookup").put("state",1);
        batch.add(batch.get(0));
        assertThrows(IllegalArgumentException.class,()->market.receive(id,batch,"admin"));
        assertEquals(0,market.sync(id,"admin",false).changed());
        batch.remove(1);
        market.receive(id,batch,"admin");
        assertEquals(1,market.sync(id,"admin",false).changed());
        assertEquals(1,market.list(id,"",1,"blocked").total());
        assertEquals(0,market.list(id,"",1,"registered").total());
        market.remove(id,"admin");
        assertEquals(0,db.queryForObject("select count(*) from mcp_external_inbox",Integer.class));
        verifyNoInteractions(services,gateways);
    }

    @Test void ddlValuesRoundTripAndDoNotExecute() {
        String ddl="CREATE TABLE external_api(id bigint,api_id varchar(80),api_name varchar(80),description text,state int);";
        assertThrows(IllegalArgumentException.class,()->ExternalApiSql.parse(ddl));
        assertThrows(IllegalArgumentException.class,()->ExternalApiSql.parse("DROP TABLE apis"));
        assertThrows(IllegalArgumentException.class,()->ExternalApiSql.parse(ddl+"insert into external_api values (1,'x','X',current_user(),0)"));
        var rows=ExternalApiSql.parse(ddl+"insert into external_api values (1234567890123456789,'abc','标题','A''s',0),(2,'def','测试','a',1)");
        assertEquals(2,rows.size());
        assertEquals("A's",rows.get(0).get("description").asText());
        String id=market.importRows(null,"ddl",ExternalApiSource.Format.DDL,rows,"admin").source();
        assertEquals(0,market.list(id,"",1).total());
        assertEquals(2,market.sync(id,"admin",false).changed());
        var excel=ExternalApiWorkbook.read(market.export(id,"admin"));
        assertTrue(excel.toString().contains("1234567890123456789"));
        market.importRows(id,null,ExternalApiSource.Format.EXCEL,excel,"admin");
        assertEquals(0,market.sync(id,"admin",false).changed());
        assertEquals(1,market.list(id,"",1,"available").total());
        assertEquals(1,market.list(id,"",1,"blocked").total());
        assertThrows(IllegalArgumentException.class,()->market.importRows(null,"bad",ExternalApiSource.Format.EXCEL,
            json.createArrayNode().addObject().put("id",1),"admin"));
        assertEquals(1,market.sources().size());
        verifyNoInteractions(services,gateways);
    }

    @Test void workbookTemplateRejectsFormulasAndImportsText() throws Exception {
        byte[] template=ExternalApiWorkbook.write(append->{});
        try (var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
            var line=book.getSheetAt(0).createRow(1);
            line.createCell(0).setCellValue("001");
            line.createCell(1).setCellValue("query");
            line.createCell(2).setCellValue("查询");
            line.createCell(3).setCellValue("说明");
            line.createCell(4).setCellValue(0);
            var out=new java.io.ByteArrayOutputStream();
            book.write(out);
            var rows=ExternalApiWorkbook.read(out.toByteArray());
            assertEquals("001",rows.get(0).get("id").asText());
            var id=market.importRows(null,"Excel",ExternalApiSource.Format.EXCEL,rows,"admin").source();
            assertEquals(1,market.sync(id,"admin",false).received());
            line.getCell(3).setCellFormula("1+1");
            out.reset();
            book.write(out);
            assertThrows(IllegalArgumentException.class,()->ExternalApiWorkbook.read(out.toByteArray()));
        }
        assertEquals(1,ExternalApiSql.parse("insert into a (id,api_id,api_name,description,state) values (1,'a','b','c',0)").size());
    }

    @Test void tenThousandRowsPageAndApplyOnlyOneRevisionChange() {
        db.execute("delete from apis");
        db.execute("""
            insert into apis(id,api_id,api_name,description,state,version)
            select x,concat('api_',x),'title','skill',0,'v1' from system_range(1,10000)
            """);
        String id=market.add(source,"admin");
        assertEquals(new ExternalApiMarket.Stats(10000,10000,0,0),market.sync(id,"admin",false));
        var page=market.list(id,"",334);
        assertEquals(10000,page.total());
        assertEquals(10,page.items().size());
        db.update("update apis set version='v2' where id=5000");
        assertEquals(new ExternalApiMarket.Stats(10000,1,0,0),market.sync(id,"admin",false));
        assertEquals(1,market.list(id,"api_5000",1).total());
        market.remove(id,"admin");
        assertTrue(market.sources().isEmpty());
        assertEquals(0,market.list(id,"",1).total());
        verifyNoInteractions(services,gateways);
    }

    @Test void nonAdministratorCannotListOrBindSources() {
        var auth=mock(AdminMenuAccessService.class);
        var req=new MockHttpServletRequest();
        when(auth.enabled(req)).thenReturn(true);
        when(auth.username(req)).thenReturn("operator");
        var controller=new ExternalApiController(market,auth);
        assertThrows(ResponseStatusException.class,()->controller.sources(req));
        assertThrows(ResponseStatusException.class,()->controller.receive(req,"source",json.createArrayNode()));
        assertThrows(ResponseStatusException.class,()->controller.add(req,source));
        assertTrue(market.sources().isEmpty());
    }

    @Test void fileImportBatchesAreAtomicAndTableBound() {
        var sql=new StringBuilder("INSERT INTO ld_dataservice_api(id,api_id,api_name,description,state) VALUES ");
        for(int i=0;i<1200;i++){
            if(i>0)sql.append(",");
            sql.append("(").append(i).append(",'api_").append(i).append("','查询','说明',0)");
        }
        assertThrows(IllegalArgumentException.class,()->ExternalApiSql.parse(sql.toString(),"external_api"));
        var rows=ExternalApiSql.parse(sql.toString(),"ld_dataservice_api");
        assertEquals("api_500",rows.get(500).get("api_id").asText());
        var tricky=sql.toString().replace("说明","带有 ''引号'' 和 ),( 的文本");
        assertEquals("带有 '引号' 和 ),( 的文本",ExternalApiSql.parse(tricky).get(999).get("description").asText());
        assertThrows(IllegalArgumentException.class,()->ExternalApiSql.parse(tricky+";DELETE FROM ld_dataservice_api;"));
        var source=market.importRows(null,"bulk",ExternalApiSource.Format.DDL,rows,"admin").source();
        var excel=ExternalApiWorkbook.read(market.export(source,"admin"));
        assertEquals(1200,excel.size());
        assertEquals(1200,market.importRows(source,null,ExternalApiSource.Format.EXCEL,excel,"admin").count());
        rows.add(rows.get(0));
        assertThrows(IllegalArgumentException.class,()->market.importRows(null,"invalid",ExternalApiSource.Format.DDL,rows,"admin"));
        assertEquals(1200,db.queryForObject("select count(*) from mcp_external_inbox",Integer.class));
    }
}
