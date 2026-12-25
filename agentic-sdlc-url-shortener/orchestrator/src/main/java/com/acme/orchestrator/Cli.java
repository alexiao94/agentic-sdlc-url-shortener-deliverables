package com.acme.orchestrator;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.acme.orchestrator.agents.llm.ModelRouter;
import com.acme.orchestrator.governance.ApprovalGateway;
import com.acme.orchestrator.model.ApprovalDecision;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

/** Command-line interface. Run without arguments for usage. */
@Component
public class Cli implements CommandLineRunner, ExitCodeGenerator {

    private static final String USAGE = """
            Usage: orchestrator <command> [options]

              build "<request>" [--repository=OWNER/NAME | --target=DIR] [--approvals=interactive|inbox]
                    [--conventions=FILE] [--model=...]
                  Build or change a service from a plain-language request. Agents write the spec, design,
                  a task plan and the code; you approve the spec, design, plan, any high-impact change and
                  the release, which opens a pull request on the service's repository (merging it on GitHub
                  completes the run). An existing repository is changed from its main branch; a new name is
                  created, private, from the platform template at the first release. Default repository:
                  orchestrator.repository. --target=DIR builds in a local folder instead. 'interactive'
                  (default) asks on this console; 'inbox' pauses until 'approve' is called.
                  --model=PROVIDER:MODEL           every agent role, e.g. --model=github:openai/gpt-4.1
                  --model=ROLE=PROVIDER:MODEL      one role: requirements-analyst, architect, planner, implementer
                  Providers: anthropic (Claude; default), github (GitHub Models, needs GITHUB_MODELS_TOKEN),
                  ollama (a local Ollama server, offline, e.g. --model=ollama:qwen2.5-coder:32b),
                  claude-code (your Claude subscription through the Claude Code program, personal use,
                  e.g. --model=claude-code:claude-sonnet-5-5).
              run <scenario.yaml> [--offline] [--approvals=scripted|interactive|inbox] [--target=DIR] [--model=...]
                  Start a run. Live by default: Claude writes requirements, design and code (needs
                  ANTHROPIC_API_KEY or 'ant auth login'; without credentials each live stage falls back
                  to its replay agent). --offline replays the scenario's recorded fixtures only.
                  'scripted' uses the decisions recorded in the scenario; 'inbox' pauses at every
                  checkpoint until 'approve' is called; 'interactive' prompts on the console.
              resume <runId> [--by=NAME]           Continue a paused or safe-stopped run (clears the kill switch).
              approve <runId> <stage> --decision=approve|reject|amend --by=NAME [--comment=TEXT]
                      [--amendment=TEXT] [--reopen=STAGE] [--answer=QID=OPTION ...]
              stop <runId> --by=NAME [--reason=TEXT]   Engage the kill switch (safe stop at the next step).
              status <runId> | list | verify <runId> | metrics
              demo [--offline] [--target=DIR]      Greenfield, then brownfield, then ambiguous, on one target.
              serve                                REST API on :8090 (runs, reports, approvals).
            """;

    private final OrchestratorService service;
    private final ModelRouter models;
    private int exitCode;

    public Cli(OrchestratorService service, ModelRouter models) {
        this.service = service;
        this.models = models;
    }

