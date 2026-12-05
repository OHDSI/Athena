package com.odysseusinc.athena.security.hmac;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.Assert.*;

public class SignedRequestAdmissionTest {
    @ClassRule public static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16.2");
    private static DataSource source;
    private static KeyPair key;
    private static ApiClients clients;

    @BeforeClass public static void setup() throws Exception {
        source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(source).locations("db/migration/share", "db/migration/athena").load().migrate();
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var client = new ApiClients.ApiClient();
        client.setAlgorithm("Ed25519");
        client.setPublicKey(Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        clients = new ApiClients();
        clients.setClients(Map.of("test", client));
    }

    private HmacVerifyingFilter replica() {
        var filter = new HmacVerifyingFilter();
        ReflectionTestUtils.setField(filter, "clients", clients);
        ReflectionTestUtils.setField(filter, "requests", new SignedRequestStore(source));
        return filter;
    }

    private static final String PATH = "/api/s2s/example";
    private static final String AUTH = "Bearer test-user";
    private static final String TYPE = "text/plain";
    private static final byte[] BODY = {1, 2, 3};

    // Independent client implementation of the wire format documented in README.
    private String sign(String nonce, String id) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(bytes)) {
            for (String value : List.of("Athena-S2S-v2", "test", "POST", PATH, "page=1", nonce, id, AUTH, TYPE)) {
                byte[] field = value.getBytes(StandardCharsets.UTF_8);
                data.writeInt(field.length);
                data.write(field);
            }
            data.writeInt(BODY.length);
            data.write(BODY);
        }
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(bytes.toByteArray());
        return Base64.getEncoder().encodeToString(signature.sign());
    }

    private MockHttpServletRequest request(String nonce, String id, String signature) {
        var req = new MockHttpServletRequest("POST", PATH);
        req.setQueryString("page=1");
        req.addHeader("X-Athena-Client-Id", "test");
        req.addHeader("X-Athena-Nonce", nonce);
        req.addHeader("X-Athena-Request-Id", id);
        req.addHeader("X-Athena-Hmac", signature);
        req.addHeader("X-Athena-Auth", AUTH);
        req.setContentType(TYPE);
        req.setContent(BODY);
        return req;
    }

    private int send(HmacVerifyingFilter filter, MockHttpServletRequest request) throws Exception {
        var res = new MockHttpServletResponse();
        filter.doFilter(request, res, (req, rsp) -> {
            assertEquals(true, req.getAttribute(HmacVerifyingFilter.ATTRIBUTE_HMAC_VALID));
            assertArrayEquals(BODY, req.getInputStream().readAllBytes());
            res.setStatus(204);
        });
        return res.getStatus();
    }

    @Test public void signedFieldsMustMatchAndInvalidRequestsCannotConsumeAnId() throws Exception {
        String nonce = Instant.now().toString();
        String id = UUID.randomUUID().toString();
        String signature = sign(nonce, id);
        var filter = replica();
        var changed = request(nonce, id, signature);
        changed.setQueryString("page=2");
        assertEquals(403, send(filter, changed));
        changed = request(nonce, id, signature);
        changed.setRequestURI(PATH + "/other");
        assertEquals(403, send(filter, changed));
        changed = request(nonce, id, signature);
        changed.removeHeader("X-Athena-Auth");
        changed.addHeader("X-Athena-Auth", "Bearer other-fixture");
        assertEquals(403, send(filter, changed));
        changed = request(nonce, id, signature);
        changed.setContent(new byte[]{4});
        assertEquals(403, send(filter, changed));
        assertEquals(204, send(filter, request(nonce, id, signature)));
        assertEquals(403, send(replica(), request(nonce, id, signature)));
        String next = UUID.randomUUID().toString();
        assertEquals(204, send(filter, request(nonce, next, sign(nonce, next))));
    }

    @Test public void concurrentRequestsAcrossReplicasHaveOneWinner() throws Exception {
        String nonce = Instant.now().toString();
        String id = UUID.randomUUID().toString();
        String signature = sign(nonce, id);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> submit = () -> {
                start.await();
                return send(replica(), request(nonce, id, signature));
            };
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            start.countDown();
            assertEquals(List.of(204, 403), java.util.stream.Stream.of(first.get(), second.get()).sorted().toList());
        }
    }

    @Test public void expiredTimestampCannotBeClaimedAfterPruning() {
        var store = new SignedRequestStore(source);
        var id = UUID.randomUUID();
        var now = Instant.now();
        var tolerance = Duration.ofMinutes(1);
        assertTrue(store.claim("client-one", id, now, tolerance));
        assertTrue(store.claim("client-two", id, now, tolerance));
        store.pruneExpired();
        assertFalse(store.claim("client-one", id, now, tolerance));
        assertFalse(store.claim("client-one", UUID.randomUUID(), now.minusSeconds(90), tolerance));
    }
}
