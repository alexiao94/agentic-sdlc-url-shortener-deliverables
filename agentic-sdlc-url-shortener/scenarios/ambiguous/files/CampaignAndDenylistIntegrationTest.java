package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import com.acme.shortener.domain.Campaign;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** FEAT-81 campaign attribution and FEAT-82 destination denylist. */
@SpringBootTest
@ActiveProfiles("test")
class CampaignAndDenylistIntegrationTest {

    @Autowired
    WebApplicationContext context;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    String createLink(String url) throws Exception {
        String body = mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + url + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.code");
    }

    void blockDomain(String domain) throws Exception {
        mvc.perform(post("/api/v1/blocked-domains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"" + domain + "\",\"reason\":\"phishing report\"}"))
                .andExpect(status().isCreated());
    }

    @Test
    void clicksAreAttributedToCampaigns() throws Exception {
        String code = createLink("https://shop.example.com/spring");
        mvc.perform(get("/" + code).param("utm_source", "newsletter").param("utm_medium", "email")
                .param("utm_campaign", "Spring Sale")).andExpect(status().isFound());
        mvc.perform(get("/" + code).param("utm_source", "Newsletter").param("utm_medium", "email")
                .param("utm_campaign", "spring-sale")); // same campaign after normalisation
        mvc.perform(get("/" + code).param("utm_source", "twitter"));
        mvc.perform(get("/" + code));
        mvc.perform(get("/api/v1/links/" + code + "/stats"))
                .andExpect(jsonPath("$.totalClicks").value(4))
                .andExpect(jsonPath("$.campaigns[0].source").value("newsletter"))
                .andExpect(jsonPath("$.campaigns[0].campaign").value("spring-sale"))
                .andExpect(jsonPath("$.campaigns[0].clicks").value(2))
                .andExpect(jsonPath("$.campaigns.length()").value(3));
    }

    @Test
    void utmValuesAreSanitisedAndCapped() {
        Map<String, String> q = Map.of("utm_source", "<script>alert(1)</script>", "utm_campaign", "x".repeat(500));
        Campaign c = Campaign.fromQuery(q::get);
        assertThat(c.source()).isEqualTo("scriptalert1script");
        assertThat(c.campaign()).hasSize(100);
        assertThat(c.medium()).isNull();
    }

    @Test
    void blockedDomainIsRejectedAtCreation() throws Exception {
        blockDomain("evil.example");
        mvc.perform(post("/api/v1/links").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"https://login.evil.example/account\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("unsafe_destination"));
    }

    @Test
    void existingLinksStopRedirectingWhenTheirDomainIsBlocked() throws Exception {
        String code = createLink("https://promo.later-bad.example/offer");
        mvc.perform(get("/" + code)).andExpect(status().isFound());
        blockDomain("later-bad.example");
        mvc.perform(get("/" + code)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("destination_blocked"));
        mvc.perform(delete("/api/v1/blocked-domains/later-bad.example")).andExpect(status().isNoContent());
        mvc.perform(get("/" + code)).andExpect(status().isFound());
    }

    @Test
    void invalidDomainIsRejected() throws Exception {
        mvc.perform(post("/api/v1/blocked-domains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"not a domain\",\"reason\":\"x\"}"))
                .andExpect(status().isUnprocessableContent());
        mvc.perform(post("/api/v1/blocked-domains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"domain\":\"\",\"reason\":\"x\"}"))
                .andExpect(status().isUnprocessableContent());
    }
}
