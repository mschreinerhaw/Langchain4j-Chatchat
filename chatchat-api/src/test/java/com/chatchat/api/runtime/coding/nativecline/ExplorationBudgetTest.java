package com.chatchat.api.runtime.coding.nativecline;

import com.chatchat.agents.runtime.coding.DurableCodingTaskService;
import com.chatchat.common.runtime.coding.CodingTaskContract;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ExplorationBudgetTest {
    @Test void fencedStateSurvivesSessionAndRejectsNewDispatch(){
        for(int n:new int[]{5,7,9}){
            var task=mock(CodingTaskContract.class);
            var journal=mock(DurableCodingTaskService.class);
            var evidence=mock(NativeS3Evidence.class);
            var state=new AtomicReference<JsonNode>();
            when(evidence.atomic(eq(task),any())).thenAnswer(i->((Supplier<?>)i.getArgument(1)).get());
            when(journal.privateState(any(),any(),eq(ExplorationBudget.KEY))).thenAnswer(i->state.get());
            doAnswer(i->{assertTrue(state.compareAndSet(i.getArgument(4),i.getArgument(5)));return null;})
                .when(journal).privateState(any(),any(),any(),eq(ExplorationBudget.KEY),any(),any());
            var a=new ExplorationBudget(journal,evidence,task,n);
            for(int k=0;k<n;k++)assertTrue(a.reserve(k%2==0?"execute_template":"market_get_history"));
            var b=new ExplorationBudget(journal,evidence,task,9);
            assertFalse(b.reserve("execute_published_template"));
            assertEquals(0,b.balance().get("remaining"));
            assertEquals(n,b.balance().get("used"));
            assertTrue(b.describe(Map.of("description","read")).toString().contains("0/"+n));
            assertEquals(false,b.receipt(ExplorationBudget.exhausted()).get("retryableInScope"));
        }
    }
    @Test void invalidRangeRejected(){
        for(int n:new int[]{4,10})assertThrows(IllegalArgumentException.class,()->new ExplorationBudget(null,null,null,n));
    }
}
