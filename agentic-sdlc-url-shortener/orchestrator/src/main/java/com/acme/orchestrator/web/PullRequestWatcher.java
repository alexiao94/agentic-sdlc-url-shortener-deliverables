package com.acme.orchestrator.web;

import java.nio.file.Path;
import java.util.Map;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.release.PullRequests;
import com.acme.orchestrator.support.CommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Turns what happens to a release's pull request on GitHub into the run's merge decision: merged is an
 * approval by the GitHub user who merged it, closed without merging is a rejection. The decision is recorded
 * like any other (audit log, approval artifact), and the run resumes to completion or stops.
 */
@Component
@ConditionalOnWebApplication
public class PullRequestWatcher {

    static final String MERGE_STAGE = "merge";

    private static final Logger log = LoggerFactory.getLogger(PullRequestWatcher.class);

    private final OrchestratorService service;
    private final RunsController runs;
    private final PullRequests pullRequests;

    public PullRequestWatcher(OrchestratorService service, RunsController runs, CommandRunner commands) {
        this.service = service;
        this.runs = runs;
        this.pullRequests = new PullRequests(commands, Path.of("."));
    }

    @Scheduled(initialDelayString = "${orchestrator.release.poll:30s}", fixedDelayString = "${orchestrator.release.poll:30s}")
    public void poll() {
        try {
            service.list().forEach(this::check);
        } catch (Exception e) {
            log.warn("pull request poll failed: {}", e.getMessage());
        }
    }

    void check(RunState s) {
        if (s.status != RunState.RunStatus.PAUSED_FOR_APPROVAL || s.promotion == null || s.promotion.get("url") == null) {
            return;
        }
        RunState.StageState merge = s.stages.get(MERGE_STAGE);
        if (merge == null || merge.status != RunState.StageStatus.AWAITING_APPROVAL) {
            return;
        }
        PullRequests.Status pr;
        try {
            pr = pullRequests.view(String.valueOf(s.promotion.get("url")));
        } catch (RuntimeException e) {
            log.warn("[{}] cannot read {}: {}", s.runId, s.promotion.get("url"), e.getMessage());
            return;
        }
        decisionFor(pr).ifPresent(decision -> {
            log.info("[{}] pull request #{} {}: recording the merge decision", s.runId, pr.number(), pr.state());
            runs.record(s.runId, MERGE_STAGE, decision);
        });
    }

    /** Merged approves (the merger is the approver), closed rejects, open is no decision yet. */
    static java.util.Optional<ApprovalDecision> decisionFor(PullRequests.Status pr) {
        if (pr.merged()) {
            return java.util.Optional.of(new ApprovalDecision(ApprovalDecision.Kind.APPROVE, "github:" + pr.mergedBy(),
                    "Merged on GitHub as " + pr.mergeCommit() + " (CI " + pr.checks() + ")", null, null, Map.of()));
        }
        if (pr.closedUnmerged()) {
            return java.util.Optional.of(new ApprovalDecision(ApprovalDecision.Kind.REJECT, "github",
                    "Pull request " + pr.url() + " was closed without merging", null, null, Map.of()));
        }
        return java.util.Optional.empty();
    }
}
