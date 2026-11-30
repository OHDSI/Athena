/*
 * Copyright 2026 Odysseus Data Services, Inc. (EPAM Systems company)
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.odysseusinc.athena.api.v1.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchDTO;
import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchResultDTO;
import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.service.SearchService;
import com.odysseusinc.athena.service.checker.CheckResult;
import com.odysseusinc.athena.service.checker.LimitChecker;
import com.odysseusinc.athena.service.checker.MaxLimit;
import com.odysseusinc.athena.service.checker.MinQueryLength;
import java.util.List;
import org.junit.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

public class ConceptSearchControllerValidationTest {

    private final ConceptSearchController controller =
            new ConceptSearchController(null, null, null, null);

    @Test
    public void searchRejectsPageZeroBeforeCallingSolr() {

        ConceptSearchDTO search = new ConceptSearchDTO();
        search.setPage(0);

        ValidationException exception = assertThrows(
                ValidationException.class, () -> controller.search(search, false));

        assertEquals("Page must be at least 1", exception.getMessage());
    }

    @Test
    public void csvDownloadRejectsPageSizeZeroBeforeCallingSolr() {

        ConceptSearchDTO search = new ConceptSearchDTO();
        search.setPageSize(0);

        ValidationException exception = assertThrows(
                ValidationException.class, () -> controller.downloadCsv(search, null));

        assertEquals("Page size must be at least 1", exception.getMessage());
    }

    @Test
    public void searchExplainsCsvLimitsUsingTheExistingResultCount() throws Exception {
        MaxLimit max = new MaxLimit();
        MinQueryLength min = new MinQueryLength();
        ReflectionTestUtils.setField(max, "maxLimit", 30000);
        ReflectionTestUtils.setField(min, "minCharacters", 3);
        LimitChecker limits = new LimitChecker();
        ReflectionTestUtils.setField(limits, "checkers", List.of(min, max));
        SearchService service = mock(SearchService.class);
        ConceptSearchController api = new ConceptSearchController(null, limits, null, service);
        ConceptSearchDTO query = new ConceptSearchDTO();
        query.setQuery("ibu");
        ConceptSearchResultDTO result = new ConceptSearchResultDTO(List.of(), null,
                PageRequest.of(0, 15), 30000);
        when(service.search(query, false)).thenReturn(result);
        assertEquals("CSV exports require fewer than 30,000 results. Add a filter or narrow your search.",
                api.search(query, false).getBody().getCsvDownloadRestriction());
        assertNull(limits.check(query, 29999L).getDescription());
        query.setQuery("ib");
        assertEquals("Enter at least 3 characters in the search box to download results.",
                limits.check(query, 1L).getDescription());
    }

    @Test
    public void directCsvRejectionUsesTheValidationErrorHandler() throws Exception {
        LimitChecker limits = mock(LimitChecker.class);
        ConceptSearchDTO query = new ConceptSearchDTO();
        when(limits.check(query)).thenReturn(new CheckResult(false, "Narrow your search."));
        ConceptSearchController api = new ConceptSearchController(null, limits, null, null);
        ValidationException error = assertThrows(ValidationException.class, () -> api.downloadCsv(query, null));
        assertEquals("Narrow your search.", error.getMessage());
    }
}
