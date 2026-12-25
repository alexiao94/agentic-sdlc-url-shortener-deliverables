package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    private final PasswordHasher hasher = new PasswordHasher(12);

    @Test
    void producesBcryptWithCost12() {
        String hash = hasher.hash("correct horse battery");
        assertThat(hash).matches("^\\$2[ab]\\$12\\$.{53}$");
    }

    @Test
    void twoHashesOfSamePasswordDiffer() {
        assertThat(hasher.hash("same-password-123")).isNotEqualTo(hasher.hash("same-password-123"));
    }

    @Test
    void matchesCorrectAndRejectsWrong() {
        String hash = hasher.hash("correct horse battery");
        assertThat(hasher.matches("correct horse battery", hash)).isTrue();
        assertThat(hasher.matches("wrong horse battery", hash)).isFalse();
        assertThat(hasher.matches("x", null)).isFalse();
    }

    @Test
    void hashDoesNotContainPlaintext() {
        assertThat(hasher.hash("plaintextSecret99")).doesNotContain("plaintextSecret99");
    }

    @Test
    void dummyComparisonReturnsFalse() {
        assertThat(hasher.matchesDummy("anything at all")).isFalse();
    }

    @Test
    void rejectsCostBelowMinimum() {
        assertThatThrownBy(() -> new PasswordHasher(10)).isInstanceOf(IllegalArgumentException.class);
    }
}
