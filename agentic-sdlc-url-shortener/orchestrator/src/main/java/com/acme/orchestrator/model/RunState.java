package com.acme.orchestrator.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Durable state of one run, persisted after every transition so a run can
 * pause (awaiting approval), safe-stop, crash, and later resume exactly
 * where it was. Mutable persistence DTO; only the single coordinator thread
 * writes it.
 */
public class RunState {

    public String runId;
    public String scenarioId;
    public String scenarioPath;
    public String targetPath;
    public String baselineHash;
    public String approvalMode;
    /** Live mode (default): model-backed agents do the work, replay agents are their fallbacks. */
    public boolean live;
    /** Model chosen for this run per agent role ({@code role -> provider:model}); unset roles use the defaults. */
    public java.util.Map<String, String> models = new java.util.LinkedHashMap<>();
    public RunStatus status = RunStatus.CREATED;
    public String statusReason;
    public Instant startedAt;
    public Instant endedAt;
    public long activeMillis;
    public int stageExecutions;
    public Map<String, StageState> stages = new LinkedHashMap<>();
    /** Stages added by re-planning, kept so a resumed run rebuilds the same graph. */
    public List<StageSpec> insertedStages = new ArrayList<>();
    /** Extra dependencies added by re-planning: stage id to upstream ids. */
    public Map<String, List<String>> addedDependencies = new HashMap<>();
    /** How many reopen/insert cycles each failing stage has triggered. */
    public Map<String, Integer> recoveryCycles = new HashMap<>();
    /**
     * Every finding that reopened a stage, per stage. A reopen rolls the stage back, so a later pass would
     * otherwise redo it from the latest finding only and could undo an earlier fix (seen live: security and
     * verify findings alternating). Each reopened pass gets all of them.
     */
    public Map<String, java.util.List<String>> reopenFindings = new HashMap<>();
    /**
     * How an approved release leaves the sandbox: {@code pull-request} (a branch and a PR on the repository;
     * merging it is the final approval) or {@code directory} (copied into the target folder). Null means directory.
     */
    public String releaseMode;
    /** The GitHub repository the run builds ({@code owner/name}); created at the first release if new. Null: a folder. */
    public String repository;
    /** What promotion did: for a pull request its url, number, branch and commit. Null until released. */
    public Map<String, Object> promotion;
    /** Scripted approvals consumed so far, per stage. */
    public Map<String, Integer> approvalCursor = new HashMap<>();

    public static final String RELEASE_PULL_REQUEST = "pull-request";

    public boolean releasesByPullRequest() {
        return RELEASE_PULL_REQUEST.equals(releaseMode);
    }

    public enum RunStatus { CREATED, RUNNING, PAUSED_FOR_APPROVAL, SAFE_STOPPED, FAILED, COMPLETED }

    public enum StageStatus { PENDING, RUNNING, AWAITING_APPROVAL, SUCCEEDED, FAILED, SKIPPED }

    public static class StageState {
        public String id;
        public StageStatus status = StageStatus.PENDING;
        /** Attempts in the current cycle; reset when the stage is re-opened or re-planned. */
        public int attempts;
        public int executions;
        public boolean usedFallback;
        public String lastError;
        public String outputHash;
        /** Hash of each upstream artifact consumed by the last successful execution. */
        public Map<String, String> consumedInputs = new HashMap<>();
        /** Feedback for the next attempt (failed tests, findings, rejection comments, amendments). */
        public List<String> feedback = new ArrayList<>();
        /** Output held while a human decides; committed or discarded on decision. */
        public PendingOutput pending;
        /** Workspace snapshot taken before this stage last applied changes (rollback point). */
        public String lastSnapshot;
        public Instant firstFailureAt;
        /**
         * Its change collided with a stage that ran in parallel: it is redone on its own, when nothing else is
         * running, so it cannot collide again. Conflicts are not the agent's fault and do not use attempts.
         */
        public boolean runAlone;
        public int conflicts;
        public Instant lastStartedAt;
        public Instant lastEndedAt;

        public StageState() {
        }

        public StageState(String id) {
            this.id = id;
        }
    }

    public static class PendingOutput {
        public String snapshot;
        public String outputHash;
        public List<String> reasons = new ArrayList<>();
    }
}
