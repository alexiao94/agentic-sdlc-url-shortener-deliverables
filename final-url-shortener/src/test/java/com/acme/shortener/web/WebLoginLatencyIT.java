package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.service.AccountService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/**
 * NFR-2: p95 of POST /app/login below 500 ms at 20 requests per second (bcrypt cost 12). Needs about 8 cores,
 * so it is tagged "load": excluded from {@code mvn verify}, run with {@code mvn verify -Pload}.
 */
@Tag("load")
class WebLoginLatencyIT extends AbstractIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(WebLoginLatencyIT.class);
    private static final String PASSWORD = "Lat-" + UUID.randomUUID();
    private static final int RATE_PER_SECOND = 20;
    private static final int REQUESTS = 100;

    @Autowired
    AccountService accountService;

    @Autowired
    MeterRegistry meterRegistry;

    private int signIn(String email) throws Exception {
        String ip = WebLoginIT.randomIp();
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", PASSWORD))
                .andReturn().getResponse().getStatus();
    }

    private double totalMillis(String name, String op) {
        Timer timer = meterRegistry.find(name).tag("op", op).timer();
        return timer == null ? 0 : timer.totalTime(TimeUnit.MILLISECONDS);
    }

    private long count(String name, String op) {
        Timer timer = meterRegistry.find(name).tag("op", op).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void p95OfSignInsAtTwentyPerSecondIsBelow500Ms() throws Exception {
        // One account per request: the per-account failure counters are refunded on success, but this keeps
        // the measurement independent of them.
        List<String> emails = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            String email = "lat20." + UUID.randomUUID() + "@example.com";
            accountService.register(email, PASSWORD);
            emails.add(email);
        }
        for (int i = 0; i < 3; i++) {
            assertThat(signIn(emails.get(i))).isEqualTo(302);
        }

        double waitBefore = totalMillis("password.hash.wait", "verify");
        double computeBefore = totalMillis("password.hash.compute", "verify");
        long countBefore = count("password.hash.compute", "verify");

        ExecutorService pool = Executors.newFixedThreadPool(64);
        try {
            long intervalNanos = TimeUnit.SECONDS.toNanos(1) / RATE_PER_SECOND;
            long begin = System.nanoTime();
            List<Future<long[]>> futures = new ArrayList<>();
            for (int i = 0; i < REQUESTS; i++) {
                long scheduled = begin + i * intervalNanos;
                long wait = scheduled - System.nanoTime();
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
                String email = emails.get(i);
                futures.add(pool.submit(() -> {
                    long start = System.nanoTime();
                    int status = signIn(email);
                    return new long[] {System.nanoTime() - start, status};
                }));
            }
            long[] nanos = new long[REQUESTS];
            int failures = 0;
            for (int i = 0; i < REQUESTS; i++) {
                long[] result = futures.get(i).get(60, TimeUnit.SECONDS);
                // Any 5xx or 429 is a failure of the load run, as is anything other than the sign-in redirect.
                if (result[1] >= 500 || result[1] == 429 || result[1] != 302) {
                    failures++;
                }
                nanos[i] = result[0];
            }
            Arrays.sort(nanos);
            long p95Millis = nanos[(int) Math.ceil(REQUESTS * 0.95) - 1] / 1_000_000;

            long verifies = Math.max(1, count("password.hash.compute", "verify") - countBefore);
            String split = String.format("p95=%d ms, cpus=%d, verifies=%d, mean permit wait=%.1f ms,"
                            + " mean bcrypt compute=%.1f ms",
                    p95Millis, Runtime.getRuntime().availableProcessors(), verifies,
                    (totalMillis("password.hash.wait", "verify") - waitBefore) / verifies,
                    (totalMillis("password.hash.compute", "verify") - computeBefore) / verifies);
            LOG.info("WebLoginLatencyIT baseline: {}", split);

            assertThat(failures).as("sign-ins answered with 5xx, 429 or not 302 (measured p95 %d ms)", p95Millis)
                    .isZero();
            assertThat(p95Millis).as("p95 in ms at %d req/s (measured p95 = %d ms) [%s]", RATE_PER_SECOND,
                    p95Millis, split).isLessThan(500);
        } finally {
            pool.shutdownNow();
        }
    }
}
