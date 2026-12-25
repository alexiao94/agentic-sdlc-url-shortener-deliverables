package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

/** REQ-11: liveness and readiness probes, plus context start-up with all migrations applied. */
class HealthProbesIT extends AbstractIntegrationTest {

    @Autowired
    @Qualifier("dbHealthIndicator")
    SwitchableHealthIndicator dbHealth;

    @Autowired
    @Qualifier("redisHealthIndicator")
    SwitchableHealthIndicator redisHealth;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void restoreIndicators() {
        dbHealth.forceDown(false);
        redisHealth.forceDown(false);
    }

    @Test
    void contextStartsAndAllMigrationsApply() {
        Integer applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL",
                Integer.class);
        assertThat(applied).isEqualTo(6);
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'",
                String.class);
        assertThat(tables).contains("api_keys", "links", "click_events", "click_daily_stats",
                "set_password_tokens");
    }

    @Test
    void healthzReturns200WithoutAuthentication() throws Exception {
        mockMvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void livenessStaysUpWhenDatabaseIsDown() throws Exception {
        dbHealth.forceDown(true);
        mockMvc.perform(get("/healthz")).andExpect(status().isOk());
    }

    @Test
    void readyzReturns200WhenDatabaseIsUp() throws Exception {
        mockMvc.perform(get("/readyz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void readyzReturns503WhenDatabaseIsDown() throws Exception {
        dbHealth.forceDown(true);
        mockMvc.perform(get("/readyz"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
    }

    @Test
    void readyzStays200WhenRedisIsDown() throws Exception {
        redisHealth.forceDown(true);
        mockMvc.perform(get("/readyz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void actuatorProbePathsArePublic() throws Exception {
        mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    @Test
    void apiWithoutKeyReturns401InEnvelope() throws Exception {
        mockMvc.perform(get("/api/anything"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
    }

    /** Health indicator that runs a real check unless a test forces it DOWN. */
    static final class SwitchableHealthIndicator implements HealthIndicator {

        private final AtomicBoolean forcedDown = new AtomicBoolean();
        private final Supplier<Health> realCheck;

        SwitchableHealthIndicator(Supplier<Health> realCheck) {
            this.realCheck = realCheck;
        }

        void forceDown(boolean down) {
            forcedDown.set(down);
        }

        @Override
        public Health health() {
            if (forcedDown.get()) {
                return Health.down().withDetail("reason", "forced by test").build();
            }
            try {
                return realCheck.get();
            } catch (RuntimeException ex) {
                return Health.down(ex).build();
            }
        }
    }

    /** Replaces the auto-configured 'db' and 'redis' indicators (they back off on these bean names). */
    @TestConfiguration(proxyBeanMethods = false)
    static class SwitchableHealthConfiguration {

        @Bean
        SwitchableHealthIndicator dbHealthIndicator(JdbcTemplate jdbcTemplate) {
            return new SwitchableHealthIndicator(() -> {
                jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                return Health.up().build();
            });
        }

        @Bean
        SwitchableHealthIndicator redisHealthIndicator(RedisConnectionFactory connectionFactory) {
            return new SwitchableHealthIndicator(() -> {
                try (RedisConnection connection = connectionFactory.getConnection()) {
                    connection.ping();
                }
                return Health.up().build();
            });
        }
    }
}
