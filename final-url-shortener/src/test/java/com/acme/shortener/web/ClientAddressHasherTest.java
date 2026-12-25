package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** REQ-1, REQ-2, NFR-3: the hasher reproduces the literals captured from the pre-refactor code. */
class ClientAddressHasherTest {

    private static final String FIXED_INPUT = "analytics-secret";
    private static final String IPV4 = "198.51.100.23";
    private static final String IPV4_HASH = "a9ad4b66722c355c3b8280c814caa8fff5b7228d8277a2f907a13c136eeb27d2";
    private static final String IPV6 = "2001:db8::8a2e:370:7334";
    private static final String IPV6_HASH = "3b64ce12d52ebf64dd7338c76c48e352b93245ec65359763cd8e27bf55a991fe";
    private static final String EMPTY_HASH = "4b87887548b8e00d2203c89c2f72e9260661bd932dc473e6238257d5c137ad7a";

    private final ClientAddressHasher hasher = new ClientAddressHasher(FIXED_INPUT);

    @Test
    void ipv4MatchesCapturedLiteral() {
        assertThat(hasher.hash(IPV4)).isEqualTo(IPV4_HASH);
    }

    @Test
    void ipv6MatchesCapturedLiteral() {
        assertThat(hasher.hash(IPV6)).isEqualTo(IPV6_HASH);
    }

    @Test
    void emptyAndNullGiveTheSameCapturedLiteral() {
        assertThat(hasher.hash("")).isEqualTo(EMPTY_HASH);
        assertThat(hasher.hash(null)).isEqualTo(EMPTY_HASH);
    }

    @Test
    void blankValueFailsFast() {
        assertThatThrownBy(() -> new ClientAddressHasher(" ")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ClientAddressHasher((String) null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void concurrentCallsEachReturnTheirOwnValue() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                boolean v4 = i % 2 == 0;
                tasks.add(() -> hasher.hash(v4 ? IPV4 : IPV6).equals(v4 ? IPV4_HASH : IPV6_HASH));
            }
            for (Future<Boolean> f : pool.invokeAll(tasks)) {
                assertThat(f.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void exactlyOneClassInMainUsesTheKeyPrefix() throws IOException {
        List<Path> hits = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                if (Files.readString(p).contains("\"ratelimit|\"")) {
                    hits.add(p);
                }
            }
        }
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).getFileName().toString()).isEqualTo("ClientAddressHasher.java");
    }
}
