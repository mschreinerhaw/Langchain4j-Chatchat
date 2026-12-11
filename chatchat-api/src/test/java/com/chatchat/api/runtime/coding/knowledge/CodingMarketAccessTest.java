package com.chatchat.api.runtime.coding.knowledge;

import com.chatchat.common.kernel.KernelDataScope;
import com.chatchat.common.retrieval.AgentResourcePolicy;
import com.chatchat.common.retrieval.AgentResourceScopePort;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CodingMarketAccessTest {
    @Test void aRevokedAgentGrantStopsTheReadEvenWhenTheTaskWasPreviouslyAuthorized() {
        var scope = new KernelDataScope("tenant-a", "user-a", "request-a", "session-a", "run-a", null, Map.of());
        var scopes = mock(AgentResourceScopePort.class);
        var reader = mock(CodingResourceReader.class);
        var json = new ObjectMapper();
        var access = new CodingMarketAccess(scopes, reader, json);
        when(scopes.resolve("tenant-a", "user-a", "finance-agent", true)).thenReturn(Set.of(AgentResourcePolicy.MARKET));
        var frozen = access.snapshot(scope, "finance-agent", true);
        var contract = mock(CodingTaskContract.class);
        var rights = mock(CodingTaskContract.Authorization.class);
        when(contract.scope()).thenReturn(scope);
        when(contract.authorization()).thenReturn(rights);
        when(rights.allowedTools()).thenReturn(List.of("market_search"));
        when(contract.runtimeContext()).thenReturn(Map.of(CodingMarketAccess.PROFILE, frozen));
        var args = json.createObjectNode().put("query", "synthetic query");
        when(reader.read("market_search", args)).thenReturn(Map.of("items", List.of()));
        assertThat(access.read(contract, "market_search", args)).containsKey("items");
        when(scopes.resolve("tenant-a", "user-a", "finance-agent", true)).thenReturn(Set.of());
        assertThatThrownBy(() -> access.read(contract, "market_search", args)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> access.read(contract, "market_get_snapshot", args)).isInstanceOf(SecurityException.class);
        verify(reader, times(1)).read(eq("market_search"), eq(args));
        verifyNoMoreInteractions(reader);
    }
}
