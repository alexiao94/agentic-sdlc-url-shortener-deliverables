package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.domain.Role;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import com.acme.shortener.service.ApiKeyService;
import com.acme.shortener.service.ApiKeyService.CreatedApiKey;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * REQ-14, REQ-3, NFR-1, NFR-4: log capture across registration, sign-in, failed sign-in, password change,
 * the operator's set-password link and its redemption. No plaintext password, stored hash or set-password
 * token reaches a log line (message, arguments or exception), and the stored hash has a bcrypt prefix.
 */
class NoPasswordLoggedIT extends AbstractIntegrationTest {

    private static final Pattern URL_TOKEN = Pattern.compile("token=([A-Za-z0-9_-]{43})");

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger root;
    private Level previousLevel;

    @Autowired
    AccountService accountService;

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void capture() {
        root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        previousLevel = root.getLevel();
        root.setLevel(Level.DEBUG);
        appender.list.clear();
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void release() {
        root.detachAppender(appender);
        appender.stop();
        root.setLevel(previousLevel);
    }

    private String logOutput() {
        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : List.copyOf(appender.list)) {
            lines.add(event.getFormattedMessage());
            lines.add(String.valueOf(event.getMDCPropertyMap()));
            IThrowableProxy throwable = event.getThrowableProxy();
            if (throwable != null) {
                lines.add(ThrowableProxyUtil.asString(throwable));
            }
        }
        return String.join("\n", lines);
    }

    private MockHttpServletResponse login(String email, String secret) throws Exception {
        return mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", secret))
                .andReturn().getResponse();
    }

    @Test
    void noPasswordHashOrTokenIsLoggedAcrossTheWholeLifecycle() throws Exception {
        String password = "Log-" + UUID.randomUUID();
        String wrong = "Wrong-" + UUID.randomUUID();
        String changed = "Changed-" + UUID.randomUUID();
        String legacySecret = "Legacy-" + UUID.randomUUID();
        String email = "log." + UUID.randomUUID() + "@example.com";
        String legacyEmail = "log.legacy." + UUID.randomUUID() + "@example.com";

        // Registration through the page.
        MockHttpServletResponse registered = mockMvc.perform(post("/app/register").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", password))
                .andReturn().getResponse();
        assertThat(registered.getStatus()).isEqualTo(302);
        // A policy failure and a duplicate.
        mockMvc.perform(post("/app/register").with(csrf())
                .with(r -> {
                    r.setRemoteAddr(WebLoginIT.randomIp());
                    return r;
                })
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("email", email)
                .param("password", password));

        String storedHash = jdbc.queryForObject(
                "SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(email));
        assertThat(storedHash).matches("\\$2[aby]\\$12\\$.{53}").doesNotContain(password);

        // Failed and successful sign-in.
        assertThat(login(email, wrong).getStatus()).isEqualTo(401);
        MockHttpServletResponse signedIn = login(email, password);
        assertThat(signedIn.getStatus()).isEqualTo(302);
        Cookie session = new Cookie(WebSessionRepository.COOKIE_NAME,
                WebLoginIT.cookieValue(WebLoginIT.setCookie(signedIn, WebSessionRepository.COOKIE_NAME).orElseThrow()));

        // Password change, with a wrong current password first.
        assertThat(mockMvc.perform(post("/app/password").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("current", wrong).param("newPassword", changed).param("confirm", changed))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
        assertThat(mockMvc.perform(post("/app/password").with(csrf()).cookie(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("current", password).param("newPassword", changed).param("confirm", changed))
                .andReturn().getResponse().getStatus()).isEqualTo(302);
        String changedHash = jdbc.queryForObject(
                "SELECT password_hash FROM api_keys WHERE email_hash = ?", String.class,
                apiKeyService.hashEmail(email));
        assertThat(changedHash).startsWith("$2").isNotEqualTo(storedHash).doesNotContain(changed);

        // Operator issues a link through the API; the user redeems it.
        CreatedApiKey operator = apiKeyService.create("log-operator", Role.OPERATOR);
        CreatedApiKey legacy = apiKeyService.register(legacyEmail, "Legacy");
        MockHttpServletResponse issued = mockMvc.perform(
                        post("/api/v1/keys/" + legacy.key().id() + "/set-password-link")
                                .header(HttpHeaders.AUTHORIZATION, "Bearer " + operator.plaintext()))
                .andReturn().getResponse();
        assertThat(issued.getStatus()).isEqualTo(201);
        Matcher matcher = URL_TOKEN.matcher(issued.getContentAsString());
        assertThat(matcher.find()).isTrue();
        String token = matcher.group(1);
        assertThat(mockMvc.perform(get("/app/set-password").param("token", token)).andReturn().getResponse()
                .getStatus()).isEqualTo(200);
        assertThat(mockMvc.perform(post("/app/set-password").with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("token", token).param("email", legacyEmail)
                        .param("password", legacySecret).param("confirm", legacySecret))
                .andReturn().getResponse().getStatus()).isEqualTo(302);
        String legacyHash = jdbc.queryForObject("SELECT password_hash FROM api_keys WHERE id = ?", String.class,
                legacy.key().id());
        assertThat(legacyHash).startsWith("$2");
        // A reused token, to exercise the failure path.
        mockMvc.perform(post("/app/set-password").with(csrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("token", token).param("email", legacyEmail)
                .param("password", legacySecret).param("confirm", legacySecret));

        String logs = logOutput();
        assertThat(logs).isNotEmpty();
        Map<String, String> secrets = Map.of(
                "password", password, "wrong password", wrong, "changed password", changed,
                "legacy password", legacySecret, "first hash", storedHash, "changed hash", changedHash,
                "legacy hash", legacyHash, "set-password token", token,
                "operator key", operator.plaintext());
        secrets.forEach((name, value) -> assertThat(logs).as("logs must not contain the %s", name)
                .doesNotContain(value));
        // The hash bodies (salt and digest) must not appear either, whatever the prefix.
        for (String hash : List.of(storedHash, changedHash, legacyHash)) {
            assertThat(logs).doesNotContain(hash.substring(7));
        }
    }
}
