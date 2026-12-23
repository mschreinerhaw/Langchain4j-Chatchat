package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.temporal.api.enums.v1.TaskQueueType;
import io.temporal.api.taskqueue.v1.*;
import io.temporal.api.workflowservice.v1.DescribeTaskQueueResponse;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NativeSchedulerSnapshotTest {
    @Test void networkSnapshotIsBoundedAndExpires(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file=dir.resolve("network-monitor.json");
        assertEquals("MISSING",NativeNetworkSnapshot.read(file,1000).get("status"));
        var json="""
            {"sampledAt":1000,"containers":[{"name":"api","container":"api-1","state":"ATTACHED",
              "checks":[{"label":"Temporal","port":7233,"status":"REFUSED","error":"secret"}]}]}
            """;
        java.nio.file.Files.writeString(file,json);
        var result=NativeNetworkSnapshot.read(file,1000);
        assertEquals("OK",result.get("status"));
        assertTrue(result.toString().contains("REFUSED"));
        assertFalse(result.toString().contains("secret"));
        assertEquals("STALE",NativeNetworkSnapshot.read(file,92000).get("status"));
        java.nio.file.Files.writeString(file,json.replace("REFUSED","raw error"));
        assertEquals("INVALID",NativeNetworkSnapshot.read(file,1000).get("status"));
    }
    @Test void reportsResourceGateWithoutLeakingPayload(){
        var json=new ObjectMapper();
        var capacity=json.createObjectNode();
        capacity.putObject("admission").put("pressure","disk").put("queued",2)
            .put("diskAvailableBytes",0).put("diskRequiredBytes",4294967296L).put("internal","secret");
        var row=new LinkedHashMap<String,Object>();
        NativeSchedulerSnapshot.admission(row,capacity);
        assertEquals("disk",row.get("pressure"));
        assertEquals(0L,row.get("diskAvailableBytes"));
        assertEquals(4294967296L,row.get("diskRequiredBytes"));
        assertFalse(row.containsKey("internal"));
    }
    @Test void separatesMissingDataFromEmptyQueue(){
        var type=TaskQueueType.TASK_QUEUE_TYPE_ACTIVITY;
        assertFalse(NativeSchedulerSnapshot.queue("q",type,null).containsKey("pollers"));
        var info=TaskQueueTypeInfo.newBuilder().setStats(TaskQueueStats.newBuilder()
            .setApproximateBacklogCount(3).setTasksAddRate(1.5f)).build();
        var response=DescribeTaskQueueResponse.newBuilder().putVersionsInfo("",TaskQueueVersionInfo.newBuilder()
            .putTypesInfo(type.getNumber(),info).build()).build();
        var row=NativeSchedulerSnapshot.queue("q",type,response);
        assertEquals(0,row.get("pollers"));
        assertEquals(3L,row.get("backlog"));
        assertEquals(1.5,row.get("addedPerSecond"));
        assertFalse(NativeSchedulerSnapshot.queue("q",TaskQueueType.TASK_QUEUE_TYPE_WORKFLOW,response).containsKey("backlog"));
    }
}
