package com.acme.shortener.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** REQ-1: generated codes are 7 base62 characters and distinct. */
class CodeGeneratorTest {

    private final CodeGenerator generator = new CodeGenerator();

    @Test
    void codesMatchSevenCharBase62Pattern() {
        for (int i = 0; i < 1_000; i++) {
            assertThat(generator.generate()).matches("^[A-Za-z0-9]{7}$");
        }
    }

    @Test
    void codesAreDistinctAcrossManyCalls() {
        int calls = 100_000;
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < calls; i++) {
            codes.add(generator.generate());
        }
        // 62^7 ≈ 3.5e12 possibilities: collisions in 100k draws are vanishingly unlikely.
        assertThat(codes).hasSize(calls);
    }

    @Test
    void consecutiveCodesDiffer() {
        assertThat(generator.generate()).isNotEqualTo(generator.generate());
    }

    @Test
    void usesTheWholeAlphabet() {
        Set<Character> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            for (char c : generator.generate().toCharArray()) {
                seen.add(c);
            }
        }
        assertThat(seen).hasSize(CodeGenerator.ALPHABET.length());
    }
}
