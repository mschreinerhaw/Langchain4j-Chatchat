package com.chatchat.api.agent.task;

import com.chatchat.chat.task.core.AgentTaskResponse;
import com.chatchat.chat.task.core.AgentTaskService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** Enrich only rows already returned by the authorized task query. */
@Component
public final class TaskSubmitterNames {
    private final NamedParameterJdbcTemplate jdbc;

    public TaskSubmitterNames(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Task(@JsonUnwrapped AgentTaskResponse task, String submitterName) {}
    public record Page(List<Task> items, long total, int page, int pageSize, int totalPages) {}

    Map<String,String> lookup(String tenant, List<String> ids) {
        var keys = ids.stream().filter(Objects::nonNull).filter(s -> !s.isBlank()).distinct().toList();
        if (keys.isEmpty()) return Collections.emptyMap();
        var names = new HashMap<String,String>();
        var resolved = new HashMap<String,String>();
        var byLogin = new HashMap<String,String>();
        var ambiguous = new HashSet<String>();
        jdbc.query("""
            select id, display_name, username from sys_user
            where tenant_id=:tenant and (id in (:ids) or username in (:ids))
            """, Map.of("tenant",tenant,"ids",keys), (org.springframework.jdbc.core.RowCallbackHandler) row -> {
            String id = row.getString("id");
            resolved.put(id, null);
            String login = row.getString("username");
            if (login != null && !login.isBlank() && !isUuid(login) && byLogin.put(login, id) != null) {
                ambiguous.add(login);
            }
            for (String field : List.of("display_name","username")) {
                String name = Objects.toString(row.getString(field),"").strip();
                if (!name.isEmpty() && !id.equalsIgnoreCase(name) &&
                        !isUuid(name)) {
                    resolved.put(id,name);
                    break;
                }
            }
        });
        // Older submitters stored a login in the same column. Never override an ID match.
        for (String key : keys) {
            String id = resolved.containsKey(key) ? key : ambiguous.contains(key) ? null : byLogin.get(key);
            String name = resolved.get(id);
            if (name != null) names.put(key, name);
        }
        return names;
    }

    private static boolean isUuid(String value) {
        return value.matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    public Task task(String tenant, AgentTaskResponse task) {
        return new Task(task,lookup(tenant,Collections.singletonList(task.userId())).get(task.userId()));
    }

    public Page page(String tenant, AgentTaskService.AgentTaskPage page) {
        var names = lookup(tenant,page.items().stream().map(AgentTaskResponse::userId).toList());
        return new Page(page.items().stream().map(t -> new Task(t,names.get(t.userId()))).toList(),
            page.total(),page.page(),page.pageSize(),page.totalPages());
    }

    public Map<String,Object> monitor(String tenant, Map<String,Object> result) {
        var rows = result.get("items") instanceof List<?> items ? items :
            result.get("summary") instanceof Map<?,?> summary ? List.of(summary) : List.of();
        var names = lookup(tenant,rows.stream().map(r -> (String)((Map<?,?>)r).get("submitterUserId")).toList());
        for (Object item : rows) {
            @SuppressWarnings("unchecked") var row = (Map<String,Object>)item;
            String name = names.get(row.get("submitterUserId"));
            if (name != null) row.put("submitterName",name);
        }
        return result;
    }
}
