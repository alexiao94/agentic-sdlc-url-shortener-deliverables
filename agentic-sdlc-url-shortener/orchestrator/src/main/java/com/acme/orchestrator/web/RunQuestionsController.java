package com.acme.orchestrator.web;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import com.acme.orchestrator.OrchestratorService;
import com.acme.orchestrator.agents.llm.ModelRouter;
import com.acme.orchestrator.agents.llm.RunAdvisor;
import com.acme.orchestrator.engine.Workspace;
import com.acme.orchestrator.governance.AuditLog;
import com.acme.orchestrator.model.RunState;
import com.acme.orchestrator.support.Json;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The run's chat: questions a person asks about a run at any time (working, paused at a checkpoint, stopped,
 * finished), answered by a model that can read the run's artifacts, event history and code but change nothing
 * ({@link RunAdvisor}). Each question and its answer is kept in {@code runs/<id>/questions/<n>.json}, with the
 * checkpoint that was waiting when it was asked; the run itself never reads them, so asking cannot change what
 * the run does: only decisions do.
 *
 * <p>Answers can take a minute, so a question is answered in the background: the console polls the list.
 * The model is the run's own choice for the role that produced the waiting checkpoint (requirements, design,
 * plan, implementation), and the planner's otherwise.
 */
@RestController
@RequestMapping("/runs/{runId}/questions")
public class RunQuestionsController {

    static final int MAX_QUESTION_CHARS = 4_000;
    private static final Logger log = LoggerFactory.getLogger(RunQuestionsController.class);

