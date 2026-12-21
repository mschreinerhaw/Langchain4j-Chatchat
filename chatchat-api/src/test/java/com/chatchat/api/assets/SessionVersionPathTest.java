package com.chatchat.api.assets;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static com.chatchat.api.assets.SiloCodingWorkspaceService.inputPath;

class SessionVersionPathTest {
    private UserAssetService.File file(String id, String kind, long time) {
        return new UserAssetService.File(id, kind, "sample.csv", "text/csv", "a".repeat(64),
            10, "AVAILABLE", "task", "run", "source", time);
    }

    @Test void versionOrderDoesNotDependOnMountOrder() {
        var a = file("a","ARTIFACT",1000);
        var b = file("b","ARTIFACT",2000);
        assertEquals("input/data/0/selected-v2-of-2-created-1970-01-01T00-00-02Z/sample.csv", inputPath(List.of(b,a),0));
        assertEquals("input/data/1/selected-v1-of-2-created-1970-01-01T00-00-01Z/sample.csv", inputPath(List.of(b,a),1));
        assertEquals("input/data/0/sample.csv", inputPath(List.of(a),0));
        assertEquals("input/data/0/sample.csv", inputPath(List.of(a,file("c","DATASET",3000)),0));
    }
}
