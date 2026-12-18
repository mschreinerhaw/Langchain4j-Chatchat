package com.chatchat.agents.runtime.coding;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import com.chatchat.common.runtime.coding.CodingTaskOutcome.Status;
import static com.chatchat.common.runtime.coding.CodingErrorCode.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.chatchat.agents.runtime.coding.DurableCodingTaskService.*;

class DeliveryOutcomeTest {
    @Test void stopKeepsItsCauseButUsesVerifiedDeliveryForOutcome() {
        var receipt=JsonNodeFactory.instance.objectNode().put("status","PARTIALLY_ARCHIVED");
        var ids=receipt.putArray("assetIds");
        assertEquals(Status.BUDGET_EXCEEDED,reconciledStatus(DEADLINE_EXCEEDED,true,receipt));
        ids.add("asset");
        assertEquals(Status.PARTIAL,reconciledStatus(DEADLINE_EXCEEDED,true,receipt));
        assertEquals(Status.PARTIAL,reconciledStatus(BUDGET_EXCEEDED,true,receipt));
        assertEquals(Status.PARTIAL,reconciledStatus(EXECUTION_FAILED,true,receipt));
        assertEquals(Status.CANCELLED,reconciledStatus(CANCEL_REQUESTED,true,receipt));
        assertEquals(Status.FAILED,reconciledStatus(EXECUTION_FAILED,false,receipt));
        receipt.put("status","PARTIAL_ARCHIVE_FAILED");
        assertEquals(Status.FAILED,reconciledStatus(EXECUTION_FAILED,true,receipt));
    }
    @Test void optionalDiagnosticsCannotBlockStop() {
        assertNull(stopDiagnostic("  "));
        assertNull(stopDiagnostic(null));
        assertEquals(512,stopDiagnostic("x".repeat(800)).length());
        assertEquals(511,stopDiagnostic("x".repeat(511)+"\ud83d\ude00").length());
    }
}
