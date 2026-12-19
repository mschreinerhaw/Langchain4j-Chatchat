package com.chatchat.runtime.news.source.service;

import com.chatchat.runtime.news.application.source.NewsSourceAdministration;
import com.chatchat.runtime.news.model.NewsSourceType;
import com.chatchat.runtime.news.source.persistence.NewsCollectRecordRepository;
import com.chatchat.runtime.news.source.persistence.NewsSourceEntity;
import com.chatchat.runtime.news.source.persistence.NewsSourceRepository;
import com.chatchat.runtime.news.source.persistence.NewsSourceRuleRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NewsSourceAdminServiceTest {
    @Test
    void readsAllCountsOnceAndKeepsZeroCountSourcesInOrder() {
        var sources = mock(NewsSourceRepository.class);
        var records = mock(NewsCollectRecordRepository.class);
        var service = new NewsSourceAdminService(sources, mock(NewsSourceRuleRepository.class), records, new ObjectMapper());
        assertThat(service.list(1L)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(records);
        var first = new NewsSourceEntity();
        first.setId(9L);
        var second = new NewsSourceEntity();
        second.setId(4L);
        when(sources.findByCapabilityIdOrderByUpdatedAtDesc(1L)).thenReturn(java.util.List.of(first, second));
        var count = mock(NewsCollectRecordRepository.SourceCount.class);
        when(count.getSourceId()).thenReturn(4L);
        when(count.getTotal()).thenReturn(123L);
        when(records.countsBySource(java.util.List.of(9L, 4L))).thenReturn(java.util.List.of(count));
        assertThat(service.list(1L)).extracting(NewsSourceAdministration.NewsSourceView::collectedRecords)
            .containsExactly(0L, 123L);
        org.mockito.Mockito.verify(records).countsBySource(java.util.List.of(9L, 4L));
        org.mockito.Mockito.verifyNoMoreInteractions(records);
    }


    @Test
    void exposesAndPersistsCollectionDescriptionWithoutAddingASchemaColumn() throws Exception {
        NewsSourceRepository sources = mock(NewsSourceRepository.class);
        NewsSourceRuleRepository rules = mock(NewsSourceRuleRepository.class);
        NewsCollectRecordRepository records = mock(NewsCollectRecordRepository.class);
        when(sources.findBySourceCode("sample_news")).thenReturn(Optional.empty());
        when(sources.save(any())).thenAnswer(invocation -> {
            NewsSourceEntity entity = invocation.getArgument(0);
            entity.setId(7L);
            return entity;
        });
        when(records.countBySourceId(7L)).thenReturn(0L);
        NewsSourceAdminService service = new NewsSourceAdminService(sources, rules, records, new ObjectMapper());

        var view = service.create(1L, new NewsSourceAdministration.NewsSourceUpsert(
            "sample_news", "Sample News", NewsSourceType.API, "https://example.com/news",
            "Collects today's first page and article bodies.", "example.com", "0 */10 * * * *", false,
            Map.of("timeoutMillis", 20000)));

        assertThat(view.collectionDescription()).isEqualTo("Collects today's first page and article bodies.");
        assertThat(view.configuration()).containsEntry(
            "collectionDescription", "Collects today's first page and article bodies.");
    }
}
