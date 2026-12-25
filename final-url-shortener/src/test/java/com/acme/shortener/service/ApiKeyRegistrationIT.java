package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.acme.shortener.AbstractIntegrationTest;
import com.acme.shortener.config.ShortenerProperties;
import com.acme.shortener.domain.Role;
import com.acme.shortener.error.EmailAlreadyRegisteredException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Registration against real PostgreSQL: the unique constraint decides duplicates (REQ-2, REQ-3, REQ-4). */
class ApiKeyRegistrationIT extends AbstractIntegrationTest {

    @Autowired
    ApiKeyService apiKeyService;

    @Autowired
    ShortenerProperties properties;

    @Autowired
    JdbcTemplate jdbc;

    private String expectedEmailHash(String lowerCasedEmail) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(("email|" + properties.apiKeyPepper()).getBytes(StandardCharsets.UTF_8),
                "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(lowerCasedEmail.getBytes(StandardCharsets.UTF_8)));
    }

    private int rowsWithEmailHash(String emailHash) {
        return jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE email_hash = ?", Integer.class, emailHash);
    }

    @Test
    void registerCreatesOneClientRowWithHashedKeyAndEmailHmac() throws Exception {
        String local = "reg-" + UUID.randomUUID();
        String email = local + "@Example.com";
        String hash = expectedEmailHash(local + "@example.com");

        ApiKeyService.CreatedApiKey created = apiKeyService.register(email, "Ada Lovelace");

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM api_keys WHERE email_hash = ?", hash);
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(row.get("role")).isEqualTo("CLIENT");
        assertThat(row.get("owner")).isEqualTo("Ada Lovelace");
        assertThat(row.get("revoked_at")).isNull();
        assertThat(String.valueOf(row.get("key_hash"))).isNotEqualTo(created.plaintext())
                .isEqualTo(apiKeyService.hash(created.plaintext()));
        assertThat(String.valueOf(row.get("email_hash")).trim()).isEqualTo(hash);
        assertThat(apiKeyService.authenticate(created.plaintext())).isPresent();
    }

    @Test
    void sameEmailInOtherLetterCaseIsRejectedAndAddsNoRow() throws Exception {
        String local = "dup-" + UUID.randomUUID();
        String hash = expectedEmailHash(local + "@example.com");
        apiKeyService.register(local + "@example.com", "First");
        long before = jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class);

        assertThatThrownBy(() -> apiKeyService.register(" " + local.toUpperCase() + "@EXAMPLE.COM ", "Second"))
                .isInstanceOf(EmailAlreadyRegisteredException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys", Long.class)).isEqualTo(before);
        assertThat(rowsWithEmailHash(hash)).isEqualTo(1);
    }

    @Test
    void multipleNullEmailHashRowsRemainAllowed() {
        apiKeyService.create("plain-a", Role.CLIENT);
        apiKeyService.create("plain-b", Role.CLIENT);

        Integer nulls = jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE email_hash IS NULL",
                Integer.class);
        assertThat(nulls).isGreaterThanOrEqualTo(2);
    }
}
