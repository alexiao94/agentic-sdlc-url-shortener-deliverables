package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import java.util.Arrays;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

/** NFR-1/NFR-2: registration and sign-in p95 below 500 ms with the bcrypt cost of 12. */
@TestPropertySource(properties = "shortener.registration.rate-limit-per-hour=100000")
class RegistrationLatencyIT extends AbstractIntegrationTest {

    private static final String VALID = "Pw-" + UUID.randomUUID();

    private int submit() throws Exception {
        return mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", "lat." + UUID.randomUUID() + "@example.com")
                        .param("password", VALID))
                .andReturn().getResponse().getStatus();
    }

    private int signIn(String email) throws Exception {
        String ip = WebLoginIT.randomIp();
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void p95OfHundredSequentialSubmissionsIsBelow500Ms() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(submit()).isEqualTo(302);
        }
        long[] nanos = new long[100];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            int status = submit();
            nanos[i] = System.nanoTime() - start;
            assertThat(status).isEqualTo(302);
        }
        Arrays.sort(nanos);
        long p95Millis = nanos[94] / 1_000_000;

        assertThat(p95Millis).as("p95 in ms").isLessThan(500);
    }

    @Test
    void p95OfSequentialSignInsIsBelow500Ms() throws Exception {
        String email = "lat-login." + UUID.randomUUID() + "@example.com";
        assertThat(mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID))
                .andReturn().getResponse().getStatus()).isEqualTo(302);
        for (int i = 0; i < 3; i++) {
            assertThat(signIn(email)).isEqualTo(302);
        }
        long[] nanos = new long[40];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            int status = signIn(email);
            nanos[i] = System.nanoTime() - start;
            assertThat(status).isEqualTo(302);
        }
        Arrays.sort(nanos);
        long p95Millis = nanos[37] / 1_000_000;

        assertThat(p95Millis).as("p95 in ms").isLessThan(500);
    }
}
