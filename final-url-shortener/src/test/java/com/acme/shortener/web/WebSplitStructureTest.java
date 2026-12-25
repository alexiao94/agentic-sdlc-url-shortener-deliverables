package com.acme.shortener.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** REQ-3, NFR-2: the former WebPages class is split into small classes and nothing refers to it any more. */
class WebSplitStructureTest {

    private static final Path WEB = Path.of("src/main/java/com/acme/shortener/web");
    private static final String OLD_NAME = "Web" + "Pages";
    private static final List<String> SPLIT = List.of("HtmlEscaper", "PageLayout", "FormFields", "AuthPages",
            "PasswordPages", "LinkPages", "AnalyticsPage", "ErrorPages", "WebResponses");

    @Test
    void everySplitClassHasAtMost150Lines() throws IOException {
        for (String name : SPLIT) {
            Path file = WEB.resolve(name + ".java");
            assertThat(file).as("%s exists", name).exists();
            try (Stream<String> lines = Files.lines(file)) {
                assertThat(lines.count()).as("lines of %s", name).isLessThanOrEqualTo(150);
            }
        }
    }

    @Test
    void theOldClassIsGone() {
        assertThat(WEB.resolve(OLD_NAME + ".java")).doesNotExist();
    }

    @Test
    void noSourceRefersToTheOldClass() throws IOException {
        Pattern old = Pattern.compile("\\b" + OLD_NAME + "\\b");
        try (Stream<Path> files = Files.walk(Path.of("src"))) {
            List<Path> offenders = files
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("WebSplitStructureTest.java"))
                    .filter(p -> {
                        try {
                            return old.matcher(Files.readString(p)).find();
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .toList();
            assertThat(offenders).isEmpty();
        }
    }
}
