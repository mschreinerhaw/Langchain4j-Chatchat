package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.api.assets.AssetBlobStore;
import com.chatchat.api.assets.UserAssetService;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeOpenCodeCheckpointStoreTest {
    private final AssetBlobStore silo=mock(AssetBlobStore.class);
    private final NativeS3Evidence evidence=mock(NativeS3Evidence.class);
    private final NativeS3NodeClient node=mock(NativeS3NodeClient.class);
    private final CodingTaskContract contract=mock(CodingTaskContract.class);
    private final NativeOpenCodeCheckpointStore checkpoints=new NativeOpenCodeCheckpointStore(silo,evidence);
    private final byte[] sqlite="fixture sqlite".getBytes(StandardCharsets.UTF_8);
    private final byte[] report="fixture report".getBytes(StandardCharsets.UTF_8);

    private void bind(String file){
        when(contract.taskId()).thenReturn("task");
        when(contract.inputSnapshotRef()).thenReturn("input");
        when(evidence.reference(contract,NativeOpenCodeCheckpointStore.TYPE,"session")).thenReturn("ref");
        when(evidence.payload(contract,"stop")).thenReturn(Optional.of(Map.of(
            "workerStopped",true,"sessionId","session","containerId","container","taskId","task")));
        when(evidence.hash(any())).thenReturn("generation");
        when(node.recoveryCheckpoint("grant","session")).thenReturn(new ObjectMapper().valueToTree(Map.of(
            "sessionId","session","nativeSessionId","ses_fixture","workerId","ddee0000-abcd-1234-4567-aabbccddeeff",
            "containerId","container","size",sqlite.length,"sha256",UserAssetService.hash(sqlite),
            "directories",List.of("output"),"files",List.of(Map.of(
                "path",file,"size",report.length,"executable",false,"sha256",UserAssetService.hash(report))))));
        String sqliteSha=UserAssetService.hash(sqlite);
        when(node.recoveryCheckpointChunk("grant","session",sqliteSha,-1,0,sqlite.length)).thenReturn(sqlite);
        when(node.recoveryCheckpointChunk("grant","session",sqliteSha,0,0,report.length)).thenReturn(report);
        when(silo.put(anyString(),any(),anyString(),anyString())).thenReturn(new AssetBlobStore.Stored("version"));
    }

    @Test
    void publishesOnlyAfterVerifyingEverySiloObject(){
        bind("output/report.md");
        when(silo.get(endsWith("/sqlite/0"),eq("version"),eq((long)sqlite.length))).thenReturn(sqlite);
        when(silo.get(endsWith("/file-0/0"),eq("version"),eq((long)report.length))).thenReturn(report);
        when(evidence.register(eq(contract),eq(NativeOpenCodeCheckpointStore.TYPE),eq("session"),anyMap(),
            eq(List.of("stop","input")))).thenReturn("ref");

        assertThat(checkpoints.archive(contract,node,"grant","session","stop")).isEqualTo("ref");
        var order=inOrder(silo,evidence);
        order.verify(silo).get(endsWith("/file-0/0"),eq("version"),eq((long)report.length));
        order.verify(evidence).register(eq(contract),eq(NativeOpenCodeCheckpointStore.TYPE),eq("session"),
            argThat(payload->"ses_fixture".equals(payload.get("nativeSessionId"))&&payload.containsKey("database")),
            eq(List.of("stop","input")));

        when(evidence.exists(contract,"ref")).thenReturn(true);
        assertThat(checkpoints.archive(contract,node,"grant","session","stop")).isEqualTo("ref");
        verify(node,times(1)).recoveryCheckpoint("grant","session");
    }

    @Test
    void corruptSiloReadbackLeavesGenerationUnpublished(){
        bind("output/report.md");
        when(silo.get(endsWith("/sqlite/0"),eq("version"),eq((long)sqlite.length))).thenReturn(new byte[sqlite.length]);
        assertThatThrownBy(()->checkpoints.archive(contract,node,"grant","session","stop"))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("integrity");
        verify(evidence,never()).register(any(),anyString(),anyString(),anyMap(),anyList());
    }

    @Test
    void rejectsPathTraversalBeforePuttingBytes(){
        bind("output/../report.md");
        assertThatThrownBy(()->checkpoints.archive(contract,node,"grant","session","stop"))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("path");
        verifyNoInteractions(silo);
    }
}
