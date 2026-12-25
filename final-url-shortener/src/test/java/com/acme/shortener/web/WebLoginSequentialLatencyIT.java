package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.service.AccountService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** REQ-3: 20 sign-ins made one at a time each finish in under 1,500 ms. CI-safe on any core count. */
class WebLoginSequentialLatencyIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "Seq-" + UUID.randomUUID();
    private static final int SIGN_INS = 20;
    private static final long CEILING_MILLIS = 1_500;

    @Autowired
    AccountService accountService;

    @Test
    void twentySequentialSignInsEachTakeUnderOneAndAHalfSeconds() throws Exception {
        List<String> emails = new ArrayList<>();
        for (int i = 0; i < SIGN_INS; i++) {
            String email = "seq." + UUID.randomUUID() + "@example.com";
            accountService.register(email, PASSWORD);
            emails.add(email);
        }

        List<Long> millis = new ArrayList<>();
        for (String email : emails) {
            String ip = WebLoginIT.randomIp();
            long start = System.nanoTime();
            int status = mockMvc.perform(post("/app/login").with(csrf())
                            .with(r -> {
                                r.setRemoteAddr(ip);
                                return r;
                            })
                            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                            .param("email", email)
                            .param("password", PASSWORD))
                    .andReturn().getResponse().getStatus();
            millis.add((System.nanoTime() - start) / 1_000_000);
            assertThat(status).isEqualTo(302);
        }

        assertThat(millis).hasSize(SIGN_INS).allSatisfy(ms -> assertThat(ms)
                .as("sign-in time in ms (all: %s)", millis).isLessThan(CEILING_MILLIS));
    }
}
