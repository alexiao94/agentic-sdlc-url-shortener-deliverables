package com.acme.orchestrator.model;

import java.util.List;

/**
 * One node of the workflow dependency graph, declared in the scenario file.
 *
 * @param id             unique stage id
 * @param agent          agent that executes the stage
 * @param fallbackAgent  optional agent used when the primary exhausts its attempts
 * @param dependsOn      upstream stages; all must have SUCCEEDED (synchronisation point)
 * @param entryGates     gates checked before the stage starts
 * @param exitGates      gates checked on the stage's output before it is committed
 * @param approval       human checkpoint policy
 * @param risk           declared risk class; HIGH stages always pause for approval
 * @param maxAttempts    bounded retries for this stage (per cycle)
 * @param timeoutSeconds per-attempt timeout
 * @param onFailure      non-linear recovery: loop back to an upstream stage, or insert a stage
 */
public record StageSpec(
        String id,
        String agent,
        String fallbackAgent,
        List<String> dependsOn,
        List<String> entryGates,
        List<String> exitGates,
        ApprovalPolicy approval,
        Risk risk,
        Integer maxAttempts,
        Integer timeoutSeconds,
        FailurePolicy onFailure) {

    public StageSpec {
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        entryGates = entryGates == null ? List.of() : List.copyOf(entryGates);
        exitGates = exitGates == null ? List.of() : List.copyOf(exitGates);
        approval = approval == null ? ApprovalPolicy.NEVER : approval;
        risk = risk == null ? Risk.LOW : risk;
        maxAttempts = maxAttempts == null ? 3 : maxAttempts;
        timeoutSeconds = timeoutSeconds == null ? 900 : timeoutSeconds;
    }

    public StageSpec withDependsOn(List<String> deps) {
        return new StageSpec(id, agent, fallbackAgent, deps, entryGates, exitGates, approval, risk, maxAttempts,
                timeoutSeconds, onFailure);
    }

    public enum ApprovalPolicy { NEVER, ALWAYS, ON_HIGH_IMPACT }

    public enum Risk { LOW, MEDIUM, HIGH }

    /**
     * @param reopen       upstream stage to re-open with this stage's failure as feedback
     * @param insertBefore stage to insert dynamically (re-plan) in front of this one
     * @param maxCycles    bound on reopen/insert cycles triggered by this stage
     */
    public record FailurePolicy(String reopen, StageSpec insertBefore, Integer maxCycles) {
        public int cycles() {
            return maxCycles == null ? 2 : maxCycles;
        }
    }
}
