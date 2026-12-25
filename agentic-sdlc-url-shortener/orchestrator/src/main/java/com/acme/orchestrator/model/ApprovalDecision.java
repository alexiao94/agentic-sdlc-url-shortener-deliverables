package com.acme.orchestrator.model;

import java.util.Map;

/**
 * A human decision at a checkpoint.
 *
 * @param decision  APPROVE commits the stage, REJECT fails the attempt (the comment becomes agent feedback),
 *                  AMEND changes an input and re-runs from {@code reopen}
 * @param amendment for AMEND: new or changed requirement text, recorded in the lineage
 * @param reopen    for AMEND: the stage to re-run with the amendment (default: the stage under review);
 *                  everything downstream that consumed the old output is re-planned
 * @param answers   answers to clarification questions (question id to option id)
 */
public record ApprovalDecision(Kind decision, String approver, String comment, String amendment, String reopen,
                               Map<String, String> answers) {

    public ApprovalDecision {
        answers = answers == null ? Map.of() : Map.copyOf(answers);
    }

    public ApprovalDecision(Kind decision, String approver, String comment, String amendment,
                            Map<String, String> answers) {
        this(decision, approver, comment, amendment, null, answers);
    }

    public enum Kind { APPROVE, REJECT, AMEND }
}
