package com.acme.orchestrator.governance;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.support.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reliability metrics derived only from the audit log, so they are as
 * trustworthy as the log itself and can be recomputed by an auditor.
 *
 * <ul>
 *   <li>success rate: successful stage commits / stage executions</li>
 *   <li>retry, fallback, rollback, re-plan and policy-block counts</li>
 *   <li>MTTR: mean time from a stage's first failure to its recovery</li>
 *   <li>end-to-end latency: wall clock, and active time excluding human wait</li>
 *   <li>human wait: time during which at least one checkpoint awaited a decision (overlapping waits once)</li>
 * </ul>
 */
public final class MetricsCalculator {

    private MetricsCalculator() {
    }

    public static ObjectNode compute(List<JsonNode> events, long activeMillis) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Long> recoveries = new ArrayList<>();
        Map<String, Instant> approvalRequested = new LinkedHashMap<>();
        long humanWaitMillis = 0;
        Instant waitingSince = null;
        Map<String, Long> stageMillis = new LinkedHashMap<>();
        Map<String, Instant> stageStart = new LinkedHashMap<>();
        Instant first = null;
        Instant last = null;
        for (JsonNode e : events) {
            String action = e.path("action").asString();
            String stage = e.path("stage").asString("");
            Instant ts = Instant.parse(e.path("ts").asString());
            first = first == null ? ts : first;
            last = ts;
            counts.merge(action, 1, Integer::sum);
            switch (action) {
                case "stage.recovered" -> recoveries.add(e.path("details").path("recoveryMillis").asLong());
                // Human wait is the time during which at least one checkpoint waited: parallel tasks waiting
                // together overnight are one night of waiting, not one per task.
                case "approval.requested" -> {
                    if (approvalRequested.isEmpty()) {
                        waitingSince = ts;
                    }
                    approvalRequested.put(stage, ts);
                }
                case "approval.approve", "approval.reject", "approval.amend" -> {
                    if (approvalRequested.remove(stage) != null && approvalRequested.isEmpty() && waitingSince != null) {
                        humanWaitMillis += Duration.between(waitingSince, ts).toMillis();
                        waitingSince = null;
                    }
                }
                case "stage.started" -> stageStart.put(stage, ts);
                case "stage.output", "stage.agent_error" -> {
                    Instant s = stageStart.remove(stage);
                    if (s != null) {
                        stageMillis.merge(stage, Duration.between(s, ts).toMillis(), Long::sum);
                    }
                }
                default -> {
                }
            }
        }
        int executions = counts.getOrDefault("stage.started", 0);
        int succeeded = counts.getOrDefault("stage.succeeded", 0);
        ObjectNode m = Json.object();
        m.put("stageExecutions", executions);
        m.put("stageSuccesses", succeeded);
        m.put("successRate", executions == 0 ? 0 : Math.round(1000.0 * succeeded / executions) / 1000.0);
        m.put("failedAttempts", counts.getOrDefault("stage.attempt_failed", 0));
        m.put("retries", counts.getOrDefault("retry.scheduled", 0));
        m.put("fallbacks", counts.getOrDefault("fallback.activated", 0));
        m.put("rollbacks", counts.getOrDefault("workspace.rolled_back", 0));
        m.put("policyBlocks", counts.getOrDefault("change.blocked", 0));
        m.put("replans", counts.getOrDefault("replan.stale", 0) + counts.getOrDefault("replan.reopened", 0)
                + counts.getOrDefault("replan.inserted", 0) + counts.getOrDefault("replan.amended", 0));
        m.put("approvalsRequested", counts.getOrDefault("approval.requested", 0));
        m.put("approvalsGranted", counts.getOrDefault("approval.approve", 0));
        m.put("approvalsRejected", counts.getOrDefault("approval.reject", 0));
        m.put("amendments", counts.getOrDefault("approval.amend", 0));
        m.put("safeStops", counts.getOrDefault("run.safe_stop", 0));
        m.put("incidentsRecovered", recoveries.size());
        m.put("mttrMillis", recoveries.isEmpty() ? 0 : recoveries.stream().mapToLong(Long::longValue).sum() / recoveries.size());
        m.put("endToEndMillis", first == null ? 0 : Duration.between(first, last).toMillis());
        m.put("activeMillis", activeMillis);
        m.put("humanWaitMillis", humanWaitMillis);
        m.set("stageMillis", Json.valueToTree(stageMillis));
        return m;
    }

    /** Aggregates per-run metrics across runs (e.g. for a team dashboard). */
    public static ObjectNode aggregate(List<JsonNode> perRun) {
        ObjectNode agg = Json.object();
        agg.put("runs", perRun.size());
        long completed = perRun.stream().filter(r -> "COMPLETED".equals(r.path("status").asString())).count();
        agg.put("runSuccessRate", perRun.isEmpty() ? 0 : Math.round(1000.0 * completed / perRun.size()) / 1000.0);
        for (String k : List.of("stageExecutions", "retries", "fallbacks", "rollbacks", "policyBlocks", "replans",
                "approvalsRequested", "safeStops", "incidentsRecovered")) {
            agg.put(k, perRun.stream().mapToLong(r -> r.path("metrics").path(k).asLong()).sum());
        }
        int execs = agg.path("stageExecutions").asInt();
        long succ = perRun.stream().mapToLong(r -> r.path("metrics").path("stageSuccesses").asLong()).sum();
        agg.put("stageSuccessRate", execs == 0 ? 0 : Math.round(1000.0 * succ / execs) / 1000.0);
        List<Long> mttrs = perRun.stream().map(r -> r.path("metrics").path("mttrMillis").asLong()).filter(v -> v > 0).toList();
        agg.put("meanMttrMillis", mttrs.isEmpty() ? 0 : mttrs.stream().mapToLong(Long::longValue).sum() / mttrs.size());
        agg.put("meanActiveMillis", perRun.isEmpty() ? 0
                : perRun.stream().mapToLong(r -> r.path("metrics").path("activeMillis").asLong()).sum() / perRun.size());
        return agg;
    }
}
