package com.chatchat.api.datascience.sql;

import com.chatchat.chat.interaction.model.*;
import com.chatchat.chat.task.core.AgentTaskSubmitRequest;
import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.runtime.evidence.RuntimeExecutionCheckpointPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real owner-bound SQL persistence; model/MCP fixtures exercise protocol and security, not site acceptance. */
class SqlStudioMetadataAssistantTest {
    final ObjectMapper json=new ObjectMapper();
    final SqlStudioMetadataService metadata=mock(SqlStudioMetadataService.class);
    final RuntimeExecutionCheckpointPort checkpoints=mock(RuntimeExecutionCheckpointPort.class);
    final Map<String,String> journal=new HashMap<>();
    JdbcTemplate jdbc;SqlStudioMetadataAssistant assistant;
    final SqlStudioMetadataService.Context context=new SqlStudioMetadataService.Context("discovery","project","QUERY","mysql",List.of(
        new SqlStudioMetadataService.Binding("binding","service","asset","SOURCE",null,null,"mysql")),"READY");
    static String checkpointKey(KernelDataScope scope,String key){return scope.tenantId()+":"+scope.userId()+":"+scope.runId()+":"+key;}
    @BeforeEach void setup()throws Exception{
        var datasource=new JdbcDataSource();datasource.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1");jdbc=new JdbcTemplate(datasource);
        jdbc.execute("create table ds_sql_project(id varchar primary key,tenant_id varchar,owner_id varchar)");
        jdbc.execute("create table ds_sql_generation(id varchar primary key,project_id varchar,context_json clob)");
        jdbc.update("insert into ds_sql_project values('project','tenant','owner')");
        when(checkpoints.readExecutionCheckpoint(any(),anyString())).thenAnswer(c->Optional.ofNullable(journal.get(checkpointKey(c.getArgument(0),c.getArgument(1)))));
        assistant=new SqlStudioMetadataAssistant(metadata,checkpoints,jdbc,json);
    }
    InteractionContext runtimeContext(){return InteractionContext.builder().requestId("request").conversationId("session").build();}
    InteractionRequest request(String id)throws Exception{
        var prepared=new AgentTaskSubmitRequest();prepared.setSessionId("session");prepared.setQuery("Find scheduling tables");prepared.setModelName("model");
        prepared.setToolInput(Map.of("sqlStudioAction","explore","sqlMetadataDiscoveryId","discovery"));
        jdbc.update("insert into ds_sql_generation values(?,?,?)",id,"project",json.writeValueAsString(prepared));
        return InteractionRequest.builder().tenantId("tenant").userId("owner").conversationId("session").query(prepared.getQuery()).modelName("model")
            .toolInput(new HashMap<>(Map.of("sqlMetadataGenerationId",id,"__agentRunId","run-"+id))).build();
    }
    @Test void historicalSqlWithoutBusinessEvidencePolicyIsFlaggedWithoutOverwritingItsOriginalRecord()throws Exception{
        var prepared=new AgentTaskSubmitRequest();prepared.setTenantId("tenant");prepared.setUserId("owner");prepared.setToolInput(Map.of("sqlMetadataDiscoveryId","discovery"));
        var scope=new KernelDataScope("tenant","owner",null,null,"sql-metadata:discovery",null,Map.of());
        String saved=encode(Map.of("answer",encode(Map.of("files",List.of(Map.of("path","sql/legacy.sql","content","SELECT status FROM schedule_history")),"notes","Historical proposal")),"result",Map.of("discoveryId","discovery","snapshots",Map.of())));
        journal.put(checkpointKey(scope,"turn:legacy"),saved);when(metadata.get(any(),eq("project"),eq("discovery"))).thenReturn(context);
        var generation=new SqlStudioService.Generation("legacy","task",false,new SqlStudioService.Prepared("legacy",prepared),Map.of());
        assertThat(assistant.review(new org.springframework.mock.web.MockHttpServletRequest(),"project",generation)).containsEntry("semanticValidation","REVALIDATION_REQUIRED").containsEntry("blockedSqlProposalCount",1);
        assertThat(journal.get(checkpointKey(scope,"turn:legacy"))).isEqualTo(saved);verify(checkpoints,never()).mutateExecutionCheckpoint(any(),anyString(),any());
    }
    String encode(Object value)throws Exception{return json.writeValueAsString(value);}
    @Test void malformedExplorationCannotFallBackToTheCodingRoute(){
        var malformed=InteractionRequest.builder().tenantId("tenant").userId("owner").query("Find tables").toolInput(Map.of("sqlStudioAction","explore")).build();
        assertThatThrownBy(()->assistant.supports(malformed)).isInstanceOf(SecurityException.class);verifyNoInteractions(metadata);
    }
    @Test void forgedScopeAndAlteredModelCannotEnterMetadataTools()throws Exception{
        var request=request("forged");request.setUserId("other");assertThatThrownBy(()->assistant.supports(request)).isInstanceOf(SecurityException.class);
        request.setUserId("owner");request.setModelName("other-model");assertThatThrownBy(()->assistant.supports(request)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(metadata);
    }

    @Test void authenticatedLegacyExplorationRequiresTheNativeWorkspace() throws Exception {
        var input=request("owned");
        assertThat(assistant.supports(input)).isTrue();
        assertThatThrownBy(()->assistant.answer(input,runtimeContext())).isInstanceOfSatisfying(
            ResponseStatusException.class,error->{
                assertThat(error.getStatusCode().value()).isEqualTo(503);
                assertThat(error.getReason()).isEqualTo("OPENCODE_SQL_METADATA_WORKSPACE_REQUIRED");
            });
        verifyNoInteractions(metadata,checkpoints);
    }

    @Test void changedOrRevokedMetadataCannotRepublishHistoricalEvidence() throws Exception {
        var prepared=new AgentTaskSubmitRequest();
        prepared.setTenantId("tenant"); prepared.setUserId("owner");
        prepared.setToolInput(Map.of("sqlMetadataDiscoveryId","discovery"));
        var scope=new KernelDataScope("tenant","owner",null,null,"sql-metadata:discovery",null,Map.of());
        var key=checkpointKey(scope,"turn:legacy");
        var saved=encode(Map.of("result",Map.of("snapshots",Map.of("binding","previous"))));
        journal.put(key,saved);
        var generation=new SqlStudioService.Generation("legacy","task",false,new SqlStudioService.Prepared("legacy",prepared),Map.of());
        var http=new org.springframework.mock.web.MockHttpServletRequest();
        when(metadata.get(http,"project","discovery")).thenReturn(context);
        when(metadata.operate(eq(http),eq("project"),eq("discovery"),any()))
            .thenReturn(new SqlStudioMetadataGateway.Result("service",Map.of("snapshotId","changed")));
        assertThatThrownBy(()->assistant.review(http,"project",generation)).isInstanceOfSatisfying(
            ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(409));
        when(metadata.get(http,"project","discovery")).thenThrow(new SecurityException("revoked"));
        assertThatThrownBy(()->assistant.review(http,"project",generation)).isInstanceOf(SecurityException.class);
        assertThat(journal.get(key)).isEqualTo(saved);
    }
}
