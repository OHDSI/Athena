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
 * Created: April 22, 2020
 *
 */


package com.odysseusinc.athena.service.search;

import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchDTO;
import com.odysseusinc.athena.exceptions.AthenaException;
import com.odysseusinc.athena.service.SearchService;
import com.odysseusinc.athena.service.VocabularyReleaseVersionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

import static com.odysseusinc.athena.api.v1.controller.converter.ConceptSearchDTOToSolrQuery.DOMAIN_ID;

@Component
public class SearchOverviewStatisticsLoader {

    private static final Logger log = LoggerFactory.getLogger(SearchOverviewStatisticsLoader.class);
    private static final long REFRESH_NANOS = Duration.ofMinutes(10).toNanos();

    private final SearchService searchService;
    private final VocabularyReleaseVersionService versions;
    private volatile Map<String, Long> counts;
    private volatile Exception lastFailure;
    private Integer release;
    private long refreshedAt;

    public SearchOverviewStatisticsLoader(SearchService searchService, VocabularyReleaseVersionService versions) {
        this.searchService = searchService;
        this.versions = versions;
    }

    public Map<String, Long> getDomainTermsStatistics() {
        Map<String, Long> snapshot = counts;
        if (snapshot == null) {
            // A request that beats the startup task shares its first load.
            loadIfCold();
            snapshot = counts;
        }
        if (snapshot == null) {
            throw new AthenaException("Cannot load terms count cache", lastFailure);
        }
        return snapshot;
    }

    private synchronized void loadIfCold() {
        // During a Solr outage, let the scheduler retry instead of queuing visitors.
        if (counts == null && lastFailure == null) {
            refresh();
        }
    }

    // Runs immediately on startup. Existing readers never wait for a refresh.
    @Scheduled(scheduler = "homepageScheduler", fixedDelayString = "PT1M")
    public synchronized void refresh() {
        try {
            Integer current = release;
            try {
                current = versions.getCurrent();
            } catch (RuntimeException ex) {
                log.warn("Cannot check vocabulary release, using timed count refresh", ex);
            }
            if (counts != null && Objects.equals(current, release)
                    && System.nanoTime() - refreshedAt < REFRESH_NANOS) {
                return;
            }
            ConceptSearchDTO request = new ConceptSearchDTO();
            request.setQuery("");
            Map<String, Long> domains = searchService.search(request, false).getFacets().get(DOMAIN_ID);
            if (domains == null || domains.isEmpty()) {
                throw new IllegalStateException("No domain counts returned");
            }
            counts = Map.copyOf(domains);
            lastFailure = null;
            release = current;
            refreshedAt = System.nanoTime();
            log.info("Refreshed homepage counts for {} domains", counts.size());
        } catch (Exception ex) {
            lastFailure = ex;
            log.warn("Could not refresh homepage counts. Will retry on the next poll", ex);
        }
    }
}
