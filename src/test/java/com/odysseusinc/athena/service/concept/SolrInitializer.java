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
 * Authors: Yaroslav Molodkov
 *
 */

package com.odysseusinc.athena.service.concept;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.apache.solr.client.solrj.SolrClient;
import org.apache.solr.client.solrj.impl.HttpJdkSolrClient;
import org.apache.solr.common.SolrInputDocument;
import org.junit.rules.ExternalResource;
import org.junit.rules.TestRule;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/** Shared across the search tests in one JVM. Testcontainers owns the container lifecycle. */
public class SolrInitializer extends ExternalResource {

    public static final TestRule INSTANCE = new SolrInitializer();
    public static SolrClient server;

    @Override
    protected synchronized void before() throws Exception {
        if (server != null) {
            return;
        }
        GenericContainer<?> container = new GenericContainer<>("solr:10.1.0")
                .withExposedPorts(8983)
                .withCopyFileToContainer(MountableFile.forClasspathResource("solr10"), "/athena-config")
                .withCommand("solr-precreate", "concepts", "/athena-config")
                .waitingFor(Wait.forHttp("/solr/concepts/select?q=*:*&rows=0"));
        SolrClient client = null;
        try {
            container.start();
            String url = "http://" + container.getHost() + ":" + container.getMappedPort(8983) + "/solr";
            client = new HttpJdkSolrClient.Builder(url).withDefaultCollection("concepts").build();
            client.add(getSolrDocsFromResource());
            client.commit();
            server = client;
        } catch (Exception ex) {
            if (client != null) {
                try {
                    client.close();
                } catch (Exception cleanup) {
                    ex.addSuppressed(cleanup);
                }
            }
            try {
                container.stop();
            } catch (Exception cleanup) {
                ex.addSuppressed(cleanup);
            }
            throw ex;
        }
    }

    private List<SolrInputDocument> getSolrDocsFromResource() throws Exception {
        var stream = Objects.requireNonNull(getClass().getResourceAsStream("/testdata/concepts-from-import-query.csv"));
        try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return reader.lines().filter(line -> !line.isBlank()).map(line -> {
                String[] values = line.split(";", -1);
                SolrInputDocument doc = new SolrInputDocument();
                doc.addField("id", String.format(Locale.ROOT, "%010d", Long.parseLong(values[0])));
                String[] fields = {"concept_id", "concept_code", "concept_name", "concept_class_id", "domain_id",
                        "vocabulary_id", "standard_concept", "invalid_reason", "domain_name", "vocabulary_name",
                        "concept_synonym_name"};
                for (int i = 0; i < fields.length; i++) {
                    if (!values[i].isEmpty()) {
                        doc.addField(fields[i], values[i]);
                    }
                }
                return doc;
            }).toList();
        }
    }
}
