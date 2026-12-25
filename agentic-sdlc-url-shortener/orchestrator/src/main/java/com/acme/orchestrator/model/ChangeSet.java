package com.acme.orchestrator.model;

import java.util.List;

/**
 * Proposed file changes. Agents never write to the workspace themselves:
 * they return a ChangeSet, which the coordinator checks against policy and
 * applies only if allowed (and approved, when required).
 */
public record ChangeSet(List<FileChange> changes) {

    public static final ChangeSet EMPTY = new ChangeSet(List.of());

    public ChangeSet {
        changes = List.copyOf(changes);
    }

    public boolean isEmpty() {
        return changes.isEmpty();
    }

    /** @param before null for a new file; @param after null for a deletion */
    public record FileChange(String path, String before, String after) {
        public boolean isCreate() {
            return before == null && after != null;
        }

        public boolean isDelete() {
            return after == null;
        }
    }
}
