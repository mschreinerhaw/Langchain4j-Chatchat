package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class OpenCodeWritePolicyTest {
    @TempDir Path dir;
    @Test void onlyExplicitMatchingRulesChangeNewGrants() throws Exception {
        var file=dir.resolve("policy.json");
        var json=new ObjectMapper();
        assertThat(OpenCodeWritePolicy.resolve(file.toString(),json,"m","t","u","r","a")).isEmpty();
        String config="""
          [{"model":"m","tenantId":"t","userId":"u","runId":"r","taskId":"a",
            "disableNativeWrite":true,"enableChunkWrite":true,"recommendedChunkTokens":1800}]
          """;
        Files.writeString(file,config);
        for(int i=0;i<5;i++){
            String[] v={"m","t","u","r","a"}; v[i]="other";
            assertThat(OpenCodeWritePolicy.resolve(file.toString(),json,v[0],v[1],v[2],v[3],v[4])).isEmpty();
        }
        var before=OpenCodeWritePolicy.resolve(file.toString(),json,"m","t","u","r","a");
        Files.writeString(file,config.replaceFirst("true","false"));
        assertThat(OpenCodeWritePolicy.resolve(file.toString(),json,"m","t","u","r","a")).containsEntry("disableNativeWrite",false);
        assertThat(before).containsEntry("disableNativeWrite",true).hasSize(3);
        Files.writeString(file,config.replace("1800","0"));
        assertThatThrownBy(()->OpenCodeWritePolicy.resolve(file.toString(),json,"m","t","u","r","a"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
