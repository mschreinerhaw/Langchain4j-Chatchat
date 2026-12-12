package com.chatchat.common.runtime.evidence;

import com.chatchat.common.kernel.KernelDataScope;
import java.util.Map;
import java.util.function.Supplier;

/** Join multiple execution checkpoint writes in one owner transaction. */
public interface AtomicRuntimeExecutionCheckpointPort extends RuntimeExecutionCheckpointPort {
    <T> T atomicExecutionCheckpoints(KernelDataScope scope, Supplier<T> action);

    /** Returns a key-ordered page within the owner partition, excluding the cursor. */
    Map<String,String> executionCheckpointPage(KernelDataScope scope, String prefix, String after, int limit);
}
