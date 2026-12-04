package com.chatchat.knowledgebase.search.workflow.authorization;

import com.chatchat.knowledgebase.search.config.SearchProperties;
import com.chatchat.knowledgebase.search.document.api.search.DocumentSearchPlan;
import com.chatchat.knowledgebase.search.document.application.KnowledgeIrDocumentRecall;
import com.chatchat.knowledgebase.search.index.application.GlobalDocumentIndexService;
import com.chatchat.knowledgebase.search.index.application.IndexVersionManager;
import com.chatchat.knowledgebase.search.security.DocumentVisibilityContext;
import com.chatchat.knowledgebase.search.security.SearchPermissionContext;
import com.chatchat.knowledgebase.search.workflow.core.DocumentRetrievalWorkflowContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthorizedDocumentScopeStageTest {

    @Test
    void stopsWhenAnExplicitlyEnforcedScopeIsEmpty() {
        KnowledgeIrDocumentRecall recall = mock(KnowledgeIrDocumentRecall.class);
        GlobalDocumentIndexService index = mock(GlobalDocumentIndexService.class);
        SearchProperties properties = new SearchProperties();
        properties.setDocumentFirstEnabled(true);
        DocumentSearchPlan plan = plan(DocumentVisibilityContext.of(List.of(), true));
        DocumentRetrievalWorkflowContext context = new DocumentRetrievalWorkflowContext(plan, 8);

        new AuthorizedDocumentScopeStage(recall, properties, index, new IndexVersionManager()).execute(context);

        assertThat(context.stopped()).isTrue();
        assertThat(context.authorizedDocumentIds()).isEmpty();
        verifyNoInteractions(recall, index);
    }

    @Test
    void stillStopsWhenNeitherIrNorDatabaseScopeAuthorizesDocuments() {
        KnowledgeIrDocumentRecall recall = mock(KnowledgeIrDocumentRecall.class);
        SearchProperties properties = new SearchProperties();
        properties.setDocumentFirstEnabled(true);
        DocumentSearchPlan plan = plan(DocumentVisibilityContext.unrestricted());
        when(recall.recall(plan, 8)).thenReturn(new KnowledgeIrDocumentRecall.Recall(List.of(), "livedata"));
        DocumentRetrievalWorkflowContext context = new DocumentRetrievalWorkflowContext(plan, 8);

        new AuthorizedDocumentScopeStage(recall, properties, mock(GlobalDocumentIndexService.class),
            new IndexVersionManager()).execute(context);

        assertThat(context.stopped()).isTrue();
    }

    private DocumentSearchPlan plan(DocumentVisibilityContext visibility) {
        return new DocumentSearchPlan(
            "LiveData installation guide", 8, null, List.of(), List.of(), List.of(),
            "", "how_to", List.of("livedata", "installation"), false,
            SearchPermissionContext.of("tenant-1", "user-1", List.of("role-1")),
            visibility, null);
    }
}
