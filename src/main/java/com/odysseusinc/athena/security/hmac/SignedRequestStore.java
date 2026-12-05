package com.odysseusinc.athena.security.hmac;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class SignedRequestStore {
    private final JdbcClient jdbc;

    SignedRequestStore(@Qualifier("dataSourceAthenaDB") DataSource source) {
        this.jdbc = JdbcClient.create(source);
    }

    // Only verified signatures reach this point. The database clock and unique key make
    // admission atomic across replicas, including a restart or concurrent expiry cleanup.
    boolean claim(String clientId, UUID id, Instant timestamp, Duration tolerance) {
        return jdbc.sql("""
                INSERT INTO s2s_used_requests (client_id, request_id, expires_at)
                SELECT :client, :id, :expires
                WHERE statement_timestamp() >= :starts AND statement_timestamp() < :expires
                ON CONFLICT (client_id, request_id) DO NOTHING
                """).param("client", clientId).param("id", id)
                .param("starts", Timestamp.from(timestamp.minus(tolerance)))
                .param("expires", Timestamp.from(timestamp.plus(tolerance))).update() == 1;
    }

    @Scheduled(fixedDelayString = "PT5M")
    void pruneExpired() {
        jdbc.sql("DELETE FROM s2s_used_requests WHERE expires_at <= statement_timestamp()").update();
    }
}
