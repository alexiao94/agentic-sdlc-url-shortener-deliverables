package com.acme.orchestrator.agents;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.model.ChangeSet;
import com.acme.orchestrator.model.Finding;
import tools.jackson.databind.JsonNode;

/** Output of one agent execution. */
public final class AgentResult {

    private final Map<String, JsonNode> artifacts = new LinkedHashMap<>();
    private final List<Decision> decisions = new ArrayList<>();
    private final List<Finding> findings = new ArrayList<>();
    private final Map<String, String> provenance = new LinkedHashMap<>();
    private ChangeSet changes = ChangeSet.EMPTY;
    private String summary = "";

    public AgentResult artifact(String key, JsonNode value) {
        artifacts.put(key, value);
        return this;
    }

    /**
     * What produced this output, for the audit log: e.g. the model id and the SHA-256 of each prompt file.
     * Empty for agents that use no model.
     */
    public AgentResult provenance(Map<String, String> entries) {
        provenance.putAll(entries);
        return this;
    }

    public Map<String, String> provenance() {
        return provenance;
    }

    public AgentResult decision(String topic, String choice, String rationale, List<String> alternatives) {
        decisions.add(new Decision(topic, choice, rationale, alternatives));
        return this;
    }

    public AgentResult finding(Finding f) {
        findings.add(f);
        return this;
    }

    public AgentResult changes(ChangeSet c) {
        this.changes = c;
        return this;
    }

    public AgentResult summary(String s) {
        this.summary = s;
        return this;
    }

    public Map<String, JsonNode> artifacts() {
        return artifacts;
    }

    public List<Decision> decisions() {
        return decisions;
    }

    public List<Finding> findings() {
        return findings;
    }

    public ChangeSet changes() {
        return changes;
    }

    public String summary() {
        return summary;
    }

    /** A recorded engineering decision (ADR-style), kept in the lineage. */
    public record Decision(String topic, String choice, String rationale, List<String> alternatives) {
    }
}
