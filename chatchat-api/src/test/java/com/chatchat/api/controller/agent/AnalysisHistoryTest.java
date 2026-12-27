package com.chatchat.api.controller.agent;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.api.runtime.coding.nativecline.NativeS3Evidence;
import com.chatchat.common.runtime.coding.*;
import com.fasterxml.jackson.databind.ObjectMapper;

class AnalysisHistoryTest {
    @Test void boundedPagesAndVerifiedDifferences(){
        String code="a".repeat(4095)+"😀"+"b";
        var page=AnalysisHistory.page(code,0);
        int next=(int)page.get("nextOffset");
        assertEquals(code,page.get("content").toString()+AnalysisHistory.page(code,next).get("content"));
        assertEquals(false,AnalysisHistory.difference(code,code).get("visibleInputChanged"));
        assertEquals(4095,AnalysisHistory.difference(code,code.substring(0,4095)).get("firstDifference"));
    }
    @Test void badCursorCannotSelectAnAsset(){
        var tasks=mock(DurableCodingTaskService.class);
        var store=mock(NativeS3Evidence.class);
        var json=new ObjectMapper();
        var history=new AnalysisHistory(tasks,store,json,null);
        assertTrue(history.inspect(null,json.createObjectNode().put("sequence",-1)).containsKey("error"));
        verifyNoInteractions(tasks,store);
    }
}
