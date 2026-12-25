package com.acme.shortener;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * REQ-1, REQ-4, REQ-5, AMD-1, AMD-2: the load test is tagged and kept out of the default build, and the README
 * explains it. Reads pom.xml, README.md and sources only, never docs/.
 */
class LoadTestSeparationTest {

    private static Class<?> web(String name) throws ClassNotFoundException {
        return Class.forName("com.acme.shortener.web." + name);
    }

    @Test
    void loadTestIsTaggedAndCiSafeTestsAreNot() throws Exception {
        assertThat(web("WebLoginLatencyIT").getAnnotation(Tag.class)).isNotNull();
        assertThat(web("WebLoginLatencyIT").getAnnotation(Tag.class).value()).isEqualTo("load");
        assertThat(web("WebLoginHashCountIT").getAnnotation(Tag.class)).isNull();
        assertThat(web("WebLoginSequentialLatencyIT").getAnnotation(Tag.class)).isNull();
    }

    @Test
    void loadTestKeepsItsThresholds() throws IOException {
        String source = Files.readString(Path.of("src/test/java/com/acme/shortener/web/WebLoginLatencyIT.java"));
        assertThat(source).contains("RATE_PER_SECOND = 20").contains("REQUESTS = 100")
                .contains(".isLessThan(500)").contains("result[1] != 302");
    }

    @Test
    void pomExcludesLoadTagByDefaultAndDefinesLoadProfile() throws IOException {
        String pom = Files.readString(Path.of("pom.xml"));
        assertThat(pom).contains("<excludedGroups>load</excludedGroups>")
                .contains("<id>load</id>")
                .contains("<groups>load</groups>")
                .contains("<excludedGroups></excludedGroups>");
    }

    @Test
    void readmeExplainsTheLoadTest() throws IOException {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme).contains("mvn verify -Pload")
                .contains("about 8 cores")
                .contains("`mvn verify` leaves the load test out");
    }

    @Test
    void readmeRecordsCauseAndMeasurements() throws IOException {
        String readme = Files.readString(Path.of("README.md"));
        assertThat(readme).contains("not enough CPU")
                .contains("11,523 ms")
                .contains("about 400 ms");
    }

    @Test
    void bcryptSettingsAndRateLimitsAreUnchanged() throws IOException {
        String yaml = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(yaml).doesNotContain("bcrypt-cost: 10").doesNotContain("bcrypt-cost: 11");
        String props = Files.readString(Path.of("src/main/java/com/acme/shortener/config/ShortenerProperties.java"));
        assertThat(props).contains("@Min(12) @DefaultValue(\"12\") int bcryptCost")
                .contains("@DefaultValue(\"60\") int writePerMinute")
                .contains("@DefaultValue(\"600\") int readPerMinute")
                .contains("@DefaultValue(\"300\") int redirectPerMinute");
    }

    @Test
    void workflowsDoNotMentionTheLoadProfile() throws IOException {
        Path workflows = Path.of(".github/workflows");
        if (!Files.isDirectory(workflows)) {
            return;
        }
        try (Stream<Path> files = Files.list(workflows)) {
            for (Path file : files.toList()) {
                assertThat(Files.readString(file)).doesNotContain("-Pload");
            }
        }
    }
}