    private final OrchestratorService service;
    private final ModelRouter models;
    private final ExecutorService answering = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "run-questions");
        t.setDaemon(true);
        return t;
    });

    public RunQuestionsController(OrchestratorService service, ModelRouter models) {
        this.service = service;
        this.models = models;
    }

    public record Question(String question, String by) {
    }

    /**
     * The conversation, oldest first: each question with its answer, or "pending", or why it failed. Includes
     * questions asked at a checkpoint before the chat covered the whole run ({@code questions/<stage>/}), marked
     * with that checkpoint.
     */
    @GetMapping
    public List<JsonNode> list(@PathVariable String runId) {
        List<JsonNode> out = new ArrayList<>(own(runId));
        Path dir = dir(runId);
        if (Files.isDirectory(dir)) {
            try (Stream<Path> stages = Files.list(dir)) {
                for (Path stage : stages.filter(Files::isDirectory).toList()) {
                    try (Stream<Path> files = Files.list(stage)) {
                        files.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().forEach(f -> {
                            ObjectNode e = (ObjectNode) read(f);
                            if (!e.hasNonNull("checkpoint")) {
                                e.put("checkpoint", stage.getFileName().toString());
                            }
                            out.add(e);
                        });
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        out.sort(java.util.Comparator.comparing((JsonNode e) -> e.path("askedAt").asString()));
        return out;
    }

    /** The questions asked in the chat itself ({@code questions/<n>.json}), in the order asked. */
    private List<JsonNode> own(String runId) {
        Path dir = dir(runId);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().endsWith(".json")).sorted()
                    .map(RunQuestionsController::read).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Asks a question about the run, whatever state it is in; it is answered in the background. */
    @PostMapping
    public ResponseEntity<JsonNode> ask(@PathVariable String runId, @RequestBody Question body) {
        String question = body == null || body.question() == null ? "" : body.question().strip();
        if (question.isEmpty()) {
            throw new IllegalArgumentException("the question is empty");
        }
        if (question.length() > MAX_QUESTION_CHARS) {
            throw new IllegalArgumentException("keep the question under " + MAX_QUESTION_CHARS + " characters");
        }
        RunState state = service.status(runId);
        String waiting = waitingCheckpoint(state);
        ModelRouter.ModelRef ref = modelFor(state, waiting);
        models.gateway(ref);   // refused now, not in the background, if policy does not allow the provider

        ObjectNode entry;
        Path file;
        synchronized (this) {
            int n = own(runId).size() + 1;
            file = dir(runId).resolve(String.format("%04d.json", n));
            entry = Json.object().put("id", n)
                    .put("by", body.by() == null || body.by().isBlank() ? "reviewer" : body.by().strip())
                    .put("question", question).put("askedAt", Instant.now().toString())
                    .put("runStatus", state.status.name()).put("checkpoint", waiting)
                    .put("status", "pending").put("model", ref.toString());
            write(file, entry);
        }
        JsonNode asked = entry.deepCopy();   // the background answer fills in entry; the reply shows it as asked
        answering.submit(() -> answer(runId, ref, file, entry));
        return ResponseEntity.accepted().body(asked);
    }

    private void answer(String runId, ModelRouter.ModelRef ref, Path file, ObjectNode entry) {
        try {
            RunAdvisor.Answer a = RunAdvisor.answer(models.gateway(ref), view(runId, entry.path("askedAt").asString()),
                    entry.path("question").asString());
            entry.put("status", "answered").put("answer", a.text()).put("modelReported", String.valueOf(a.model()))
                    .put("inputTokens", a.inputTokens()).put("outputTokens", a.outputTokens()).put("turns", a.turns());
        } catch (Exception e) {
            log.warn("[{}] question {} not answered: {}", runId, entry.path("id").asInt(), e.toString());
            entry.put("status", "failed").put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        entry.put("answeredAt", Instant.now().toString());
        synchronized (this) {
            write(file, entry);
        }
    }

    /** The run as it stands now, read from its files; the run may be working while this reads. */
    RunAdvisor.RunView view(String runId, String askedAt) throws IOException, InterruptedException {
        RunState state = service.status(runId);
        var paths = service.paths(runId);
        List<String> stages = new ArrayList<>();
        state.stages.forEach((id, st) -> stages.add(id + ": " + st.status + (st.executions > 1 ? ", ran " + st.executions + " times" : "")
                + (st.status == RunState.StageStatus.FAILED && st.lastError != null ? ", last error: " + shorten(st.lastError) : "")));
        List<JsonNode> checkpoints = new ArrayList<>();
        state.stages.values().stream().filter(st -> st.status == RunState.StageStatus.AWAITING_APPROVAL).forEach(st -> {
            Path request = paths.root().resolve("approvals").resolve(st.id + ".request.json");
            if (Files.exists(request)) {
                checkpoints.add(Json.MAPPER.readTree(request.toFile()));
            }
        });
        List<String> events = AuditLog.read(paths.audit()).stream().map(RunQuestionsController::eventLine).toList();
        List<RunAdvisor.Exchange> earlier = new ArrayList<>();
        for (JsonNode e : list(runId)) {
            // Earlier means asked before this question (ISO-8601 instants compare as text).
            if ("answered".equals(e.path("status").asString()) && e.path("askedAt").asString().compareTo(askedAt) < 0) {
                earlier.add(new RunAdvisor.Exchange(e.path("question").asString(), e.path("answer").asString()));
            }
        }
        Path scenario = state.scenarioPath == null ? null : Path.of(state.scenarioPath);
        return new RunAdvisor.RunView(request(state),
                state.status + (state.statusReason == null ? "" : ": " + state.statusReason), stages, checkpoints, events,
                artifacts(paths.context()), Files.isDirectory(paths.workspace()) ? Workspace.tree(paths.workspace()) : Map.of(),
                scenario != null && Files.exists(scenario) ? Files.readString(scenario) : "", earlier);
    }

    private static String shorten(String text) {
        return text.length() <= 400 ? text : text.substring(0, 400) + "...";
    }

    static String eventLine(JsonNode e) {
        String details = e.path("details").isMissingNode() || e.path("details").isNull() ? "" : e.path("details").toString();
        return e.path("ts").asString() + " " + e.path("actor").asString() + " " + e.path("action").asString()
                + (e.path("stage").asString().isEmpty() ? "" : " [" + e.path("stage").asString() + "]")
                + (details.isEmpty() || details.equals("{}") ? "" : " " + (details.length() > 300 ? details.substring(0, 300) + "..." : details));
    }

    /** The checkpoint waiting for a decision, if any (the first one when parallel tasks wait together). */
    static String waitingCheckpoint(RunState state) {
        return state.stages.values().stream().filter(st -> st.status == RunState.StageStatus.AWAITING_APPROVAL)
                .map(st -> st.id).findFirst().orElse(null);
    }

    /** The run's model for the role that produced {@code stage}; the planner's when there is none or another. */
    ModelRouter.ModelRef modelFor(RunState state, String stage) {
        String s = stage == null ? "" : stage;
        String role = switch (s) {
            case "requirements", "clarification" -> "requirements-analyst";
            case "design" -> "architect";
            case "implement" -> "implementer";
            default -> s.startsWith("task-") ? "implementer" : "planner";
        };
        String chosen = state.models == null ? null : state.models.get(role);
        return ModelRouter.ModelRef.parse(chosen != null && !chosen.isBlank() ? chosen : models.defaults().get(role));
    }

    private static Map<String, JsonNode> artifacts(Path context) throws InterruptedException {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (!Files.exists(context)) {
            return out;
        }
        JsonNode all = null;
        for (int attempt = 1; all == null; attempt++) {   // the run may be rewriting it
            try {
                all = Json.MAPPER.readTree(context.toFile());
            } catch (tools.jackson.core.JacksonException e) {
                if (attempt >= 20) {
                    throw e;
                }
                Thread.sleep(25);
            }
        }
        all.properties().forEach(e -> {
            if (e.getValue().isArray() && !e.getValue().isEmpty()) {
                out.put(e.getKey(), e.getValue().get(e.getValue().size() - 1).path("value"));
            }
        });
        return out;
    }

    /** What the run was asked to do, in the requester's words. */
    private static String request(RunState state) {
        try {
            var scenario = OrchestratorService.loadScenario(Path.of(state.scenarioPath));
            return scenario.requirement() != null && !scenario.requirement().isBlank() ? scenario.requirement() : scenario.title();
        } catch (RuntimeException e) {
            return state.runId;
        }
    }

    private Path dir(String runId) {
        return service.paths(runId).root().resolve("questions");
    }

    /**
     * Replaces the entry in one step, so a reader sees the old or the new version, never half of one. On Windows
     * the replace is refused while the console is reading the file: it is retried, briefly.
     */
    private static void write(Path file, JsonNode entry) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, entry.toPrettyString());
            for (int attempt = 1; ; attempt++) {
                try {
                    Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                    return;
                } catch (java.nio.file.FileSystemException e) {
                    if (attempt >= 80) {
                        throw e;
                    }
                    pause();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads an entry; retried briefly while the answer is replacing it (Windows refuses reads during a replace). */
    private static JsonNode read(Path file) {
        for (int attempt = 1; ; attempt++) {
            try {
                return Json.MAPPER.readTree(file.toFile());
            } catch (tools.jackson.core.JacksonException e) {
                if (attempt >= 80) {
                    throw e;
                }
                pause();
            }
        }
    }

    private static void pause() {
        try {
            Thread.sleep(25);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    ResponseEntity<Map<String, String>> bad(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @PreDestroy
    void shutdown() {
        answering.shutdownNow();
    }

    /** For tests: wait for the questions asked so far to be answered. */
    boolean drain(long seconds) throws InterruptedException {
        answering.shutdown();
        return answering.awaitTermination(seconds, java.util.concurrent.TimeUnit.SECONDS);
    }
}
