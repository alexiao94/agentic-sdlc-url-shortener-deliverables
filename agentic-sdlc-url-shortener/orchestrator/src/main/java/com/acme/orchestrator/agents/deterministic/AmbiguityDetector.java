package com.acme.orchestrator.agents.deterministic;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic requirement-quality checks, after the usual requirements
 * engineering smells: vague qualities with no measure, open-ended lists,
 * unstated actors, and requests with no acceptance condition.
 */
public final class AmbiguityDetector {

    private static final Map<String, String> VAGUE = Map.ofEntries(
            Map.entry("fast", "performance target is not quantified (latency percentile? throughput?)"),
            Map.entry("faster", "performance target is not quantified"),
            Map.entry("quick", "performance target is not quantified"),
            Map.entry("scalable", "no load or growth figure given"),
            Map.entry("secure", "no threat or control is named"),
            Map.entry("safe", "no threat or control is named"),
            Map.entry("safer", "no threat or control is named"),
            Map.entry("unsafe", "the threat is not identified"),
            Map.entry("reliable", "no availability or durability target"),
            Map.entry("better", "comparative with no baseline or measure"),
            Map.entry("improve", "no definition of done"),
            Map.entry("insight", "which questions must the data answer, for whom?"),
            Map.entry("insights", "which questions must the data answer, for whom?"),
            Map.entry("user-friendly", "no usability criterion"),
            Map.entry("easy", "no usability criterion"),
            Map.entry("robust", "no failure scenario named"),
            Map.entry("etc", "open-ended list"),
            Map.entry("some", "unbounded quantity"),
            Map.entry("various", "unbounded quantity"),
            Map.entry("appropriate", "criterion left to interpretation"),
            Map.entry("feel", "subjective perception, not a testable property"));
    private static final Pattern WORD = Pattern.compile("[A-Za-z][A-Za-z-]*");
    private static final Pattern MEASURE = Pattern.compile("\\d|\\bp9\\d|percent|%|ms\\b|seconds?|minutes?|days?|requests?/");

    private AmbiguityDetector() {
    }

    public record Issue(String term, String problem, String sentence) {
    }

    public static List<Issue> analyze(String text) {
        List<Issue> issues = new ArrayList<>();
        for (String sentence : text.split("(?<=[.!?])\\s+|\\n+")) {
            String s = sentence.strip();
            if (s.isEmpty()) {
                continue;
            }
            boolean measured = MEASURE.matcher(s.toLowerCase(Locale.ROOT)).find();
            Matcher m = WORD.matcher(s);
            while (m.find()) {
                String w = m.group().toLowerCase(Locale.ROOT);
                String problem = VAGUE.get(w);
                if (problem != null && !measured) {
                    issues.add(new Issue(w, problem, s));
                }
            }
        }
        return issues;
    }

    /** Ambiguity score in [0,1]: share of sentences with at least one unresolved vague term. */
    public static double score(String text) {
        String[] sentences = text.split("(?<=[.!?])\\s+|\\n+");
        long total = java.util.Arrays.stream(sentences).filter(s -> !s.isBlank()).count();
        long vague = java.util.Arrays.stream(sentences).filter(s -> !s.isBlank())
                .filter(s -> !analyze(s).isEmpty()).count();
        return total == 0 ? 0 : (double) vague / total;
    }
}
