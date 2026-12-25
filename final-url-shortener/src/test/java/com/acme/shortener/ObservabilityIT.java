package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import jakarta.servlet.Filter;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.filter.ServerHttpObservationFilter;

/**
 * REQ-13, NFR-2, NFR-3, NFR-5: the Prometheus scrape exposes the request latency histograms, the redirect
 * timer, rate-limit rejections, analytics lag, the click pipeline counters and the cache hit/miss counters.
 * The MockMvc instance also runs the auto-configured HTTP observation filter, so http.server.requests is
 * recorded exactly as in a running server.
 */
class ObservabilityIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    private MockMvc observedMvc;

    @BeforeEach
    void setUpObservedMockMvc() {
        Filter observation = context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .map(FilterRegistrationBean::getFilter)
                .filter(ServerHttpObservationFilter.class::isInstance)
                .map(Filter.class::cast)
                .findFirst()
                .orElseGet(() -> context.getBean(ServerHttpObservationFilter.class));
        observedMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(observation)
                .apply(springSecurity())
                .build();
    }

    @Test
    void prometheusWithOperatorKeyExposesServiceMetrics() throws Exception {
        String client = apiKeyService.create("obs-client", Role.CLIENT).plaintext();
        String operator = apiKeyService.create("obs-operator", Role.OPERATOR).plaintext();
        String alias = "obs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        observedMvc.perform(post("/api/v1/links")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + client)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUrl\":\"https://example.com/obs\",\"alias\":\"" + alias + "\"}"))
                .andExpect(status().isCreated());
        // First redirect misses the cache and fills it, the second one hits it.
        observedMvc.perform(get("/" + alias)).andExpect(status().isFound());
        observedMvc.perform(get("/" + alias)).andExpect(status().isFound());

        String body = observedMvc.perform(get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + operator))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body)
                .contains("http_server_requests_seconds_bucket")
                .contains("http_server_requests_seconds_count")
                .contains("redirect_latency_seconds_bucket")
                .contains("redirect_latency_seconds_count")
                .contains("ratelimit_rejected_total")
                .contains("ratelimit_failopen_total")
                .contains("analytics_lag_seconds")
                .contains("clicks_published_total")
                .contains("clicks_failed_total")
                .contains("clicks_written_total")
                .contains("clicks_dropped_total")
                .contains("redirect_cache_hits_total")
                .contains("redirect_cache_misses_total");
        // Per-endpoint status codes are labelled on the request metric.
        assertThat(body).containsPattern("http_server_requests_seconds_count\\{[^}]*status=\"302\"");
    }

    @Test
    void prometheusRequiresOperatorKey() throws Exception {
        String client = apiKeyService.create("obs-client-2", Role.CLIENT).plaintext();
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, "Bearer " + client))
                .andExpect(status().isForbidden());
    }
}
