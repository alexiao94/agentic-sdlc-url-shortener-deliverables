package com.acme.orchestrator.engine;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.acme.orchestrator.model.StageSpec;

/**
 * Explicit, validated dependency graph (DAG) of stages. Supports dynamic
 * re-planning: stages and edges can be added at run time, and every change
 * is re-validated so the graph can never become cyclic or dangling.
 */
public final class WorkflowGraph {

    private final Map<String, StageSpec> stages = new LinkedHashMap<>();

    public WorkflowGraph(Collection<StageSpec> specs) {
        for (StageSpec s : specs) {
            if (stages.putIfAbsent(s.id(), s) != null) {
                throw new IllegalArgumentException("Duplicate stage id: " + s.id());
            }
        }
        validate();
    }

    public StageSpec stage(String id) {
        StageSpec s = stages.get(id);
        if (s == null) {
            throw new IllegalArgumentException("Unknown stage: " + id);
        }
        return s;
    }

    public boolean contains(String id) {
        return stages.containsKey(id);
    }

    public Collection<StageSpec> stages() {
        return stages.values();
    }

    /** Re-plan: insert {@code newStage} so that {@code before} depends on it. */
    public void insertBefore(String before, StageSpec newStage) {
        if (stages.containsKey(newStage.id())) {
            throw new IllegalStateException("Stage already in graph: " + newStage.id());
        }
        stages.put(newStage.id(), newStage);
        addDependency(before, newStage.id());
    }

    /** Re-plan: remove a stage and every edge to it (used when a revised plan replaces its task stages). */
    public void removeStage(String id) {
        if (stages.remove(id) == null) {
            return;
        }
        for (StageSpec s : List.copyOf(stages.values())) {
            if (s.dependsOn().contains(id)) {
                List<String> deps = new ArrayList<>(s.dependsOn());
                deps.remove(id);
                stages.put(s.id(), s.withDependsOn(deps));
            }
        }
        validate();
    }

    public void addDependency(String stage, String upstream) {
        StageSpec s = stage(stage);
        if (s.dependsOn().contains(upstream)) {
            return;
        }
        List<String> deps = new ArrayList<>(s.dependsOn());
        deps.add(upstream);
        stages.put(stage, s.withDependsOn(deps));
        try {
            validate();
        } catch (IllegalStateException e) {
            stages.put(stage, s);
            throw e;
        }
    }

    /** All stages that transitively depend on {@code id} (excluding {@code id}). */
    public Set<String> downstreamOf(String id) {
        Map<String, List<String>> dependents = new HashMap<>();
        for (StageSpec s : stages.values()) {
            for (String d : s.dependsOn()) {
                dependents.computeIfAbsent(d, k -> new ArrayList<>()).add(s.id());
            }
        }
        Set<String> out = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>(dependents.getOrDefault(id, List.of()));
        while (!queue.isEmpty()) {
            String next = queue.poll();
            if (out.add(next)) {
                queue.addAll(dependents.getOrDefault(next, List.of()));
            }
        }
        return out;
    }

    /** Stages in a valid execution order (Kahn's algorithm, declaration order as tie-break). */
    public List<String> topologicalOrder() {
        Map<String, Integer> indegree = new LinkedHashMap<>();
        stages.values().forEach(s -> indegree.put(s.id(), s.dependsOn().size()));
        Deque<String> ready = new ArrayDeque<>();
        indegree.forEach((id, n) -> {
            if (n == 0) {
                ready.add(id);
            }
        });
        List<String> order = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.poll();
            order.add(id);
            for (StageSpec s : stages.values()) {
                if (s.dependsOn().contains(id) && indegree.merge(s.id(), -1, Integer::sum) == 0) {
                    ready.add(s.id());
                }
            }
        }
        if (order.size() != stages.size()) {
            throw new IllegalStateException("Workflow graph has a cycle");
        }
        return order;
    }

    private void validate() {
        for (StageSpec s : stages.values()) {
            for (String d : s.dependsOn()) {
                if (!stages.containsKey(d)) {
                    throw new IllegalStateException("Stage '" + s.id() + "' depends on unknown stage '" + d + "'");
                }
            }
            if (s.onFailure() != null && s.onFailure().reopen() != null) {
                String target = s.onFailure().reopen();
                if (!stages.containsKey(target)) {
                    throw new IllegalStateException("Stage '" + s.id() + "' reopens unknown stage '" + target + "'");
                }
                if (!upstreamOf(s.id()).contains(target)) {
                    throw new IllegalStateException("Stage '" + s.id() + "' may only reopen an upstream stage");
                }
            }
        }
        topologicalOrder();
    }

    /** All stages {@code id} transitively depends on. */
    public Set<String> upstreamOf(String id) {
        Set<String> out = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(stages.get(id).dependsOn());
        while (!queue.isEmpty()) {
            String next = queue.poll();
            if (out.add(next)) {
                queue.addAll(stages.get(next).dependsOn());
            }
        }
        return out;
    }

    /** Mermaid flowchart, annotated with statuses when given. */
    public String toMermaid(Map<String, String> statusById) {
        StringBuilder sb = new StringBuilder("flowchart LR\n");
        for (StageSpec s : stages.values()) {
            String status = statusById == null ? null : statusById.get(s.id());
            String label = s.id() + "<br/><i>" + s.agent() + "</i>" + (status == null ? "" : "<br/>" + status);
            String shape = s.approval() != StageSpec.ApprovalPolicy.NEVER ? "{{\"" + label + "\"}}" : "[\"" + label + "\"]";
            sb.append("  ").append(safe(s.id())).append(shape).append('\n');
        }
        for (StageSpec s : stages.values()) {
            for (String d : s.dependsOn()) {
                sb.append("  ").append(safe(d)).append(" --> ").append(safe(s.id())).append('\n');
            }
            if (s.onFailure() != null && s.onFailure().reopen() != null) {
                sb.append("  ").append(safe(s.id())).append(" -. reopen on failure .-> ")
                        .append(safe(s.onFailure().reopen())).append('\n');
            }
        }
        return sb.toString();
    }

    private static String safe(String id) {
        return id.replaceAll("[^A-Za-z0-9_]", "_");
    }
}
