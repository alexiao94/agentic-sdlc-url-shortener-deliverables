package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.service.AccountService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * NFR-3, REQ-5: a failed sign-in for an unknown e-mail and for a wrong password give the same status and body,
 * and their median timings differ by less than 50 ms over 50 samples each (a dummy hash is checked for unknown
 * accounts).
 */
class WebLoginTimingIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "Time-" + UUID.randomUUID();
    private static final String WRONG = "Wrong-" + UUID.randomUUID();
    private static final int SAMPLES = 50;

    @Autowired
    AccountService accountService;

    private record Sample(long nanos, int status, String body) {
    }

    private Sample attempt(String email) throws Exception {
        String ip = WebLoginIT.randomIp();
        long start = System.nanoTime();
        MockHttpServletResponse response = mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(ip);
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", WRONG))
                .andReturn().getResponse();
        long elapsed = System.nanoTime() - start;
        return new Sample(elapsed, response.getStatus(),
                WebLoginIT.normalised(response.getContentAsString()));
    }

    private static long medianMillis(List<Sample> samples) {
        long[] nanos = samples.stream().mapToLong(Sample::nanos).sorted().toArray();
        return nanos[nanos.length / 2] / 1_000_000;
    }

    @Test
    void unknownAndWrongPasswordHaveEqualResponsesAndTimings() throws Exception {
        // Five failures per account are allowed per window, so spread the wrong-password samples.
        List<String> known = new ArrayList<>();
        for (int i = 0; i < SAMPLES / 5 + 1; i++) {
            String email = "timing." + UUID.randomUUID() + "@example.com";
            accountService.register(email, PASSWORD);
            known.add(email);
        }
        // Warm-up of both paths (JIT, connection pool, bcrypt).
        attempt(known.getLast());
        attempt("timing.warm." + UUID.randomUUID() + "@example.com");

        List<Sample> wrong = new ArrayList<>();
        List<Sample> unknown = new ArrayList<>();
        for (int i = 0; i < SAMPLES; i++) {
            wrong.add(attempt(known.get(i / 5)));
            unknown.add(attempt("timing.unknown." + UUID.randomUUID() + "@example.com"));
        }

        for (int i = 0; i < SAMPLES; i++) {
            assertThat(wrong.get(i).status()).isEqualTo(401);
            assertThat(unknown.get(i).status()).isEqualTo(wrong.get(i).status());
            assertThat(unknown.get(i).body()).isEqualTo(wrong.get(i).body());
        }
        long difference = Math.abs(medianMillis(wrong) - medianMillis(unknown));
        assertThat(difference).as("median timing difference in ms (wrong %d, unknown %d)",
                medianMillis(wrong), medianMillis(unknown)).isLessThan(50);
        assertThat(Arrays.asList(wrong.size(), unknown.size())).containsOnly(SAMPLES);
    }
}
