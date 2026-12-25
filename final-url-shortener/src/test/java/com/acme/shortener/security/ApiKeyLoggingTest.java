package com.acme.shortener.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.service.ApiKeyService;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-14: plaintext API keys, passwords, hashes and e-mails never appear in the log output, even at DEBUG. */
@ExtendWith(OutputCaptureExtension.class)
class ApiKeyLoggingTest extends AbstractIntegrationTest {

    private static final List<String> VERBOSE_LOGGERS = List.of(
            "com.acme.shortener", "org.springframework.security", "org.springframework.web",
            "org.springframework.jdbc");

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    private final LoggingSystem loggingSystem = LoggingSystem.get(getClass().getClassLoader());

    @BeforeEach
    void enableDebugLogging() {
        VERBOSE_LOGGERS.forEach(name -> loggingSystem.setLogLevel(name, LogLevel.DEBUG));
    }

    @AfterEach
    void restoreLogging() {
        VERBOSE_LOGGERS.forEach(name -> loggingSystem.setLogLevel(name, null));
    }

    @Test
    void plaintextKeysAreAbsentFromLogsDuringAuthenticatedRequests(CapturedOutput output) throws Exception {
        String operatorKey = apiKeyService.create("ops-logging", Role.OPERATOR).plaintext();

        mockMvc.perform(get("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, "Bearer " + operatorKey))
                .andExpect(status().isOk());
        String created = mockMvc.perform(post("/api/v1/keys")
                        .header(ApiKeyAuthenticationFilter.API_KEY_HEADER, operatorKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"owner\":\"logging-client\",\"role\":\"CLIENT\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String clientKey = JsonPath.read(created, "$.apiKey");
        mockMvc.perform(get("/api/v1/auth-probe").header(HttpHeaders.AUTHORIZATION, "Bearer " + clientKey))
                .andExpect(status().isNotFound());
        String unknownKey = apiKeyService.generateKey();
        mockMvc.perform(get("/api/v1/auth-probe").header(HttpHeaders.AUTHORIZATION, "Bearer " + unknownKey))
                .andExpect(status().isUnauthorized());

        String logs = output.getAll();
        // The capture works: the DEBUG security and service logs of these requests are present.
        assertThat(logs).contains("Created API key id=");
        assertThat(logs).doesNotContain(operatorKey).doesNotContain(clientKey).doesNotContain(unknownKey);
    }

    /** A registration leaks neither the password, nor its hash, nor the e-mail into logs or responses. */
    @Test
    void passwordHashAndEmailAreAbsentFromLogsDuringRegistration(CapturedOutput output) throws Exception {
        String email = "logging." + UUID.randomUUID() + "@example.com";
        String secret = "Pw-" + UUID.randomUUID();

        MockHttpServletResponse success = mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", secret)
                        .with(r -> {
                            r.setRemoteAddr("10.77.1." + (1 + (int) (Math.random() * 250)));
                            return r;
                        }))
                .andExpect(status().isFound())
                .andReturn().getResponse();
        // A duplicate submission goes through the rejection path.
        MockHttpServletResponse duplicate = mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email.toUpperCase())
                        .param("password", secret))
                .andExpect(status().isConflict())
                .andReturn().getResponse();
        // A policy violation too.
        mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", "other." + email)
                        .param("password", "short"))
                .andExpect(status().isBadRequest());

        String hash = jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(email));
        String logs = output.getAll();
        // The capture works: the registration outcomes are logged (without personal data).
        assertThat(logs).contains("Registered web account id=");
        assertThat(logs).doesNotContain(secret).doesNotContain(hash)
                .doesNotContain(email).doesNotContain(email.toUpperCase());
        assertThat(success.getContentAsString()).doesNotContain(secret);
        assertThat(duplicate.getContentAsString()).doesNotContain(secret);
    }

    /** The password submitted to the web sign-in is in no log, response body, header or URL. */
    @Test
    void passwordSubmittedToWebSignInIsAbsentFromLogsResponsesAndUrls(CapturedOutput output) throws Exception {
        String email = "signin-log." + UUID.randomUUID() + "@example.com";
        String secret = "Pw-" + UUID.randomUUID();
        String wrong = "Wrong-" + UUID.randomUUID();
        mockMvc.perform(post("/app/register").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", secret)
                        .with(r -> {
                            r.setRemoteAddr("10.78.1." + (1 + (int) (Math.random() * 250)));
                            return r;
                        }))
                .andExpect(status().isFound());

        MockHttpServletResponse success = mockMvc.perform(post("/app/login").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", secret)
                        .with(r -> {
                            r.setRemoteAddr("10.79.1." + (1 + (int) (Math.random() * 250)));
                            return r;
                        }))
                .andExpect(status().isFound())
                .andReturn().getResponse();
        MockHttpServletResponse failure = mockMvc.perform(post("/app/login").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", wrong)
                        .with(r -> {
                            r.setRemoteAddr("10.80.1." + (1 + (int) (Math.random() * 250)));
                            return r;
                        }))
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse();

        assertThat(success.getRedirectedUrl()).isEqualTo("/app/links/new").doesNotContain(secret);
        assertThat(success.getContentAsString()).doesNotContain(secret);
        assertThat(failure.getRedirectedUrl()).isNull();
        assertThat(failure.getContentAsString()).contains("Invalid e-mail or password")
                .doesNotContain(wrong).doesNotContain(email);
        for (MockHttpServletResponse response : List.of(success, failure)) {
            for (String name : response.getHeaderNames()) {
                assertThat(response.getHeaders(name)).noneMatch(v -> v.contains(secret) || v.contains(wrong));
            }
        }

        String hash = jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(email));
        String logs = output.getAll();
        // The capture works: the sign-in outcomes are logged (without the password).
        assertThat(logs).contains("Web sign-in succeeded").contains("Web sign-in rejected");
        assertThat(logs).doesNotContain(secret).doesNotContain(wrong).doesNotContain(hash).doesNotContain(email);
    }
}
