package com.chatchat.api.runtime.coding.monitor;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NativeProjectArchiveTest {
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
