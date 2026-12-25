package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.PasswordHasher;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** REQ-2: every sign-in performs exactly one bcrypt comparison, at cost 12. CI-safe: no timing, no concurrency. */
class WebLoginHashCountIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "Cnt-" + UUID.randomUUID();
    private static final String WRONG = "Wrong-" + UUID.randomUUID();

    @Autowired
    AccountService accountService;

    @Autowired
    MeterRegistry meterRegistry;

    @Autowired
    PasswordHasher passwordHasher;

    @Autowired
    ShortenerProperties properties;

    private long computeCount() {
        return meterRegistry.find(PasswordHasher.COMPUTE_TIMER).timers().stream().mapToLong(Timer::count).sum();
    }

    private int signIn(String email, String password) throws Exception {
        String ip = WebLoginIT.randomIp();
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", password))
                .andReturn().getResponse().getStatus();
    }

    private String account() {
        String email = "count." + UUID.randomUUID() + "@example.com";
        accountService.register(email, PASSWORD);
        return email;
    }

    @Test
    void successfulSignInCountsExactlyOneComparison() throws Exception {
        String email = account();
        long before = computeCount();

        assertThat(signIn(email, PASSWORD)).isEqualTo(302);

        assertThat(computeCount() - before).isEqualTo(1);
    }

    @Test
    void wrongPasswordForKnownEmailCountsExactlyOneComparison() throws Exception {
        String email = account();
        long before = computeCount();

        assertThat(signIn(email, WRONG)).isEqualTo(401);

        assertThat(computeCount() - before).isEqualTo(1);
    }

    @Test
    void unknownEmailCountsExactlyOneComparison() throws Exception {
        long before = computeCount();

        assertThat(signIn("count.unknown." + UUID.randomUUID() + "@example.com", WRONG)).isEqualTo(401);

        assertThat(computeCount() - before).isEqualTo(1);
    }

    @Test
    void bcryptCostIsTwelve() {
        assertThat(properties.auth().bcryptCost()).isEqualTo(12);
        assertThat(PasswordHasher.MIN_COST).isEqualTo(12);
        assertThat(passwordHasher.hash(PASSWORD)).startsWith("$2b$12$");
    }
}
