package com.chatchat.api.runtime.coding.monitor;

import org.junit.jupiter.api.Test;
import com.chatchat.api.assets.SiloCodingWorkspaceService.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class NativeProjectArchiveTest {
    @Test void mixedDeliveryExportsOnlyOutputsWithTheirOriginalAssetIds() {
        var delivery=new Delivery("v1","task","run","tenant","input","v1","session","epoch","OK","OK",
            List.of(new Artifact("work/check.py","CODE",10,"a"),new Artifact("output/index.html","CODE",20,"b"),
                    new Artifact("work/index.html","CODE",30,"c"),new Artifact("output/app.js","CODE",40,"d")),List.of());
        var state=new State("task","run","tenant","user","epoch","input","COMPLETED",List.of(),"hash",
            delivery,List.of("check","page","preview","script","receipt"));
        var files=NativeProjectArchive.members(state);
        assertThat(files.keySet()).containsExactly("index.html","app.js");
        assertThat(files.get("index.html").id()).isEqualTo("page");
        assertThat(files.get("app.js").id()).isEqualTo("script");
        assertThat(files.get("app.js").ref()).isEqualTo("coding-node:v1:output/app.js");
    }

    @Test void onlyResolvesLocalReferencesInsideTheProject() {
        assertThat(NativeProjectArchive.references("pages/home.html", """
                <link href="../app.css?rev=2"><script src="./app.js"></script>
                <img src="../../outside.png"><script src="//host/site.js"></script>
                <img src="https://example.invalid/image.jpg"><img src="/absolute.png">
                """)).containsExactly("app.css","pages/app.js");
    }
    @Test void keepsRelativeProjectLayout() {
        assertThat(NativeProjectArchive.entryName("output/pages/销售明细.html")).isEqualTo("pages/销售明细.html");
    }
    @Test void excludesInputsLogsAndAmbiguousArchiveNames() {
        for(String path:new String[]{"input/file","work/report","output/.env","output/../doc","output//absolute",
                "output/C:/file","output/a\\b","output/con.js","output/dir./file","output/dir /file"})
            assertThatThrownBy(()->NativeProjectArchive.entryName(path)).isInstanceOf(IllegalArgumentException.class);
    }
}
