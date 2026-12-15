package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.api.v1.controller.converter.ConceptSearchDTOToSolrQuery;
import com.odysseusinc.athena.api.v1.controller.converter.ConceptSearchResultToDTO;
import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchDTO;
import com.odysseusinc.athena.service.SolrService;
import com.odysseusinc.athena.service.VocabularyConversionService;
import com.odysseusinc.athena.service.checker.CheckResult;
import com.odysseusinc.athena.service.checker.LimitChecker;
import com.odysseusinc.athena.service.writer.FileHelper;
import org.apache.solr.client.solrj.request.SolrQuery;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrDocument;
import org.apache.solr.common.SolrDocumentList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SearchCsvExportTest {
    private static final String HEADER = "Id;Code;Name;Standard Class;Domain;Vocab;Validity;Concept\n";
    private final SolrService solr = mock(SolrService.class);
    private final ConceptSearchDTO search = new ConceptSearchDTO();
    private final SolrQuery display = new SolrQuery("*:*").setStart(0).setRows(10);
    private final SolrQuery cursor = new SolrQuery("*:*");
    private SearchServiceImpl service;

    @BeforeEach
    void setUp(@TempDir Path temp) throws Exception {
        search.setQuery("procedure");
        var queries = mock(ConceptSearchDTOToSolrQuery.class);
        when(queries.convertForCursor(search)).thenReturn(cursor);
        when(queries.createQuery(search, List.of())).thenReturn(display);
        var files = mock(FileHelper.class);
        when(files.getTempPath(anyString())).thenReturn(temp.resolve("export.csv").toString());
        var limits = mock(LimitChecker.class);
        when(limits.check(eq(search), anyLong())).thenReturn(CheckResult.successResult());
        service = new SearchServiceImpl(solr, queries, new ConceptSearchResultToDTO(),
                mock(VocabularyConversionService.class), files, limits, ';');
    }

    @Test
    void excludesCpt4OnEveryPageAndKeepsOtherVocabulariesWithTheSameCode() throws Exception {
        var first = page("next", concept(1, "CPT4"), concept(2, "SNOMED"));
        var second = page("last", concept(3, "CPT4"), concept(4, "HCPCS"));
        var end = page("last");
        when(solr.search(cursor, search.getQuery())).thenReturn(first, second, end);

        assertEquals(HEADER + "2;12345;Example 2;Class;Procedure;SNOMED;Valid;S\n"
                + "4;12345;Example 4;Class;Procedure;HCPCS;Valid;S\n", export());
    }

    @Test
    void cpt4OnlySearchStillShowsTheCodeButExportsJustTheHeader() throws Exception {
        search.setVocabulary(new String[]{"CPT4"});
        var result = page("*", concept(1, "CPT4"));
        when(solr.search(display, search.getQuery())).thenReturn(result);
        when(solr.search(cursor, search.getQuery())).thenReturn(result);

        assertEquals("12345", service.search(search, false).getContent().getFirst().getCode());
        assertEquals(HEADER, export());
    }

    private String export() throws Exception {
        var bytes = new ByteArrayOutputStream();
        service.generateCSV(search, bytes);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private QueryResponse page(String next, SolrDocument... documents) {
        var rows = new SolrDocumentList();
        rows.addAll(List.of(documents));
        rows.setNumFound(rows.size());
        var response = mock(QueryResponse.class);
        when(response.getResults()).thenReturn(rows);
        when(response.getNextCursorMark()).thenReturn(next);
        return response;
    }

    private SolrDocument concept(int id, String vocabulary) {
        var doc = new SolrDocument();
        doc.setField("concept_id", id);
        doc.setField("vocabulary_id", vocabulary);
        doc.setField("concept_code", "12345");
        doc.setField("concept_name", "Example " + id);
        doc.setField("concept_class_id", "Class");
        doc.setField("domain_id", "Procedure");
        doc.setField("invalid_reason", "Valid");
        doc.setField("standard_concept", "S");
        return doc;
    }
}
