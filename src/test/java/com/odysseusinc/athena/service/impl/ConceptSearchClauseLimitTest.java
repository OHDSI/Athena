package com.odysseusinc.athena.service.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.odysseusinc.athena.api.v1.controller.converter.ConceptSearchDTOToSolrQuery;
import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchDTO;
import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.service.VocabularyConversionService;
import com.odysseusinc.athena.service.checker.LimitChecker;
import java.util.List;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.request.SolrQuery;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.Test;

class ConceptSearchClauseLimitTest {
    private final ConceptSearchPhraseToSolrQueryService builder =
            new ConceptSearchPhraseToSolrQueryService(new ConceptSearchQueryPartCreator());
    private final SolrServiceImpl service = spy(new SolrServiceImpl());
    private final SolrException limit = new SolrException(SolrException.ErrorCode.BAD_REQUEST,
            "org.apache.lucene.search.IndexSearcher$TooManyNestedClauses: maxClauseCount is set to 1024");

    private String build(String text) {
        ConceptSearchDTO dto = new ConceptSearchDTO();
        dto.setQuery(text);
        return builder.createQuery(dto, QueryBoosts.buildDefault());
    }

    @Test
    void numericListsAreExactAndDeduplicated() {
        assertEquals("{!terms f=concept_id}8507,8532,8551", build("8507; 8532,008507\n8551"));
        assertFalse(build("8507").startsWith("{!terms"));
        assertFalse(build("8507 mg").startsWith("{!terms"));
        assertThrows(ValidationException.class, () -> build("8507,999999999999999999999"));
    }

    @Test
    void descriptionsUseOneCombinedFieldAndBoostTheFullName() {
        String text = "measurement of pressure in the left arm during exercise";
        String q = build(text);
        assertTrue(q.contains("concept_name_ci:\"" + text + "\"^4"));
        assertTrue(q.contains("query_wo_symbols:(\"measurement\" AND \"of\""));
        assertFalse(q.contains("~"));
        assertFalse(build("pressure in the left arm").startsWith("{!lucene}"));
    }

    @Test
    void selectAndCursorUseTheSameParserForEachQueryForm() {
        LimitChecker limits = mock(LimitChecker.class);
        when(limits.getMaxLimitPageSize()).thenReturn(1000);
        ConceptSearchDTOToSolrQuery converter = new ConceptSearchDTOToSolrQuery(builder, limits,
                mock(VocabularyConversionService.class), new ConceptSearchQueryPartCreator());
        for (String text : List.of("heart failure", "8507,8532", "measurement of pressure in the left arm during exercise")) {
            ConceptSearchDTO dto = new ConceptSearchDTO();
            dto.setQuery(text);
            SolrQuery search = converter.createQuery(dto, List.of());
            SolrQuery cursor = converter.convertForCursor(dto);
            assertEquals(text.equals("heart failure") ? "edismax" : "lucene", search.get("defType"));
            assertEquals(search.get("defType"), cursor.get("defType"));
            assertEquals(search.getQuery(), cursor.getQuery());
            assertEquals(search.get("bq"), cursor.get("bq"));
        }
    }

    @Test
    void retriesOnceAndKeepsCursorFiltersAndOrdering() throws Exception {
        SolrQuery query = new SolrQuery("original").setFilterQueries("domain_id:Drug")
                .setSort("id", SolrQuery.ORDER.asc);
        query.set("defType", "edismax");
        query.set("bq", "test");
        query.set("cursorMark", "*");
        QueryResponse response = new QueryResponse();
        doThrow(new SolrServerException("Search failed", limit)).doReturn(response).when(service).execute(query);
        assertSame(response, service.search(query, "heart failure"));
        assertEquals("{!lucene}query_wo_symbols:\"heart failure\"", query.getQuery());
        assertEquals("lucene", query.get("defType"));
        assertNull(query.get("bq"));
        assertEquals("id asc", query.get("sort"));
        assertArrayEquals(new String[]{"domain_id:Drug"}, query.getFilterQueries());
        verify(service, times(2)).execute(query);
    }

    @Test
    void secondClauseLimitBecomesAValidationError() throws Exception {
        SolrQuery query = new SolrQuery("original");
        doThrow(limit).when(service).execute(query);
        assertThrows(ValidationException.class, () -> service.search(query, "example"));
        verify(service, times(2)).execute(query);
    }

    @Test
    void neverSwitchesQueriesAfterFirstCursorPage() throws Exception {
        SolrQuery query = new SolrQuery("original");
        query.set("cursorMark", "next-page");
        doThrow(limit).when(service).execute(query);
        assertThrows(ValidationException.class, () -> service.search(query, "example"));
        verify(service).execute(query);
    }

    @Test
    void unrelatedSolrErrorsPropagate() throws Exception {
        SolrQuery query = new SolrQuery("original");
        SolrException unavailable = new SolrException(SolrException.ErrorCode.SERVICE_UNAVAILABLE, "Unavailable");
        doThrow(unavailable).when(service).execute(query);
        assertSame(unavailable, assertThrows(SolrException.class, () -> service.search(query, "example")));
        verify(service).execute(query);
    }
}
