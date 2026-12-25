package com.acme.shortener;

import static org.hamcrest.Matchers.hasLength;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** Full-stack tests: real Spring context, real H2 database, real Flyway migrations. */
@SpringBootTest
@ActiveProfiles("test")
class LinkApiIntegrationTest {

    @Autowired
    WebApplicationContext context;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    ResultActions create(String json) throws Exception {
        return mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    String createCode(String url) throws Exception {
        String body = create("{\"url\":\"" + url + "\"}").andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.code");
    }

    @Test
    void createReturnsShortLink() throws Exception {
        create("{\"url\":\"https://example.com/a?b=1\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code", hasLength(7)))
                .andExpect(jsonPath("$.shortUrl", startsWith("http://sho.rt/")))
                .andExpect(jsonPath("$.url").value("https://example.com/a?b=1"))
                .andExpect(header().string("Location", startsWith("/api/v1/links/")));
    }

    @Test
    void redirectIsCountedInStats() throws Exception {
        String code = createCode("https://example.com/page");
        mvc.perform(get("/" + code).header("Referer", "https://News.example.org/post/1?u=me"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://example.com/page"))
                .andExpect(header().string("Cache-Control", "no-store, private"));
        mvc.perform(get("/" + code));
        mvc.perform(get("/api/v1/links/" + code + "/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(2))
                .andExpect(jsonPath("$.uniqueVisitors").value(1))
                .andExpect(jsonPath("$.clicksByDay.length()").value(1))
                .andExpect(jsonPath("$.topReferrers[0].clicks").value(1))
                .andExpect(jsonPath("$.topReferrers[?(@.referrer=='news.example.org')]").exists());
    }

    @Test
    void customAliasConflictIs409() throws Exception {
        create("{\"url\":\"https://example.com\",\"customAlias\":\"spring-sale\"}").andExpect(status().isCreated());
        mvc.perform(get("/spring-sale")).andExpect(status().isFound());
        create("{\"url\":\"https://example.org\",\"customAlias\":\"spring-sale\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("alias_taken"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "healthz", "ab", "bad alias!"})
    void invalidAliasesRejected(String alias) throws Exception {
        create("{\"url\":\"https://example.com\",\"customAlias\":\"" + alias + "\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("invalid_alias"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"javascript:alert(1)", "ftp://example.com", "https://", "http://127.0.0.1/admin",
            "http://user:pw@example.com", "http://sho.rt/loop", "https://exa mple.com"})
    void invalidUrlsRejected(String url) throws Exception {
        create("{\"url\":\"" + url + "\"}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("invalid_url"));
    }

    @Test
    void unknownFieldsAndMissingUrlRejected() throws Exception {
        create("{\"url\":\"https://example.com\",\"admin\":true}")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("validation_error"));
        create("{}").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("validation_error"));
    }

    @Test
    void unknownCodeIs404() throws Exception {
        mvc.perform(get("/nope123")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("not_found"));
        mvc.perform(get("/api/v1/links/nope123")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/links/nope123/stats")).andExpect(status().isNotFound());
    }

    @Test
    void deleteDisablesLink() throws Exception {
        String code = createCode("https://example.com/x");
        mvc.perform(delete("/api/v1/links/" + code)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/links/" + code)).andExpect(jsonPath("$.disabled").value(true));
        mvc.perform(delete("/api/v1/links/" + code)).andExpect(status().isNotFound());
    }

    @Test
    void healthAndReadiness() throws Exception {
        mvc.perform(get("/healthz")).andExpect(jsonPath("$.status").value("ok"));
        mvc.perform(get("/readyz")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.schemaVersion").value(1));
    }
}
