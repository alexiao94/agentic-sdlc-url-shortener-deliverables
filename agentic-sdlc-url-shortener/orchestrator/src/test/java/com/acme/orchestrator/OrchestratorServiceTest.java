package com.acme.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.acme.orchestrator.agents.Agent;
import com.acme.orchestrator.agents.AgentContext;
import com.acme.orchestrator.agents.AgentResult;
import com.acme.orchestrator.agents.ProviderUnavailableException;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.governance.PolicyEngine;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;
import com.acme.orchestrator.support.MavenRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pausing on provider problems, and recovering a failed run without redoing what succeeded. */
class OrchestratorServiceTest {

    @TempDir
    Path tmp;

    static Agent agent(String name, java.util.function.Function<AgentContext, AgentResult> body) {
        return new Agent() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public AgentResult execute(AgentContext ctx) {
                return body.apply(ctx);
            }
        };
    }

    Path scenario() throws Exception {
        Path file = tmp.resolve("scenario.yaml");
        Files.writeString(file, """
                id: t
                type: test
                title: two stages
                requirement: do it
                baseline: empty
                stages:
                  - id: first
                    agent: first
                  - id: second
                    agent: second
                    dependsOn: [first]
                    maxAttempts: 2
                """);
        return file;
    }

    OrchestratorService service(List<Agent> agents) {
        return new OrchestratorService(agents, new PolicyEngine(), new MavenRunner("", false), tmp.resolve("runs").toString(),
                tmp.resolve("target").toString(), 1);
    }

    @Test
    void aFailedRunIsRecoveredOnResumeWithoutRedoingWhatSucceeded() throws Exception {
        AtomicInteger firstRuns = new AtomicInteger();
        AtomicInteger secondRuns = new AtomicInteger();
        var service = service(List.of(
                agent("first", ctx -> {
                    firstRuns.incrementAndGet();
                    return new AgentResult().artifact("a", Json.object());
                }),
                agent("second", ctx -> {
                    if (secondRuns.incrementAndGet() <= 2) {
                        throw new IllegalStateException("broken until fixed");
                    }
                    return new AgentResult().artifact("b", Json.object());
                })));
        RunState s = service.create(scenario(), ApprovalGateway.Mode.INBOX, null, false);
        assertThat(service.execute(s.runId).status).isEqualTo(RunState.RunStatus.FAILED);

        RunState resumed = service.resume(s.runId, "alex");
        assertThat(resumed.status).isEqualTo(RunState.RunStatus.COMPLETED);
        assertThat(firstRuns.get()).isEqualTo(1); // kept, not redone
        assertThat(secondRuns.get()).isEqualTo(3);
        var recovered = AuditLog.read(service.paths(s.runId).audit()).stream()
                .filter(e -> e.path("action").asString().equals("run.recovered")).findFirst().orElseThrow();
        assertThat(recovered.path("actor").asString()).isEqualTo("human:alex");
        assertThat(recovered.path("details").path("stages").toString()).contains("second");
    }

    @Test
    void anUnavailableProviderPausesTheRunWithoutUsingAnAttempt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        class BadRequestException extends RuntimeException {
            BadRequestException(String m) {
                super(m);
            }
        }
        var service = service(List.of(
                agent("first", ctx -> new AgentResult().artifact("a", Json.object())),
                agent("second", ctx -> {
                    if (calls.incrementAndGet() == 1) {
                        throw new ProviderUnavailableException("Claude (anthropic)",
                                new BadRequestException("400 Your credit balance is too low to access the Anthropic API."));
                    }
                    return new AgentResult().artifact("b", Json.object());
                })));
        RunState s = service.create(scenario(), ApprovalGateway.Mode.INBOX, null, false);
        RunState stopped = service.execute(s.runId);
        assertThat(stopped.status).isEqualTo(RunState.RunStatus.SAFE_STOPPED);
        assertThat(stopped.statusReason).contains("credit balance is too low", "resume");
        assertThat(stopped.stages.get("second").status).isEqualTo(RunState.StageStatus.PENDING);
        assertThat(stopped.stages.get("second").attempts).isZero(); // the outage did not use an attempt

        assertThat(service.resume(s.runId, "alex").status).isEqualTo(RunState.RunStatus.COMPLETED);
    }

    @Test
    void providerSideErrorsAreToldApartFromProblemsWithTheWork() {
        class RateLimitException extends RuntimeException {
        }
        class BadRequestException extends RuntimeException {
            BadRequestException(String m) {
                super(m);
            }
        }
        assertThat(ProviderUnavailableException.isProviderSide(new RateLimitException())).isTrue();
        assertThat(ProviderUnavailableException.isProviderSide(
                new BadRequestException("400 Your credit balance is too low to access the Anthropic API"))).isTrue();
        assertThat(ProviderUnavailableException.isProviderSide(new BadRequestException("400 max_tokens is too large"))).isFalse();
        assertThat(ProviderUnavailableException.isProviderSide(new IllegalStateException("compile error"))).isFalse();
    }
}
