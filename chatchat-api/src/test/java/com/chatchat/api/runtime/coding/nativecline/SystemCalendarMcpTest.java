package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.controller.mcp.McpControlPlaneClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemCalendarMcpTest {
    @Test void publicSurfaceRejectsAdminAndRoutingArguments() {
        var client=mock(McpControlPlaneClient.class);
        var json=new ObjectMapper();
        var calendar=new SystemCalendarMcp(client,json);
        assertEquals(9,SystemCalendarMcp.specifications().size());
        for(String key:List.of("datasourceId","sql","userId","agentId","businessDate","trading"))
            assertTrue(calendar.call("get_calendar_context",json.createObjectNode().put(key,"x")).has("error"));
        assertTrue(calendar.call("save",json.createObjectNode()).has("error"));
        assertTrue(calendar.call("is_trading_day",json.createObjectNode().put("date","2026-02-30")).has("error"));
        verifyNoInteractions(client);
    }
    @Test void upstreamFailureIsUnknownWithoutExposingCredentials() {
        var json=new ObjectMapper();
        var client=mock(McpControlPlaneClient.class);
        when(client.request(eq("POST"),anyString(),any())).thenThrow(new IllegalStateException("internal secret"));
        var reply=new SystemCalendarMcp(client,json).call("is_workday",json.createObjectNode().put("date","2026-12-16"));
        assertEquals("UNKNOWN",reply.path("status").asText());
        assertFalse(reply.toString().contains("secret"));
        assertFalse(reply.has("dataDate"));
        assertFalse(reply.has("dataAvailability"));
    }
}