    /** {@code --model=provider:model} sets every role; {@code --model=role=provider:model} sets one. */
    Map<String, String> modelChoices(List<String> values) {
        Map<String, String> choices = new LinkedHashMap<>();
        for (String v : values == null ? List.<String>of() : values) {
            int eq = v.indexOf('=');
            if (eq < 0) {
                ModelRouter.ROLES.forEach(r -> choices.put(r, v));
            } else {
                choices.put(v.substring(0, eq).strip(), v.substring(eq + 1).strip());
            }
        }
        return models.validate(choices);
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    @Override
    public void run(String... args) throws Exception {
        if (args.length == 0 || args[0].equals("serve")) {
            if (args.length == 0) {
                System.out.println(USAGE);
            }
            return;
        }
        List<String> pos = new ArrayList<>();
        Map<String, List<String>> opt = new LinkedHashMap<>();
        for (String a : args) {
            if (a.startsWith("--")) {
                int eq = a.indexOf('=');
                String k = eq < 0 ? a.substring(2) : a.substring(2, eq);
                opt.computeIfAbsent(k, x -> new ArrayList<>()).add(eq < 0 ? "true" : a.substring(eq + 1));
            } else {
                pos.add(a);
            }
        }
        // Live is the default; --live is still accepted for clarity.
        boolean live = !opt.containsKey("offline");
        try {
            switch (pos.getFirst()) {
                case "build" -> {
                    String request = String.join(" ", pos.subList(1, pos.size())).strip();
                    if (request.isEmpty()) {
                        throw new IllegalArgumentException("build needs a request, e.g. build \"Build a URL shortener ...\"");
                    }
                    RunState s = service.createFromPrompt(request,
                            ApprovalGateway.Mode.valueOf(one(opt, "approvals", "interactive").toUpperCase()),
                            opt.containsKey("target") ? Path.of(one(opt, "target", null)) : null,
                            opt.containsKey("conventions") ? Path.of(one(opt, "conventions", null)) : null,
                            modelChoices(opt.get("model")), one(opt, "repository", null));
                    System.out.println("Created run " + s.runId + " from your request, "
                            + (s.repository != null ? "repository " + s.repository : "target " + s.targetPath));
                    Map<String, String> used = new LinkedHashMap<>(models.defaults());
                    used.putAll(s.models);
                    System.out.println("Models: " + used);
                    System.out.println("Workflow: " + service.paths(s.runId).root().resolve("scenario.yaml"));
                    report(service.execute(s.runId));
                }
                case "run" -> {
                    RunState s = service.create(Path.of(arg(pos, 1, "scenario file")),
                            ApprovalGateway.Mode.valueOf(one(opt, "approvals", "scripted").toUpperCase()),
                            opt.containsKey("target") ? Path.of(one(opt, "target", null)) : null, live,
                            modelChoices(opt.get("model")));
                    System.out.println("Created run " + s.runId + (live ? " (live)" : " (offline replay)"));
                    report(service.execute(s.runId));
                }
                case "resume" -> report(service.resume(arg(pos, 1, "run id"), one(opt, "by", "operator")));
                case "approve" -> {
                    Map<String, String> answers = new LinkedHashMap<>();
                    for (String a : opt.getOrDefault("answer", List.of())) {
                        answers.put(a.substring(0, a.indexOf('=')), a.substring(a.indexOf('=') + 1));
                    }
                    var decision = new ApprovalDecision(
                            ApprovalDecision.Kind.valueOf(one(opt, "decision", "approve").toUpperCase()),
                            required(opt, "by"), one(opt, "comment", ""), one(opt, "amendment", null),
                            one(opt, "reopen", null), answers);
                    System.out.println("Decision recorded: " + service.approve(arg(pos, 1, "run id"), arg(pos, 2, "stage"), decision));
                    System.out.println("Continue with: resume " + pos.get(1));
                }
                case "stop" -> {
                    service.stop(arg(pos, 1, "run id"), required(opt, "by"), one(opt, "reason", "manual stop"));
                    System.out.println("Kill switch engaged; the run stops safely at its next step.");
                }
                case "status" -> System.out.println(Json.MAPPER.writeValueAsString(service.status(arg(pos, 1, "run id"))));
                case "list" -> service.list().forEach(s -> System.out.printf("%-45s %-20s %s%n", s.runId, s.status,
                        s.statusReason == null ? "" : s.statusReason));
                case "verify" -> {
                    var broken = service.verifyAudit(arg(pos, 1, "run id"));
                    System.out.println(broken.map(b -> "AUDIT CHAIN BROKEN: " + b).orElse("Audit chain intact."));
                    exitCode = broken.isPresent() ? 3 : 0;
                }
                case "metrics" -> System.out.println(Json.MAPPER.writeValueAsString(service.aggregateMetrics()));
                case "demo" -> demo(opt.containsKey("target") ? Path.of(one(opt, "target", null)) : null, live);
                default -> {
                    System.out.println(USAGE);
                    exitCode = 64;
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.err.println("error: " + e.getMessage());
            exitCode = 64;
        }
    }

    private void demo(Path target, boolean live) throws Exception {
        for (String scenario : List.of("greenfield", "brownfield", "ambiguous")) {
            RunState s = service.create(Path.of("scenarios", scenario, "scenario.yaml"), ApprovalGateway.Mode.SCRIPTED,
                    target, live);
            System.out.println("\n=== " + scenario + (live ? " (live)" : " (offline replay)") + ": run " + s.runId + " ===");
            s = service.execute(s.runId);
            report(s);
            if (s.status != RunState.RunStatus.COMPLETED) {
                System.out.println("Stopping the demo: the next scenario builds on this one's promoted result."
                        + (s.status == RunState.RunStatus.PAUSED_FOR_APPROVAL
                        ? " Decide with 'approve', then 'resume " + s.runId + "'." : ""));
                return;
            }
        }
    }

    private void report(RunState s) {
        System.out.println("Run " + s.runId + " -> " + s.status + (s.statusReason == null ? "" : " (" + s.statusReason + ")"));
        s.stages.forEach((id, st) -> System.out.printf("  %-16s %-18s executions=%d%s%s%n", id, st.status, st.executions,
                st.usedFallback ? "  (fallback agent)" : "",
                st.lastError == null || st.status == RunState.StageStatus.SUCCEEDED ? "" : "  last error: " + abbreviate(st.lastError)));
        System.out.println("Report: " + service.paths(s.runId).report());
        if (s.status == RunState.RunStatus.PAUSED_FOR_APPROVAL) {
            s.stages.values().stream().filter(st -> st.status == RunState.StageStatus.AWAITING_APPROVAL).forEach(st -> {
                System.out.println("\nWaiting for your decision on '" + st.id + "'. Review:");
                System.out.println("  " + service.paths(s.runId).root().resolve("approvals").resolve(st.id + ".request.json"));
                System.out.println("Then decide and continue:");
                System.out.println("  approve " + s.runId + " " + st.id + " --decision=approve|reject|amend --by=YOUR_NAME"
                        + " [--comment=...] [--amendment=... --reopen=STAGE]"
                        + ("clarification".equals(st.id) ? " [--answer=Q1=OPTION ...]" : ""));
                System.out.println("  resume " + s.runId + " --by=YOUR_NAME");
            });
        }
        exitCode = switch (s.status) {
            case COMPLETED, PAUSED_FOR_APPROVAL -> 0;
            default -> 2;
        };
    }

    private static String abbreviate(String s) {
        String one = s.replace('\n', ' ');
        return one.length() > 160 ? one.substring(0, 157) + "..." : one;
    }

    private static String arg(List<String> pos, int i, String name) {
        if (pos.size() <= i) {
            throw new IllegalArgumentException("missing " + name);
        }
        return pos.get(i);
    }

    private static String one(Map<String, List<String>> opt, String key, String dflt) {
        return opt.containsKey(key) ? opt.get(key).getLast() : dflt;
    }

    private static String required(Map<String, List<String>> opt, String key) {
        String v = one(opt, key, null);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("--" + key + " is required (approvals and stops are attributed)");
        }
        return v;
    }
}
