package com.chatchat.api.runtime.coding.nativecline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeOutputLimitTest {
    @Test
    void invalidRequestIsTerminalInBothStatusShapes() {
        var mapper=new ObjectMapper();
        var status=mapper.createObjectNode();
        var failure=status.putObject("native").putObject("failure").put("engine","OPENCODE")
            .put("type","provider.invalid-request").put("httpStatus",400);
        assertTrue(NativeS3CodingAdapter.invalidProviderRequest(status));
        status.remove("native");
        status.putObject("workerStopDiagnostic").set("nativeFailure",failure);
        assertTrue(NativeS3CodingAdapter.invalidProviderRequest(status));
        failure.put("type","transport").put("httpStatus",503).put("message","provider.invalid-request");
        assertFalse(NativeS3CodingAdapter.invalidProviderRequest(status));
        assertFalse(NativeS3CodingAdapter.invalidProviderRequest(null));
    }

    @Test
    void recognizesOnlyExplicitOpenCodeTruncation() throws Exception {
        var mapper = new ObjectMapper();
        var failure = mapper.createObjectNode().put("engine", "OPENCODE").put("type", "output-limit");
        var stopped = mapper.createObjectNode();
        var diagnostic = stopped.putObject("workerStopDiagnostic");
        diagnostic.set("nativeFailure", failure);
        assertTrue(NativeS3CodingAdapter.outputLimitReached(stopped));
        var active = mapper.createObjectNode();
        active.putObject("native").set("failure", failure);
        assertTrue(NativeS3CodingAdapter.outputLimitReached(active));
        failure.put("engine", "CLINE");
        assertFalse(NativeS3CodingAdapter.outputLimitReached(stopped));
        failure.put("engine", "OPENCODE").put("type", "transport").put("message", "output-limit");
        assertFalse(NativeS3CodingAdapter.outputLimitReached(active));
        assertFalse(NativeS3CodingAdapter.outputLimitReached(null));
        assertFalse(NativeS3CodingAdapter.outputLimitReached(mapper.createObjectNode()));
    }
}
