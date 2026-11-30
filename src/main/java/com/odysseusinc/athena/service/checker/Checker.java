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

package com.odysseusinc.athena.service.checker;

import com.odysseusinc.athena.api.v1.controller.dto.ConceptSearchDTO;
import java.io.IOException;
import org.apache.solr.client.solrj.SolrServerException;

public abstract class Checker {
    abstract String getDescription();

    abstract boolean check(ConceptSearchDTO searchDTO, Long resultCount) throws IOException, SolrServerException;

    public CheckResult getCheckResult(ConceptSearchDTO searchDTO, Long resultCount) throws IOException, SolrServerException {

        boolean result = check(searchDTO, resultCount);
        if (!result) {
            return new CheckResult(false, getDescription());
        }
        return new CheckResult();
    }

}
