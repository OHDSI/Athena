package com.odysseusinc.athena.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.BasicMDCAdapter;

import static org.junit.jupiter.api.Assertions.*;

class JwtLogRedactionTest {
    @Test
    void redactsMessagesAndNestedDatabaseExceptionsOnEveryAppender(@TempDir Path dir) throws Exception {
        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new BasicMDCAdapter());
        context.putProperty("LOG_PATH", dir.toString());
        context.putProperty("LOG_FILE", dir.resolve("test.log").toString());
        try {
            JoranConfigurator config = new JoranConfigurator();
            config.setContext(context);
            config.doConfigure(getClass().getResource("/logback-spring.xml"));
            var root = context.getLogger("ROOT");
            var search = context.getLogger("com.odysseusinc.athena.api.v1.controller.ConceptSearchController");
            String token = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.fake_signature-1";
            for (String name : new String[]{"CONSOLE", "FILE", "ERRORS_FILE", "SEARCH_FILE"}) {
                var logger = name.equals("SEARCH_FILE") ? search : root;
                var appender = (OutputStreamAppender<ILoggingEvent>) logger.getAppender(name);
                assertTrue(appender.isStarted(), name);
                var cause = new IllegalStateException("Key (token)=(" + token + ") already exists");
                var event = new LoggingEvent(getClass().getName(), logger, Level.ERROR,
                        "Failure for {}", new RuntimeException("wrapper", cause), new Object[]{token});
                String output = new String(appender.getEncoder().encode(event), StandardCharsets.UTF_8);
                assertFalse(output.contains(token), name);
                assertTrue(output.contains("Failure for [REDACTED]"), name);
                assertTrue(output.contains("Key (token)=([REDACTED])"), name);
            }
        } finally {
            context.stop();
        }
    }
}
