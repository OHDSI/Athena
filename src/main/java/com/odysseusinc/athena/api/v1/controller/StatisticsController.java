/*
 *
 * Copyright 2020 Odysseus Data Services, inc.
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
 *
 * Company: Odysseus Data Services, Inc.
 * Product Owner/Architecture: Gregory Klebanov
 * Authors: Alexandr Cumarav
 * Created: March 31, 2020
 *
 */


package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository.Filter;
import com.odysseusinc.athena.service.impl.DownloadStatisticsService;
import com.odysseusinc.athena.service.impl.DownloadStatisticsService.Page;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.access.annotation.Secured;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

import static com.odysseusinc.athena.model.common.AthenaConstants.COMMON_DATE_FORMATTER;

@Tag(name = "StatisticsController")
@RestController
@RequestMapping("/api/v1/statistics")
public class StatisticsController {

    private final DownloadStatisticsService statistics;

    public StatisticsController(DownloadStatisticsService statistics) {
        this.statistics = statistics;
    }

    @GetMapping
    @Secured("ROLE_ADMIN")
    public Page getStatistics(@RequestParam("from") String from,
                              @RequestParam("to") String to,
                              @RequestParam(name = "keywords", defaultValue = "") String keywords,
                              @RequestParam(name = "licensedOnly", defaultValue = "false") boolean licensedOnly,
                              @RequestParam(name = "sortBy", defaultValue = "code") String sortBy,
                              @RequestParam(name = "sortAsc", defaultValue = "true") boolean sortAsc,
                              @RequestParam(name = "page", required = false) Integer page,
                              HttpServletResponse response) throws IOException {
        var filter = filter(from, to, licensedOnly, keywords, sortBy, sortAsc);
        if (page != null) {
            return statistics.page(filter, page);
        }
        // Older clients expect an array. Write it incrementally without building a full list.
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        statistics.writeJson(filter, response.getOutputStream());
        return null;
    }

    @GetMapping("/csv")
    @Secured("ROLE_ADMIN")
    public void getStatisticsCSV(@RequestParam("from") String from,
                                 @RequestParam("to") String to,
                                 @RequestParam(name = "keywords", defaultValue = "") String keywords,
                                 @RequestParam(name = "licensedOnly", defaultValue = "false") boolean licensedOnly,
                                 @RequestParam(name = "sortBy", defaultValue = "code") String sortBy,
                                 @RequestParam(name = "sortAsc", defaultValue = "true") boolean sortAsc,
                                 HttpServletResponse response) throws IOException {
        var filter = filter(from, to, licensedOnly, keywords, sortBy, sortAsc);
        response.setContentType("text/csv");
        response.setHeader("Content-Disposition", "attachment; filename=\"statistics.csv\"");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        statistics.generateCSV(filter, response.getOutputStream());
    }

    private Filter filter(String from, String to, boolean licensedOnly, String keywords, String sortBy, boolean sortAsc) {
        try {
            return new Filter(LocalDate.parse(from, COMMON_DATE_FORMATTER), LocalDate.parse(to, COMMON_DATE_FORMATTER),
                    licensedOnly, keywords, sortBy, sortAsc);
        } catch (DateTimeParseException ex) {
            throw new ValidationException("Invalid statistics date");
        }
    }
}
