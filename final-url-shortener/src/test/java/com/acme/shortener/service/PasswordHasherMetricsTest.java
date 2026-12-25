package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class PasswordHasherMetricsTest {

    @Test
    void timersAreRegisteredAfterHashAndVerify() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PasswordHasher hasher = new PasswordHasher(12, 2, registry);

        String hash = hasher.hash("metrics-password-1");
        assertThat(hasher.matches("metrics-password-1", hash)).isTrue();
        hasher.matchesDummy("x");

        for (String op : new String[] {"hash", "verify", "dummy"}) {
            assertThat(registry.get("password.hash.wait").tag("op", op).timer().count()).isEqualTo(1);
            assertThat(registry.get("password.hash.compute").tag("op", op).timer().count()).isEqualTo(1);
        }
    }
}
