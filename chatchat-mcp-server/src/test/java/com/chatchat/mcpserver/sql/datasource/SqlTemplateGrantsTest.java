package com.chatchat.mcpserver.sql.datasource;

import com.chatchat.mcpserver.admin.AdminMenuAccessService;
import com.chatchat.mcpserver.sql.admin.SqlTemplateGrantController;
import com.chatchat.mcpserver.sql.template.*;
import com.chatchat.mcpserver.templatepublication.admin.ToolReleaseRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SqlTemplateGrantsTest {
    final SqlDatasourceConfigRepository assets=mock(SqlDatasourceConfigRepository.class);
    final SqlTemplateConfigRepository templates=mock(SqlTemplateConfigRepository.class);
    final ObjectMapper json=new ObjectMapper();
    final SqlTemplateService rules=new SqlTemplateService(templates,json,null,new SqlTemplateSeedProperties(),null);
    final SqlDatasourceConfig asset=new SqlDatasourceConfig();
    final SqlTemplateConfig a=template("AA","mysql"),b=template("BB","generic");
    final jakarta.persistence.EntityManager entities=mock(jakarta.persistence.EntityManager.class);
    final SqlTemplateGrants grants=new SqlTemplateGrants(assets,templates,rules,mock(ToolReleaseRepository.class),
        new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1")),json,entities);
    SqlTemplateConfig template(String code,String type){
        var t=new SqlTemplateConfig();
        t.setCode(code);t.setTitle(code);t.setEnabled(true);t.setDatabaseType(type);
        return t;
    }
    @BeforeEach void setup(){
        grants.init();
        asset.setId("db");asset.setName("demo");asset.setUpdatedAt(Instant.now());asset.setDatabaseType("mysql");
        when(assets.findOneById("db")).thenReturn(Optional.of(asset));
        when(assets.findById("db")).thenReturn(Optional.of(asset));
        var foreign=template("FOREIGN","mysql");foreign.setDatasourceId("other");
        var off=template("OFF","mysql");off.setEnabled(false);
        when(templates.findAll()).thenReturn(List.of(a,b,foreign,off,template("WRONG","oracle")));
    }
    void change(boolean grant,boolean activate,String...codes){
        grants.change("db",new SqlTemplateGrants.Change(asset.getUpdatedAt().toString(),grant,List.of(codes),activate),"admin");
    }
    @Test void activationBatchRevocationAndAudit(){
        asset.setAllowedTemplatesJson("[]");
        assertTrue(grants.view("db").unrestricted());
        assertThrows(IllegalArgumentException.class,()->change(true,false,"AA"));
        var persisted=Instant.parse("2026-12-19T09:53:42.092529Z");
        doAnswer(inv->{asset.setUpdatedAt(persisted);return null;}).when(entities).refresh(asset);
        change(true,true,"AA","BB");
        assertEquals(persisted.toString(),grants.view("db").version());
        assertTrue(rules.isCompatible(a,asset));
        assertTrue(rules.isCompatible(b,asset));
        change(false,false,"AA","BB");
        assertFalse(grants.view("db").unrestricted());
        assertFalse(rules.isCompatible(a,asset));
        assertFalse(rules.isCompatible(b,asset));
        var logs=grants.history("db",1);
        assertEquals(2,logs.size());
        assertTrue(logs.stream().anyMatch(r->r.activated() && r.added().size()==2));
        assertTrue(logs.stream().anyMatch(r->r.actor().equals("admin") && r.removed().size()==2));
        change(true,false,"AA");
        assertTrue(rules.isCompatible(a,asset));
        assertFalse(rules.isCompatible(b,asset));
    }
    @Test void staleOrInvalidBatchCannotChangeExistingList(){
        asset.setAllowedTemplatesJson("[\"AA\",\"RETIRED\"]");
        assertThrows(IllegalArgumentException.class,()->grants.change("db",
            new SqlTemplateGrants.Change(asset.getUpdatedAt().toString(),null,List.of("AA"),false),"admin"));
        for(String code:List.of("FOREIGN","WRONG","UNKNOWN","OFF","!NONE")){
            assertThrows(IllegalArgumentException.class,()->change(true,false,"BB",code));
        }
        assertThrows(IllegalArgumentException.class,()->grants.change("db",new SqlTemplateGrants.Change("old",false,List.of("AA"),false),"admin"));
        assertFalse(rules.isCompatible(b,asset));
        assertTrue(grants.history("db",1).isEmpty());
        change(false,false,"RETIRED");
        assertTrue(rules.isCompatible(a,asset));
        assertEquals(1,grants.history("db",1).size());
    }
    @Test void menuAloneDoesNotGrantAccess(){
        var access=mock(AdminMenuAccessService.class);
        var req=new MockHttpServletRequest();
        when(access.username(req)).thenReturn("operator");
        var controller=new SqlTemplateGrantController(access,grants,null);
        assertThrows(SecurityException.class,()->controller.view(req,"db"));
        assertThrows(SecurityException.class,()->controller.history(req,"db",1));
        assertThrows(SecurityException.class,()->controller.change(req,"db",null));
    }
}
