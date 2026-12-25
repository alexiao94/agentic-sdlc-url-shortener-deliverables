package com.acme.shortener.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-9: API key authentication, revocation and role checks on the real filter chain. */
class ApiKeyAuthenticationIT extends AbstractIntegrationTest {

    /** Authenticated callers reach MVC here (404 from no handler), unauthenticated ones get 401. */
    private static final String API_PROBE = "/api/v1/auth-probe";
    private static final String PROMETHEUS = "/actuator/prometheus";

    @Autowired
    ApiKeyService apiKeyService;

    private CreatedApiKey operator() {
        return apiKeyService.create("ops-team", Role.OPERATOR);
    }

    private CreatedApiKey client() {
        return apiKeyService.create("client-team", Role.CLIENT);
    }

    private static MockHttpServletRequestBuilder bearer(MockHttpServletRequestBuilder request, String key) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + key);
    }

    private static void expectUnauthorized(ResultActions result) throws Exception {
        result.andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
    }

    private static void expectForbidden(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.error.message").isNotEmpty());
    }

    @Test
    void missingKeyGets401() throws Exception {
        expectUnauthorized(mockMvc.perform(get(API_PROBE)));
        expectUnauthorized(mockMvc.perform(post("/api/v1/keys")
                .contentType(MediaType.APPLICATION_JSON).content("{\"owner\":\"x\",\"role\":\"CLIENT\"}")));
    }

    @Test
    void malformedAuthorizationHeaderGets401() throws Exception {
        String valid = operator().plaintext();
        for (String header : new String[] {"Basic " + valid, "Bearer", "Bearer ", "Bearer  " + valid,
                "Bearer " + valid + " extra", valid, "Token " + valid}) {
            expectUnauthorized(mockMvc.perform(get(PROMETHEUS).header(HttpHeaders.AUTHORIZATION, header)));
        }
    }

    @Test
    void malformedApiKeyHeaderGets401() throws Exception {
        expectUnauthorized(mockMvc.perform(get(API_PROBE).header(ApiKeyAuthenticationFilter.API_KEY_HEADER, "")));
        expectUnauthorized(mockMvc.perform(get(API_PROBE)
                .header(ApiKeyAuthenticationFilter.API_KEY_HEADER, "has space")));
        expectUnauthorized(mockMvc.perform(get(API_PROBE)
                .header(ApiKeyAuthenticationFilter.API_KEY_HEADER, "x".repeat(300))));
    }

    @Test
    void unknownKeyGets401() throws Exception {
        String unknown = apiKeyService.generateKey();
        expectUnauthorized(mockMvc.perform(bearer(get(API_PROBE), unknown)));
        expectUnauthorized(mockMvc.perform(get(API_PROBE).header(ApiKeyAuthenticationFilter.API_KEY_HEADER, unknown)));
    }

    @Test
    void mismatchedHeadersGet401EvenWhenBothKeysAreValid() throws Exception {
        String first = operator().plaintext();
        String second = operator().plaintext();
        expectUnauthorized(mockMvc.perform(bearer(get(PROMETHEUS), first)
                .header(ApiKeyAuthenticationFilter.API_KEY_HEADER, second)));
    }

    @Test
    void bearerHeaderAuthenticates() throws Exception {
        String key = operator().plaintext();
        mockMvc.perform(bearer(get(PROMETHEUS), key)).andExpect(status().isOk());
    }

    @Test
    void apiKeyHeaderAuthenticates() throws Exception {
        String key = operator().plaintext();
        mockMvc.perform(get(PROMETHEUS).header(ApiKeyAuthenticationFilter.API_KEY_HEADER, key))
                .andExpect(status().isOk());
    }

    @Test
    void bothHeadersWithTheSameKeyAuthenticate() throws Exception {
        String key = operator().plaintext();
        mockMvc.perform(bearer(get(PROMETHEUS), key).header(ApiKeyAuthenticationFilter.API_KEY_HEADER, key))
                .andExpect(status().isOk());
    }

    @Test
    void authenticatedClientPassesTheApiAuthenticationRule() throws Exception {
        String key = client().plaintext();
        // Past security, MVC answers 404 for the unmapped probe path: not 401 and not 403.
        mockMvc.perform(bearer(get(API_PROBE), key)).andExpect(status().isNotFound());
    }

    @Test
    void revokedKeyIsRejectedOnTheVeryNextRequest() throws Exception {
        String admin = operator().plaintext();
        CreatedApiKey target = client();
        mockMvc.perform(bearer(get(API_PROBE), target.plaintext())).andExpect(status().isNotFound());

        mockMvc.perform(bearer(delete("/api/v1/keys/" + target.key().id()), admin))
                .andExpect(status().isNoContent());

        expectUnauthorized(mockMvc.perform(bearer(get(API_PROBE), target.plaintext())));
        expectUnauthorized(mockMvc.perform(get(API_PROBE)
                .header(ApiKeyAuthenticationFilter.API_KEY_HEADER, target.plaintext())));
    }

    @Test
    void revokedOperatorKeyLosesAccessImmediately() throws Exception {
        CreatedApiKey self = operator();
        mockMvc.perform(bearer(get(PROMETHEUS), self.plaintext())).andExpect(status().isOk());

        apiKeyService.revoke(self.key().id());

        expectUnauthorized(mockMvc.perform(bearer(get(PROMETHEUS), self.plaintext())));
    }

    @Test
    void clientGets403OnKeyAdministration() throws Exception {
        String key = client().plaintext();
        expectForbidden(mockMvc.perform(bearer(post("/api/v1/keys"), key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"owner\":\"x\",\"role\":\"OPERATOR\"}")));
        expectForbidden(mockMvc.perform(bearer(delete("/api/v1/keys/1"), key)));
    }

    @Test
    void clientGets403OnPrometheus() throws Exception {
        String key = client().plaintext();
        expectForbidden(mockMvc.perform(bearer(get(PROMETHEUS), key)));
    }

    @Test
    void noKeyGets401OnKeyAdministrationAndPrometheus() throws Exception {
        expectUnauthorized(mockMvc.perform(delete("/api/v1/keys/1")));
        expectUnauthorized(mockMvc.perform(get(PROMETHEUS)));
    }

    @Test
    void publicProbesIgnoreCredentialHeaders() throws Exception {
        mockMvc.perform(get("/healthz").header(HttpHeaders.AUTHORIZATION, "Basic abc"))
                .andExpect(status().isOk());
    }
}
