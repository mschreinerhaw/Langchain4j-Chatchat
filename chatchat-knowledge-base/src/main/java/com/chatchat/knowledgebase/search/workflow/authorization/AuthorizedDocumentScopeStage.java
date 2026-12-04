package com.chatchat.knowledgebase.search.workflow.authorization;

import com.chatchat.common.retrieval.AuthorizedRetrieval;
import com.chatchat.knowledgebase.search.config.SearchProperties;
import com.chatchat.knowledgebase.search.document.api.search.DocumentSearchPlan;
import com.chatchat.knowledgebase.search.document.application.KnowledgeIrDocumentRecall;
import com.chatchat.knowledgebase.search.index.application.GlobalDocumentIndexService;
import com.chatchat.knowledgebase.search.index.application.IndexVersionManager;
import com.chatchat.knowledgebase.search.model.SearchPage;
import com.chatchat.knowledgebase.search.model.SearchResult;
import com.chatchat.knowledgebase.search.workflow.core.DocumentRetrievalStage;
import com.chatchat.knowledgebase.search.workflow.core.DocumentRetrievalWorkflowContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;

/** Resolves authorized document candidates before passage recall. */
@Component
@RequiredArgsConstructor
@Slf4j
public class AuthorizedDocumentScopeStage implements DocumentRetrievalStage {
    private final KnowledgeIrDocumentRecall knowledgeIrDocumentRecall;
    private final SearchProperties properties;
    private final GlobalDocumentIndexService documentIndex;
    private final IndexVersionManager versions;

    @Override public String id() { return "authorized-document-scope"; }
    @Override public int order() { return 200; }

    @Override
    public void execute(DocumentRetrievalWorkflowContext context) {
        DocumentSearchPlan plan = context.originalPlan();
        if (plan.visibilityContext().active() && plan.visibilityScopeIds().isEmpty()) {
            context.stop();
            return;
        }
        SearchProperties.ProblemAnalysis workflow = properties.getProblemAnalysis();
        int routingLimit = Math.max(1, workflow == null ? context.documentLimit()
            : Math.max(workflow.getRoutingMinDocuments(), Math.min(
                workflow.getRoutingMaxDocuments(), context.documentLimit())));
        List<String> documentIds;
        String focusedQuery;
        String source = "knowledge_ir";
        try {
            KnowledgeIrDocumentRecall.Recall recall = knowledgeIrDocumentRecall.recall(plan, routingLimit);
            documentIds = recall.documentIds();
            focusedQuery = recall.focusedQuery();
            if (properties.isDocumentFirstEnabled() && documentIds.isEmpty()) {
                // Older indexed documents may have no IR projection. Use the same authorized
                // keyword search as the library to find documents before opening any source.
                source = "authorized_lexical";
                documentIds = lexicalDocumentIds(plan, routingLimit);
            }
        } catch (RuntimeException ex) {
            log.warn("document_candidate_recall_failed source={} error={}", source, ex.getMessage());
            context.stop();
            return;
        }
        context.authorizedDocumentIds(documentIds);
        context.focusedQuery(focusedQuery);
        if (properties.isDocumentFirstEnabled() && documentIds.isEmpty()) {
            log.info("document_recall_scope source={} allowedDocumentCount=0 action=stop_before_passage_recall", source);
            context.stop();
            return;
        }
        if (!documentIds.isEmpty()) {
            context.searchPlan(new DocumentSearchPlan(
                plan.query(), plan.topK(), plan.filters(), plan.scopedFileIds(),
                plan.effectiveScopedFileIds(), documentIds, String.join(",", documentIds),
                plan.intent(), plan.queryTokens(), plan.debug(), plan.permissionContext(),
                plan.visibilityContext(), plan.validation()));
            context.authorizationScope(AuthorizedRetrieval.Scope.restricted(
                plan.permissionContext().tenantId(), plan.permissionContext().userId(),
                new LinkedHashSet<>(plan.permissionContext().roles()), new LinkedHashSet<>(documentIds)));
        } else {
            context.authorizationScope(AuthorizedRetrieval.Scope.unrestricted(
                plan.permissionContext().tenantId(), plan.permissionContext().userId()));
        }
        log.info("document_recall_scope source={} allowedDocumentCount={}",
            documentIds.isEmpty() ? "legacy_metadata_acl" : source, documentIds.size());
    }

    private List<String> lexicalDocumentIds(DocumentSearchPlan plan, int limit) {
        SearchPage page = documentIndex.recall(plan, limit);
        if (page == null || page.results() == null) return List.of();
        return page.results().stream().filter(versions::retrievable).map(SearchResult::docId)
            .filter(id -> id != null && !id.isBlank() && plan.visibilityContext().allows(id))
            .filter(id -> plan.visibilityScopeIds().isEmpty() || plan.visibilityScopeIds().contains(id))
            .distinct().limit(limit).toList();
    }
}
