package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** REQ-13 / conventions: the OpenAPI document is public and describes every endpoint of the service. */
class OpenApiIT extends AbstractIntegrationTest {

    @Test
    void apiDocsArePublicAndListEveryEndpoint() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, Map<String, Object>> paths = JsonPath.read(body, "$.paths");

        assertThat(paths).containsKeys("/api/v1/links", "/api/v1/links/{code}", "/api/v1/links/{code}/analytics",
                "/api/v1/keys", "/api/v1/keys/{id}");
        assertThat(paths.get("/api/v1/links")).containsKey("post");
        assertThat(paths.get("/api/v1/links/{code}")).containsKeys("get", "delete");
        assertThat(paths.get("/api/v1/links/{code}/analytics")).containsKey("get");
        assertThat(paths.get("/api/v1/keys")).containsKey("post");
        assertThat(paths.get("/api/v1/keys/{id}")).containsKey("delete");

        // The public redirect (springdoc may or may not keep the path variable's regex).
        String redirectPath = paths.keySet().stream()
                .filter(p -> p.startsWith("/{code"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("redirect endpoint missing from " + paths.keySet()));
        assertThat(paths.get(redirectPath)).containsKey("get");
    }

    /** REQ-5: the web interface (/app/**) is not part of the documented REST API. */
    @Test
    void webInterfaceRoutesAreExcludedFromTheApiDocs() throws Exception {
        String body = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, Map<String, Object>> paths = JsonPath.read(body, "$.paths");

        assertThat(paths.keySet())
                .isNotEmpty()
                .noneMatch(p -> p.equals("/app") || p.startsWith("/app/"));
    }

    @Test
    void theHomePageIsPublicAndRedirectsToTheWebInterface() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/app/"));
    }

    @Test
    void swaggerUiIsPublic() throws Exception {
        int status = mockMvc.perform(get("/swagger-ui/index.html")).andReturn().getResponse().getStatus();
        assertThat(status).isNotIn(401, 403);
    }
}
