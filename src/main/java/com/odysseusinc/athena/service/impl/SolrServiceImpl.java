/*
 *
 * Copyright 2018 Odysseus Data Services, inc.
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
 * Authors: Pavel Grafkin, Vitaly Koulakov, Maria Pozhidaeva
 * Created: April 4, 2018
 *
 */

package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.exceptions.ValidationException;
import com.odysseusinc.athena.service.SolrService;
import java.io.IOException;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.request.SolrQuery;
import org.apache.solr.client.solrj.SolrRequest;
import org.apache.solr.client.solrj.SolrServerException;
import org.apache.solr.client.solrj.request.QueryRequest;
import org.apache.solr.client.solrj.response.QueryResponse;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.params.CursorMarkParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class SolrServiceImpl implements SolrService {

    private static final Logger log = LoggerFactory.getLogger(SolrServiceImpl.class);

    @Autowired
    private SolrClient solrClient;

    @Value("${athena.solrServerUrl}")
    private String serverUrl;

    @Value("${athena.solrUser}")
    private String solrUser;

    @Value("${athena.solrPassword}")
    private String solrPassword;

    @Override
    public QueryResponse search(SolrQuery solrQuery, String searchText) throws IOException, SolrServerException {
        try {
            return execute(solrQuery);
        } catch (SolrException | SolrServerException error) {
            if (!isClauseLimit(error)) {
                throw error;
            }
        }
        String cursor = solrQuery.get(CursorMarkParams.CURSOR_MARK_PARAM);
        String fallback = ConceptSearchPhraseToSolrQueryService.fallbackQuery(searchText, solrQuery.getQuery());
        if (fallback != null && !fallback.equals(solrQuery.getQuery())
                && (cursor == null || CursorMarkParams.CURSOR_MARK_START.equals(cursor))) {
            log.warn("Concept search reached the Solr clause limit. Retrying with a literal phrase.");
            solrQuery.setQuery(fallback);
            solrQuery.set("defType", "lucene");
            solrQuery.remove("bq");
            try {
                return execute(solrQuery);
            } catch (SolrException | SolrServerException error) {
                if (!isClauseLimit(error)) {
                    throw error;
                }
            }
        }
        throw new ValidationException("This search is too complex. Narrow the search and try again.");
    }

    private static boolean isClauseLimit(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.contains("IndexSearcher$TooManyNestedClauses")
                    || message.contains("IndexSearcher$TooManyClauses") || message.contains("maxClauseCount is set to"))) {
                return true;
            }
        }
        return false;
    }

    QueryResponse execute(SolrQuery solrQuery) throws IOException, SolrServerException {

        SolrRequest<QueryResponse> req = new QueryRequest(solrQuery, SolrRequest.METHOD.POST);
        req.setBasicAuthCredentials(solrUser, solrPassword);
        return req.process(solrClient);
    }
}
