package com.chatchat.agents.orchestration.tool;

import com.chatchat.common.kernel.KernelDataScope;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Obtains template choices and parameter proposals before Runtime execution. */
public interface ClineTemplateParameterPort {
    String PROGRESS_OBSERVER = "nativeProposalProgressObserver";

    enum Selection { ALL_PUBLISHED, MATCHING_CANDIDATES }

    final class EvidencePublicationException extends RuntimeException {
        public EvidencePublicationException() {
            super("Native proposal evidence could not be published");
        }
    }


    boolean enabledFor(String agentId);

    List<Map<String, Object>> selectTemplates(KernelDataScope scope, String modelName, int discoveryStepId,
        String query, List<Map<String, Object>> templates, Map<String, Object> context, BooleanSupplier cancelled);

    List<Map<String, Object>> propose(KernelDataScope scope, String modelName, int discoveryStepId,
        String query, List<Map<String, Object>> templates, Selection selection, BooleanSupplier cancelled);

    default List<Map<String, Object>> proposeFromCatalog(KernelDataScope scope, String modelName, int discoveryStepId,
            String query, List<Map<String, Object>> templates, Map<String, Object> context,
            Selection selection, BooleanSupplier cancelled) {
        return propose(scope, modelName, discoveryStepId, query, templates, selection, cancelled);
    }
}
