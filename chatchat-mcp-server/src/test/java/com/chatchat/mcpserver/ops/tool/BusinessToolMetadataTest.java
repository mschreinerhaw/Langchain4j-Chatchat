package com.chatchat.mcpserver.ops.tool;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class BusinessToolMetadataTest {
    @Test
    void onlyExecutorDeclaresTheBusinessDiscoveryParent() {
        var discovery = OpsMcpToolPublisher.businessMetadata(true);
        var executor = OpsMcpToolPublisher.businessMetadata(false);
        assertFalse(discovery.containsKey("templateDiscoveryTool"));
        assertEquals("business_system_template_query", executor.get("templateDiscoveryTool"));
        assertEquals(discovery.get("assetType"), executor.get("assetType"));
        assertEquals("readonly", executor.get("runtimeAction"));
        assertEquals(Map.of("assetType", "business_system", "capability", "execute", "action", "query"),
                executor.get("authorizationScope"));
    }
}
