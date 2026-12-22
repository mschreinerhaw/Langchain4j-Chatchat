package com.chatchat.api.agent.task;

import com.chatchat.chat.task.core.AgentTaskResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.assertj.core.api.Assertions.assertThat;

class TaskSubmitterNamesTest {
    @Test void tenantScopeFallbackAndFlatTaskResponse() throws Exception {
        var db = new NamedParameterJdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:names;DB_CLOSE_DELAY=-1"));
        db.getJdbcOperations().execute("create table sys_user(tenant_id varchar,id varchar,display_name varchar,username varchar)");
        db.getJdbcOperations().execute("insert into sys_user values ('a','u','张三','login'),('a','v',' ','alice'),('b','w','other','other')");
        var service = new TaskSubmitterNames(db);
        assertThat(service.lookup("a",List.of("u","v","w","x"))).isEqualTo(Map.of("u","张三","v","alice"));
        var mapper = new ObjectMapper();
        var task = mapper.readValue("{\"taskId\":\"t\",\"userId\":\"u\"}", AgentTaskResponse.class);
        var result = mapper.valueToTree(service.task("a",task));
        assertThat(result.path("taskId").asText()).isEqualTo("t");
        assertThat(result.path("submitterName").asText()).isEqualTo("张三");
        var row = new LinkedHashMap<String,Object>();
        row.put("submitterUserId","v");
        service.monitor("a",Map.of("items",List.of(row)));
        assertThat(row).containsEntry("submitterName","alice");
    }
}
