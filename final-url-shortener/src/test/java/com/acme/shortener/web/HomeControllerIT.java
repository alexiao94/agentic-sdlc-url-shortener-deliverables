package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.security.SecurityConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-1..3 / NFR-1 / NFR-2: / and /app redirect to the public homepage /app/, without touching any store. */
class HomeControllerIT extends AbstractIntegrationTest {

    @Autowired
    MeterRegistry meterRegistry;

    private long connectionAcquisitions() {
        return meterRegistry.find("hikaricp.connections.acquire").timers().stream()
                .mapToLong(Timer::count).sum();
    }

    @Test
    void rootRedirectsToTheWebInterfaceWithoutCookies() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/app/"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store")))
                .andReturn().getResponse();

        assertThat(response.getHeader("Location")).doesNotContain("swagger-ui");
        assertThat(response.getHeaders("Set-Cookie")).isEmpty();
    }

    @Test
    void swaggerUiIsStillServed() throws Exception {
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
    }

    @Test
    void appRedirectsAnonymousVisitorsToTheHomepage() throws Exception {
        mockMvc.perform(get("/app"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/app/"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, Matchers.containsString("no-store")));
    }

    @Test
    void headRootAndAppRedirectLikeGet() throws Exception {
        mockMvc.perform(head("/"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/app/"));
        mockMvc.perform(head("/app"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/app/"));
    }

    @Test
    void homepageIsServedAsHtmlWithSecurityHeaders() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(get("/app/"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, Matchers.startsWith("text/html")))
                .andExpect(header().string("Content-Security-Policy", SecurityConfig.WEB_CSP))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andReturn().getResponse();

        assertThat(response.getContentAsString()).contains("href=\"/app/login\"")
                .doesNotContain("<style").doesNotContainPattern("\\son[a-z]+=");
        mockMvc.perform(head("/app/")).andExpect(status().isOk());
    }

    @Test
    void followingTheRedirectFromRootAndAppGives200InOneHop() throws Exception {
        for (String start : new String[] {"/", "/app"}) {
            String location = mockMvc.perform(get(start)).andExpect(status().isFound())
                    .andReturn().getResponse().getHeader("Location");
            mockMvc.perform(get(location))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CONTENT_TYPE, Matchers.startsWith("text/html")));
        }
    }

    @Test
    void twentyAnonymousRequestsAreNeverBlockedAndRunNoSql() throws Exception {
        long before = connectionAcquisitions();
        long started = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            for (String path : new String[] {"/", "/app", "/app/"}) {
                int code = mockMvc.perform(get(path)).andReturn().getResponse().getStatus();
                assertThat(code).isNotIn(401, 403, 429);
            }
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(connectionAcquisitions()).isEqualTo(before);
        // Loose check: 60 in-process requests, no store access.
        assertThat(elapsedMs).isLessThan(5_000);
    }
}
