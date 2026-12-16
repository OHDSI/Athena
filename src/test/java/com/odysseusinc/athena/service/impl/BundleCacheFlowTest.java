package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.TestConfiguration;
import com.odysseusinc.athena.exceptions.LicenseException;
import com.odysseusinc.athena.glue.LocalEnvironmentInitializer;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.athena.SavedFile;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.repositories.athena.VocabularyConversionRepository;
import com.odysseusinc.athena.service.DownloadShareService;
import com.odysseusinc.athena.service.VocabularyReleaseVersionService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.job.BundleGenerationQueueService;
import com.odysseusinc.athena.service.mail.EmailService;
import com.odysseusinc.athena.util.CDMVersion;
import com.odysseusinc.athena.util.DownloadBundleStatus;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = TestConfiguration.class, properties = {
        "spring.main.allow-bean-definition-overriding=true", "athena.url=https://athena.example.org"})
@DirtiesContext
@ContextConfiguration(initializers = LocalEnvironmentInitializer.Isolated.class)
@ActiveProfiles("test")
class BundleCacheFlowTest {
    @TempDir static Path store;
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("files.store.path", () -> store.toString());
    }

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired @Qualifier("dataSourceAthenaDB") DataSource app;
    @Autowired @Qualifier("dataSourceAthenaV5") DataSource source;
    @Autowired BundleGenerationService generator;
    @Autowired BundleGenerationQueueService queue;
    @Autowired VocabularyConversionRepository conversions;
    @Autowired VocabularyReleaseVersionService versions;
    @Autowired VocabularyService vocabularies;
    @Autowired DownloadShareService shares;
    @Autowired UserService users;
    @MockitoBean EmailService mail;
    @MockitoSpyBean SaverService writer;
    private MockMvc mvc;

    @Test
    void prebuildAndReuseBytesWithoutSharingGrantsOrHistory() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        var db = JdbcClient.create(app);
        db.sql("""
                INSERT INTO users (id, login, email)
                SELECT i, 'test' || i, 'test' || i || '@example.org' FROM generate_series(801,804) i
                """).update();
        var a = users.get(801L);
        var b = users.get(802L);
        var first = users.get(803L);
        var second = users.get(804L);
        var defaults = conversions.defaultBundleIds();
        assertEquals(59, defaults.size());
        var selected = db.sql("""
                SELECT vocabulary_id_v4 FROM vocabulary_conversion
                WHERE click_default IS NOT NULL AND omop_req IS NULL ORDER BY vocabulary_id_v4
                """).query(Integer.class).list();

        assertTrue(queue.tryWarmup("warm-test", "default"));
        assertTrue(queue.claimNext("competing").isEmpty());
        assertFalse(queue.tryWarmup("competing", "default"));
        db.sql("UPDATE bundle_warmup SET heartbeat = now() - interval '1 day'").update();
        assertThrows(IllegalStateException.class, () -> queue.renewWarmup("warm-test"));
        generator.warmDefault();
        generator.warmDefault();
        verify(writer, times(1)).write(any(), any(), any(), any(), any());
        verifyNoInteractions(mail);
        assertEquals(0, db.sql("SELECT count(*) FROM download_bundle").query(Integer.class).single());
        assertEquals(0, db.sql("SELECT count(*) FROM saved_file").query(Integer.class).single());

        // Make one default vocabulary restricted to exercise real licence checks on hits.
        db.sql("UPDATE vocabulary_conversion SET available = 'License required' WHERE vocabulary_id_v4 = 1").update();
        for (var owner : List.of(a, b)) {
            vocabularies.grantLicenses(owner, List.of(1), users.get(1L));
        }
        assertThrows(LicenseException.class, () -> submit(first, selected));
        var one = generate(submit(a, selected));
        var two = generate(submit(b, selected.reversed()));
        verify(writer, times(1)).write(any(), any(), any(), any(), any());
        assertNotEquals(one.getUuid(), two.getUuid());
        assertNotEquals(one.getDownloadKey(), two.getDownloadKey());
        assertTrue(one.isCpt4());
        assertTrue(one.getFiles().stream().map(SavedFile::getRealName).toList().contains("CONCEPT_CPT4.csv"));
        assertEquals(one.getFiles().size(), two.getFiles().size());
        assertEquals(1, vocabularies.getDownloadHistory(a).size());
        assertEquals(one.getId(), vocabularies.getDownloadHistory(a).getFirst().getId());
        assertEquals(two.getId(), vocabularies.getDownloadHistory(b).getFirst().getId());
        assertEquals(-1L, Files.mismatch(store.resolve(one.getUuid() + ".zip"), store.resolve(two.getUuid() + ".zip")));

        shares.change(one.getId(), List.of(first.getEmail(), second.getEmail()), a);
        var removed = grant(one, first);
        var retained = grant(one, second);
        byte[] zip = Files.readAllBytes(store.resolve(one.getUuid() + ".zip"));
        var firstPart = mvc.perform(get("/api/v1/vocabularies/zip/{uuid}", one.getUuid())
                        .param("access", removed.toString()).header("Range", "bytes=0-31"))
                .andExpect(status().isPartialContent())
                .andExpect(content().bytes(java.util.Arrays.copyOf(zip, 32)))
                .andReturn().getResponse();
        String tag = firstPart.getHeader("ETag");
        assertNotNull(tag);
        resume(one, removed, tag, 206);
        assertEquals(1, db.sql("SELECT count(*) FROM download_history").query(Integer.class).single());
        download(two, one.getDownloadKey(), 403);
        shares.change(one.getId(), List.of(second.getEmail()), a);
        download(one, removed, 403);
        resume(one, removed, tag, 403);
        resume(one, retained, tag, 206);
        resume(one, one.getDownloadKey(), tag, 206);
        download(one, retained, 200);
        download(one, one.getDownloadKey(), 200);
        assertTrue(vocabularies.getDownloadHistory(first).isEmpty());
        assertEquals(1, vocabularies.getDownloadHistory(second).size());
        var waiting = submit(a, selected);
        db.sql("DELETE FROM licenses WHERE user_id = 801").update();
        var claim = queue.claimNext("test").orElseThrow();
        assertEquals(waiting.getId(), claim.bundleId());
        generator.generateBundle(claim.bundleId(), claim.workerId());
        assertEquals(DownloadBundleStatus.FAILED, vocabularies.getDownloadBundle(waiting.getUuid()).getStatus());
        assertFalse(Files.exists(store.resolve(waiting.getUuid() + ".zip")));
        download(one, retained, 403);
        resume(one, retained, tag, 403);
        resume(one, one.getDownloadKey(), tag, 403);
        download(one, one.getDownloadKey(), 403);
        download(two, two.getDownloadKey(), 200);
        assertEquals(List.of(801L, 801L, 801L, 802L),
                db.sql("SELECT user_id FROM download_history ORDER BY id").query(Long.class).list());

        // A second selection uses the same cache even when it was first built on demand.
        var custom = generate(submit(b, List.of(2, 8)));
        var repeat = generate(submit(b, List.of(8, 2)));
        assertFalse(custom.isCpt4());
        assertNotEquals(custom.getDownloadKey(), repeat.getDownloadKey());
        verify(writer, times(2)).write(any(), any(), any(), any(), any());

        JdbcClient.create(source).sql("""
                UPDATE vocabulary SET vocabulary_version = 'v5.0 01-DEC-26' WHERE vocabulary_id = 'None'
                """).update();
        var pending = submit(b, selected);
        generator.warmDefault();
        verify(writer, times(2)).write(any(), any(), any(), any(), any());
        assertFalse(queue.tryWarmup("competing", "unused"));
        generate(pending);
        generator.warmDefault();
        verify(writer, times(3)).write(any(), any(), any(), any(), any());
        JdbcClient.create(source).sql("""
                UPDATE vocabulary SET vocabulary_version = 'v5.0 02-DEC-26' WHERE vocabulary_id = 'None'
                """).update();
        generator.warmDefault();
        generate(submit(b, selected));
        verify(writer, times(4)).write(any(), any(), any(), any(), any());

        String key = db.sql("SELECT completed_key FROM bundle_warmup").query(String.class).single();
        Path cached = store.resolve(".bundle-cache/" + key + ".bin");
        Files.delete(cached);
        Files.writeString(cached, "damaged");
        generate(submit(b, selected));
        generate(submit(b, selected));
        verify(writer, times(5)).write(any(), any(), any(), any(), any());
    }

    private DownloadBundle submit(AthenaUser user, List<Integer> ids) {
        return vocabularies.saveBundle("Bundle " + user.getId(), ids, user,
                CDMVersion.V5, versions.getCurrent(), false, null);
    }

    private DownloadBundle generate(DownloadBundle submitted) {
        var claim = queue.claimNext("test").orElseThrow();
        assertEquals(submitted.getId(), claim.bundleId());
        generator.generateBundle(claim.bundleId(), claim.workerId());
        var bundle = vocabularies.getDownloadBundle(submitted.getUuid());
        assertEquals(DownloadBundleStatus.READY, bundle.getStatus(), bundle.getGenerationFailure());
        return bundle;
    }

    private UUID grant(DownloadBundle bundle, AthenaUser recipient) {
        return shares.getBundleShares(bundle).stream().filter(s -> s.getUserEmail().equals(recipient.getEmail()))
                .findFirst().orElseThrow().getDownloadKey();
    }

    private void resume(DownloadBundle bundle, UUID key, String tag, int expected) throws Exception {
        var result = mvc.perform(get("/api/v1/vocabularies/zip/{uuid}", bundle.getUuid())
                        .param("access", key.toString()).header("Range", "bytes=32-").header("If-Range", tag))
                .andExpect(status().is(expected));
        if (expected == 206) {
            byte[] zip = Files.readAllBytes(store.resolve(bundle.getUuid() + ".zip"));
            result.andExpect(header().string("Content-Range", "bytes 32-" + (zip.length - 1) + "/" + zip.length))
                    .andExpect(content().bytes(java.util.Arrays.copyOfRange(zip, 32, zip.length)));
        } else {
            result.andExpect(header().doesNotExist("Content-Range"))
                    .andExpect(header().doesNotExist("ETag"));
        }
    }

    private void download(DownloadBundle bundle, UUID key, int expected) throws Exception {
        var result = mvc.perform(get("/api/v1/vocabularies/zip/{uuid}", bundle.getUuid())
                .param("access", key.toString())).andExpect(status().is(expected));
        if (expected == 200) {
            result.andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                    .andExpect(content().bytes(Files.readAllBytes(store.resolve(bundle.getUuid() + ".zip"))));
        }
    }
}
