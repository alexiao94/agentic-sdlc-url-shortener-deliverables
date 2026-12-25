package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.security.WebSessionRepository;
import com.acme.shortener.service.AccountService;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

/** REQ-7: sign-out is POST only, needs the CSRF token, ends the session and expires the cookie. */
class WebLogoutIT extends AbstractIntegrationTest {

    private static final String VALID = "Pw-" + UUID.randomUUID();

    @Autowired
    AccountService accountService;

    @Autowired
    StringRedisTemplate redis;

    private Cookie signIn() throws Exception {
        String email = "logout." + UUID.randomUUID() + "@example.com";
        accountService.register(email, VALID);
        MockHttpServletResponse response = mockMvc.perform(post("/app/login").with(csrf())
                        .with(r -> {
                            r.setRemoteAddr(WebLoginIT.randomIp());
                            return r;
                        })
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("email", email)
                        .param("password", VALID))
                .andExpect(status().isFound())
                .andReturn().getResponse();
        String header = WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow();
        return new Cookie(WebSessionRepository.COOKIE_NAME, WebLoginIT.cookieValue(header));
    }

    @Test
    void signedInPagesOfferAPostSignOutFormAndAChangePasswordLink() throws Exception {
        Cookie cookie = signIn();

        String html = mockMvc.perform(get("/app/links/new").cookie(cookie)).andReturn().getResponse()
                .getContentAsString();

        assertThat(html).contains("<form class=\"sign-out\" method=\"post\" action=\"/app/logout\">")
                .containsPattern("name=\"_csrf\" value=\"[^\"]+\"")
                .contains(">Sign out</button>")
                .contains("<a id=\"change-password-link\" href=\"/app/password\">Change password</a>");
    }

    @Test
    void postLogoutDeletesTheSessionExpiresTheCookieAndRedirectsToLogin() throws Exception {
        Cookie cookie = signIn();

        MockHttpServletResponse response = mockMvc.perform(post("/app/logout").with(csrf()).cookie(cookie))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"))
                .andReturn().getResponse();

        String cleared = WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME).orElseThrow();
        WebLoginIT.assertCookieAttributes(cleared, "Max-Age=0", "Path=/app", "HttpOnly");
        assertThat(redis.hasKey(WebLoginIT.redisKey(cookie.getValue()))).isFalse();
        // The old cookie no longer opens protected pages.
        mockMvc.perform(get("/app/links/new").cookie(cookie))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/app/login"));
    }

    @Test
    void getLogoutDoesNotSignOut() throws Exception {
        Cookie cookie = signIn();

        mockMvc.perform(get("/app/logout").cookie(cookie));

        assertThat(redis.hasKey(WebLoginIT.redisKey(cookie.getValue()))).isTrue();
        MockHttpServletResponse page = mockMvc.perform(get("/app/links/new").cookie(cookie)).andReturn()
                .getResponse();
        assertThat(page.getStatus()).isEqualTo(200);
    }

    @Test
    void postLogoutWithoutCsrfTokenIs403AndTheSessionStaysValid() throws Exception {
        Cookie cookie = signIn();

        MockHttpServletResponse response = mockMvc.perform(post("/app/logout").cookie(cookie))
                .andExpect(status().isForbidden())
                .andReturn().getResponse();

        assertThat(WebLoginIT.setCookie(response, WebSessionRepository.COOKIE_NAME)).isEmpty();
        assertThat(redis.hasKey(WebLoginIT.redisKey(cookie.getValue()))).isTrue();
        assertThat(mockMvc.perform(get("/app/links/new").cookie(cookie)).andReturn().getResponse().getStatus())
                .isEqualTo(200);
    }
}
