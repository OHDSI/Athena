package com.odysseusinc.athena.repositories.athena;

import com.odysseusinc.athena.TestConfiguration;
import com.odysseusinc.athena.glue.LocalEnvironmentInitializer;
import com.odysseusinc.athena.service.security.RevokedTokenStore;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import static org.junit.jupiter.api.Assertions.assertTrue;

@ContextConfiguration(initializers = LocalEnvironmentInitializer.class)
@SpringBootTest(classes = TestConfiguration.class,
        properties = "spring.main.allow-bean-definition-overriding=true")
@ActiveProfiles("test")
class ConcurrentLogoutTest {
    @Autowired
    private RevokedTokenStore store;

    @Autowired
    private RevokedTokenRepository repository;

    @Test
    void concurrentRevocationsCommitOnceAndRemainIdempotent() throws Exception {
        String token = UUID.randomUUID().toString();
        var start = new CyclicBarrier(4);
        try (var executor = Executors.newFixedThreadPool(start.getParties())) {
            var requests = IntStream.range(0, start.getParties()).mapToObj(i -> executor.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                store.invalidate(token);
                return null;
            })).toList();
            for (var request : requests) {
                request.get(20, TimeUnit.SECONDS);
            }
            store.invalidate(token);
            assertTrue(store.contains(token));
        } finally {
            repository.findByToken(token).ifPresent(repository::delete);
        }
    }
}
