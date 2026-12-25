package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {

    private final PasswordPolicy policy = new PasswordPolicy();

    @Test
    void rejectsShortPasswordNamingMinimum() {
        List<String> v = policy.validate("Short1!xyz", "a@example.com");
        assertThat(v).anyMatch(m -> m.contains("12"));
    }

    @Test
    void acceptsExactly72BytesMultibyte() {
        assertThat(policy.validate("é".repeat(36), "a@example.com")).isEmpty();
    }

    @Test
    void rejectsMoreThan72Bytes() {
        assertThat(policy.validate("é".repeat(37), "a@example.com")).anyMatch(m -> m.contains("72"));
    }

    @Test
    void rejectsCommonPasswordInAnyCase() {
        assertThat(policy.validate("PassWord1234", "a@example.com")).hasSize(1);
        assertThat(policy.validate("password1234", "a@example.com")).hasSize(1);
    }

    @Test
    void rejectsPasswordEqualToEmailIgnoringCase() {
        assertThat(policy.validate("Alice.Smith@Example.com", "alice.smith@example.com"))
                .anyMatch(m -> m.contains("e-mail"));
    }

    @Test
    void acceptsValidTwelveCharacterPassword() {
        assertThat(policy.validate("k7#Vq9!mZp2x", "a@example.com")).isEmpty();
    }

    @Test
    void reportsOneMessagePerViolation() {
        assertThat(policy.validate("short", "a@example.com")).hasSize(1);
        assertThat(policy.validate(null, "a@example.com")).hasSize(1);
    }

    @Test
    void commonListHasAtLeastTenThousandDistinctLowerCasedEntries() {
        assertThat(policy.commonPasswords()).hasSizeGreaterThanOrEqualTo(10_000);
        assertThat(policy.commonPasswords()).allMatch(p -> p.equals(p.toLowerCase(Locale.ROOT)));
    }
}
