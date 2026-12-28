/*
 *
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
 *
 * Company: Odysseus Data Services, Inc.
 * Created: July 30, 2026
 *
 */

package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.api.v1.controller.ExceptionHandlingController;
import com.odysseusinc.athena.api.v1.controller.StatisticsController;
import com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository;
import com.odysseusinc.athena.service.writer.FileHelper;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.Assert.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

public class DownloadHistorySortTest {
    @ClassRule
    public static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.2");

    private static final String URL = "/api/v1/statistics";
    private static final String RANGE = "?from=10-Dec-2026&to=10-Dec-2026";
    private static MockMvc mvc;

    @BeforeClass
    public static void setUp() throws IOException {
        var ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        new JdbcTemplate(ds).execute("""
                CREATE TABLE users (id bigint, firstname text, lastname text, email text, organization text);
                CREATE TABLE download_history (bundle_id bigint, user_id bigint, download_time timestamptz);
                CREATE TABLE download_item (download_bundle_id bigint, vocabulary_id_v4 int);
                CREATE TABLE vocabulary_conversion (vocabulary_id_v4 int, vocabulary_id_v5 text, omop_req text, available text);
                INSERT INTO users VALUES (1,'Ada','Lovelace','ada@example.org','=Lab;A'),(2,'Grace','Hopper','zoe@example.org','Bell Labs');
                INSERT INTO vocabulary_conversion VALUES (1,'SNOMED',NULL,'Y'), (2,'LOINC',NULL,'  '),
                  (3,'RxNorm',NULL,NULL), (4,'OMOP','Y','Y');
                INSERT INTO download_item VALUES (1,1),(1,4),(2,2),(3,3),(4,1);
                INSERT INTO download_history VALUES (1,1,'2026-12-10'),(2,999,'2026-12-10'),
                  (3,2,'2026-12-10'),(4,1,'2026-12-10 23:59:59'),(1,2,'2026-12-11');
                INSERT INTO vocabulary_conversion SELECT n, 'V'||n, NULL, 'Y' FROM generate_series(100,233) n;
                INSERT INTO download_item SELECT 5,n FROM generate_series(100,233) n;
                INSERT INTO download_history SELECT 5,1,timestamptz '2026-12-12' + n * interval '1 second'
                  FROM generate_series(1,14634) n;
                """);
        var files = new FileHelper() {
            @Override
            public String getTempPath(String uuid) {
                return System.getProperty("java.io.tmpdir") + "/statistics-" + UUID.randomUUID();
            }
        };
        var service = new DownloadStatisticsService(new DownloadStatisticsRepository(ds), ';', files);
        mvc = MockMvcBuilders.standaloneSetup(new StatisticsController(service))
                .setControllerAdvice(new ExceptionHandlingController()).build();
    }

    @Test
    public void deletedUsersSortLastAscendingAndFirstDescending() throws Exception {
        for (String column : new String[]{"userName", "organization", "email"}) {
            mvc.perform(get(URL + RANGE).param("page","1").param("sortBy",column))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.records",hasSize(3)))
                    .andExpect(jsonPath("$.records[0].code").value("SNOMED"))
                    .andExpect(jsonPath("$.records[2].code").value("LOINC"));
            mvc.perform(get(URL + RANGE).param("page","1").param("sortBy",column).param("sortAsc","false"))
                    .andExpect(jsonPath("$.records[0].code").value("LOINC"));
        }
    }

    @Test
    public void preservesDailyRowsFiltersAndLegacyArray() throws Exception {
        mvc.perform(get(URL + RANGE)).andExpect(status().isOk()).andExpect(jsonPath("$",hasSize(3)))
                .andExpect(jsonPath("$[0].code").value("LOINC"))
                .andExpect(jsonPath("$[1].code").value("RxNorm"))
                .andExpect(jsonPath("$[2].userName").value("Ada, Lovelace"))
                .andExpect(jsonPath("$[2].date").value("10-Dec-2026"));
        mvc.perform(get(URL + RANGE).param("page","1").param("licensedOnly","true"))
                .andExpect(jsonPath("$.records",hasSize(1))).andExpect(jsonPath("$.records[0].code").value("SNOMED"));
        mvc.perform(get(URL + RANGE).param("keywords","gRACE rxnorm"))
                .andExpect(jsonPath("$",hasSize(1))).andExpect(jsonPath("$[0].code").value("RxNorm"));
        mvc.perform(get(URL + RANGE).param("keywords","%_")).andExpect(jsonPath("$",hasSize(0)));
        mvc.perform(get(URL + RANGE).param("page","0")).andExpect(status().isBadRequest());
        mvc.perform(get(URL).param("from","bad").param("to","10-Dec-2026")).andExpect(status().isBadRequest());
    }

    @Test
    public void repeatedStartsProduceOneDailyRowPerVocabularyAndExportAllPages() throws Exception {
        String day = "?from=12-Dec-2026&to=12-Dec-2026";
        mvc.perform(get(URL + day).param("page","1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.records",hasSize(100))).andExpect(jsonPath("$.hasNext").value(true))
                .andExpect(jsonPath("$.records[99].code").value("V199"));
        mvc.perform(get(URL + day).param("page","2")).andExpect(jsonPath("$.records",hasSize(34)))
                .andExpect(jsonPath("$.records[0].code").value("V200")).andExpect(jsonPath("$.hasNext").value(false));
        var csv = mvc.perform(get(URL + "/csv" + day)).andExpect(status().isOk())
                .andExpect(content().string(containsString("V233;12-Dec-2026;Ada, Lovelace;ada@example.org;\"'=Lab;A\"")))
                .andReturn().getResponse().getContentAsString();
        assertEquals(135, csv.lines().count());
    }
}
