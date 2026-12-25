package com.acme.orchestrator.support;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Reads the Surefire XML reports a {@code mvn test} left in {@code target/surefire-reports}. */
public final class SurefireReports {

    private SurefireReports() {
    }

    /**
     * @param outcomes "SimpleClass#method" to PASSED, FAILED or SKIPPED (a parameterised test passes only if
     *                 every invocation passed)
     * @param failed   "SimpleClass#method: first line of the failure message"
     */
    public record Summary(int total, int failures, int errors, int skipped, Map<String, String> outcomes,
                          List<String> failed) {
        public int passed() {
            return total - failures - errors - skipped;
        }
    }

    public static Summary read(Path projectDir) throws Exception {
        Map<String, String> outcomes = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>();
        int total = 0;
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        Path reports = projectDir.resolve("target/surefire-reports");
        if (Files.isDirectory(reports)) {
            try (Stream<Path> files = Files.list(reports)) {
                for (Path xml : files.filter(p -> p.getFileName().toString().startsWith("TEST-")).sorted().toList()) {
                    var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.toFile());
                    NodeList cases = doc.getElementsByTagName("testcase");
                    for (int i = 0; i < cases.getLength(); i++) {
                        Element tc = (Element) cases.item(i);
                        String cls = tc.getAttribute("classname");
                        String simple = cls.substring(cls.lastIndexOf('.') + 1);
                        String method = tc.getAttribute("name").replaceAll("[(\\[].*$", "");
                        String key = simple + "#" + method;
                        total++;
                        String status = "PASSED";
                        if (tc.getElementsByTagName("failure").getLength() > 0) {
                            failures++;
                            status = "FAILED";
                            failed.add(key + ": " + firstLine(((Element) tc.getElementsByTagName("failure").item(0)).getAttribute("message")));
                        } else if (tc.getElementsByTagName("error").getLength() > 0) {
                            errors++;
                            status = "FAILED";
                            failed.add(key + ": " + firstLine(((Element) tc.getElementsByTagName("error").item(0)).getAttribute("message")));
                        } else if (tc.getElementsByTagName("skipped").getLength() > 0) {
                            skipped++;
                            status = "SKIPPED";
                        }
                        if (!"FAILED".equals(outcomes.get(key))) {
                            outcomes.put(key, status);
                        }
                    }
                }
            }
        }
        return new Summary(total, failures, errors, skipped, outcomes, failed);
    }

    private static String firstLine(String s) {
        return s == null ? "" : s.lines().findFirst().orElse("");
    }
}
