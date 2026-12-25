package com.acme.orchestrator.agents.llm;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/**
 * Output schemas for the live agents. The API constrains each reply to the JSON schema derived from
 * these records (structured outputs), so a reply always has this exact shape. Note that the content
 * still needs validating: the schema guarantees structure, not correctness.
 */
public final class Schemas {

    private Schemas() {
    }

    public record Requirement(
            @JsonPropertyDescription("Stable id, e.g. REQ-1; keep ids of earlier versions stable") String id,
            @JsonPropertyDescription("functional, security, operational, compatibility or defect") String type,
            @JsonPropertyDescription("must, should or could") String priority,
            String statement,
            @JsonPropertyDescription("Observable, testable criteria: HTTP status, response field, persisted state") List<String> acceptance) {
    }

    public record Nfr(String id, String statement,
                      @JsonPropertyDescription("Quantified target, e.g. 'p99 < 50 ms at 500 req/s'") String target,
                      @JsonPropertyDescription("How it is verified") String verification) {
    }

    public record Option(String id, String label, @JsonPropertyDescription("Cost, risk and privacy impact") String impact) {
    }

    public record Question(String id, String question,
                           @JsonPropertyDescription("The vague words in the request this question resolves") List<String> about,
                           List<Option> options,
                           @JsonPropertyDescription("Id of the recommended option") String recommended) {
    }

    public record Surface(
            @JsonPropertyDescription("How people reach the product: rest-api, web, cli or another named interface") String kind,
            @JsonPropertyDescription("Who uses it, e.g. 'end users in a browser', 'integrating developers', 'operators'") String audience,
            @JsonPropertyDescription("in-scope or out-of-scope") String scope,
            @JsonPropertyDescription("Why: the request's words, a clarification answer, or who needs this surface (or why nobody does)") String basis) {
    }

    public record Spec(List<Requirement> requirements, List<Nfr> nonFunctional, List<String> assumptions,
                       List<String> outOfScope,
                       @JsonPropertyDescription("Every user-facing surface considered, in or out of scope, each decided on its own by whether its users need it") List<Surface> surfaces,
                       @JsonPropertyDescription("Lower-case words that identify affected code, e.g. cache, redirect") List<String> keywords,
                       @JsonPropertyDescription("Only when the request cannot be built without a human decision; then requirements is empty") List<Question> openQuestions) {
    }

    public record DesignComponent(String name, String responsibility,
                                  @JsonPropertyDescription("Ids of the requirements this component realises") List<String> realizes) {
    }

    public record Decision(String topic, String choice, String rationale,
                           @JsonPropertyDescription("Alternatives considered and why they were rejected") List<String> alternatives) {
    }

    public record Risk(String risk, @JsonPropertyDescription("low, medium or high") String likelihood,
                       @JsonPropertyDescription("low, medium or high") String impact, String mitigation) {
    }

    public record Design(List<DesignComponent> components, List<String> apiContract, List<String> dataModel,
                         List<Decision> decisions, List<Risk> risks) {
    }

    public record PlanTask(
            @JsonPropertyDescription("Short stable id: T1, T2, ...") String id,
            String title,
            @JsonPropertyDescription("What to build or change, concretely enough to implement and test on its own") String description,
            @JsonPropertyDescription("Ids of tasks that must be finished first") List<String> dependsOn,
            @JsonPropertyDescription("Ids of the spec requirements this task delivers") List<String> requirements,
            @JsonPropertyDescription("Files the task is expected to create or change, relative to the project root") List<String> files) {
    }

    public record Plan(
            @JsonPropertyDescription("One paragraph: the order of work and why") String summary,
            @JsonPropertyDescription("2-10 tasks; each leaves the project compiling with its tests passing") List<PlanTask> tasks) {
    }
}
