package com.chatchat.chat.skills.domain.application;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class StructuredAnalysisTest {
    @Test void companionIsExplicitAndVersioned(){
        String raw="{\"version\":1,\"steps\":[{\"id\":\"a\",\"sql\":\"select * from source\"}]}";
        String md="Instructions\n```analysis.json\n"+raw+"\n```\n";
        assertThat(StructuredAnalysis.extract(md)).isEqualTo(raw);
        assertThat(StructuredAnalysis.extract(md.replace("analysis.json","json"))).isNull();
        for(String bad:new String[]{md+md,md.replace("1","2"),md.replace("\"sql\"","\"dependsOn\":[\"a\"],\"sql\""),md.replace("select * from source","")})
            assertThatIllegalArgumentException().isThrownBy(()->StructuredAnalysis.extract(bad));
    }
}
