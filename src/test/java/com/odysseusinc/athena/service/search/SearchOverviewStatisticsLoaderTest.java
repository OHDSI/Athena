package com.odysseusinc.athena.service.search;

import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchResultDTO;
import com.odysseusinc.athena.exceptions.AthenaException;
import com.odysseusinc.athena.service.SearchService;
import com.odysseusinc.athena.service.VocabularyReleaseVersionService;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static com.odysseusinc.athena.api.v1.controller.converter.ConceptSearchDTOToSolrQuery.DOMAIN_ID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SearchOverviewStatisticsLoaderTest {
    private final SearchService search = mock(SearchService.class);
    private final VocabularyReleaseVersionService versions = mock(VocabularyReleaseVersionService.class);
    private final SearchOverviewStatisticsLoader loader = new SearchOverviewStatisticsLoader(search, versions);

    private ConceptSearchResultDTO result(long count) {
        var result = mock(ConceptSearchResultDTO.class);
        when(result.getFacets()).thenReturn(Map.of(DOMAIN_ID, Map.of("Drug", count)));
        return result;
    }

    @Test
    void reusesWarmResultAndServesItDuringReleaseChange() throws Exception {
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var oldResult = result(12);
        var newResult = result(24);
        when(versions.getCurrent()).thenReturn(1, 1, 2);
        when(search.search(any(), eq(false))).thenReturn(oldResult).thenAnswer(call -> {
            entered.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return newResult;
        });
        loader.refresh();
        loader.refresh();
        verify(search).search(any(), eq(false));
        Thread refresh = Thread.startVirtualThread(loader::refresh);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(12L, loader.getDomainTermsStatistics().get("Drug"));
        } finally {
            finish.countDown();
            refresh.join(5000);
        }
        assertEquals(24L, loader.getDomainTermsStatistics().get("Drug"));
    }

    @Test
    void retriesOnScheduleAndRetainsLastGoodCounts() throws Exception {
        var good = result(42);
        when(versions.getCurrent()).thenReturn(1, 1, 2);
        when(search.search(any(), eq(false))).thenThrow(new IOException()).thenReturn(good).thenThrow(new IOException());
        assertThrows(AthenaException.class, loader::getDomainTermsStatistics);
        assertThrows(AthenaException.class, loader::getDomainTermsStatistics);
        verify(search).search(any(), eq(false));
        loader.refresh();
        loader.refresh();
        assertEquals(42L, loader.getDomainTermsStatistics().get("Drug"));
    }
}
