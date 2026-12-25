# Engineering summary

## 1. Plan and rationale

The assignment's critical differentiator is the orchestration layer, so the plan was:

1. **Real code from the start.** Build a lightweight v1 shortener by hand (the replay fixtures), so the
   orchestrator manages real code with real tests rather than toy artifacts. The production standard is
   then written down as reviewable rules (`scenarios/conventions.md`) that the live agents build to, and
   that the policy engine and security review enforce.
2. **A governed engine, not a pipeline.** A validated DAG plus a single-threaded coordinator. Everything the
   brief asks for (gates, approvals, retries, fallback, rollback, safe stop, re-planning, lineage, audit,
   metrics) is a property of the coordinator, so every agent gets it for free and cannot bypass it.
3. **Agents behind one contract.** Creative work (requirements, design, code) goes to Claude-backed live
   agents, the default. Judgement (impact analysis, tests, security review, docs, release readiness) is
   always computed from the real codebase. Each live agent has a replay agent as fallback, reading recorded
   fixtures, so the system also runs without an API key, deterministically in tests, and with scripted
   faults to prove recovery.
4. **Prove it with three scenarios**, each injecting a different realistic failure, and let the governed
   pipeline produce the product.
5. **Test the engine directly** with fake agents, so every control path is covered deterministically.
6. **Re-centred on the request after the first live run.** That run showed the weak point: a single model
   reply asked to write the whole service, which spent minutes thinking and was then declined mid-reply,
   three times. The system now starts from a plain-language request (`build "<request>"`), a planner
   agent decomposes the approved design into tasks that become stages of the graph, and the implementer is
   a tool-using agent loop that works task by task, with every write checked by policy before it happens.
7. **Made delivery realistic after the first successful live build.** An approved release used to be
   copied into a folder. Now each service lives in its own GitHub repository, a release is a pull request
   with the evidence in its description, CI re-runs the tests independently, merging on GitHub is the final
   approval, and a deploy workflow publishes a labelled image that the console shows as deployed.

## 2. Artifacts

| Artifact | Where |
|---|---|
| Orchestrator (Spring Boot 4.2, Java 21) | `orchestrator/`: engine, governance, agents, CLI (`build "<request>"`), REST oversight API |
| Governed workflow for requests | `orchestrator/src/main/resources/workflows/build.yaml`; each run records the filled-in copy as `runs/<id>/scenario.yaml` |
| URL shortener (production: PostgreSQL, Redis, Spring Security, Actuator, web interface) | Its own repository, [alexiao94/shortener-service](https://github.com/alexiao94/shortener-service): 0.1.0 built by a greenfield run, 0.2.0 (web interface) by a brownfield run, each merged from the run's pull request; its API contract, configuration reference and changelog are generated into its `docs/` |
| Platform template for new service repositories | `orchestrator/src/main/resources/repo-template/`: CI, deploy workflow, Dockerfile with provenance labels, secret-scan rules |
| Release path | `release/` package: `Repositories`, `PullRequestPromoter`, `ReleaseNotes`, `PullRequests`; the merge checkpoint (`merge-gate`) and `PullRequestWatcher` |
| Lightweight URL shortener v1.2.0 (H2, in-process cache and rate limiter) | Replay fixtures: `scenarios/greenfield/changeset/` plus the brownfield and ambiguous change files; `demo --offline` builds it |
| Engineering rules for the product (stack, dependencies, security, tests) | `scenarios/conventions.md` |
| Live agents' instructions | `orchestrator/src/main/resources/prompts/*.md` |
| Scenario definitions (graph, gates, autonomy, replay fixtures, decisions) | `scenarios/*/scenario.yaml` |
| Per-run engineering reports, patches, audit logs, lineage, metrics | `runs/<id>/`; demo copies in `docs/sample-runs/` |
| Web approval console | `orchestrator/src/main/resources/static/` on the oversight API (`serve`, http://localhost:8090) |
| Tests | 153 orchestrator tests, in CI on every pull request; the service's own suite (614 tests at 0.4.4) in its repository's CI; the lightweight service's 48 tests run in every offline `verify` stage |
| Containers | `docker/orchestrator.Dockerfile`, `docker/service.Dockerfile` (replay build), `docker-compose.yml`, opt-in `docker-compose.testcontainers.yml`; the service repository has its own Dockerfile and `docker-compose.yml` |

## 3. Testing approach

| Level | What | Count |
|---|---|---|
| Lightweight service, unit | Code generation, URL and alias validation (incl. private/IPv6/metadata hosts), token bucket with a fake clock, LRU cache, visitor anonymisation | 19 |
| Lightweight service, integration | Full Spring context, real H2 and Flyway, through MockMvc: every endpoint and error code, auth, rate limit, expiry with a controllable clock, the BUG-142 regression, denylist, UTM sanitisation | 29 |
| Production service | Written by the live implementer to the conventions: integration tests against real PostgreSQL and Redis (Testcontainers), unit tests for pure logic, at least one per requirement, enforced by the traceability gate | per build |
| Engine behaviour | Fake instantaneous agents: parallel barrier and lineage, retry/backoff and MTTR, fallback, exhaustion and skip, reopen with rollback, bounded cycles, gate-driven insertion plus resume with the rebuilt graph, durable pause/resume, reject with feedback, amendment with precise staleness, kill switch, critical policy, scope block, budget, timeout, promotion approval and drift refusal, standing approvals, unavailable agent skipping straight to fallback, a refusal not retried and its category recorded, replay fallback refused after live upstream stages, an approved plan expanded into task stages in dependency order (and rebuilt on resume), a revised plan replacing earlier task stages, plan structure checks, the user-facing-surfaces gate, a rejected or amended clarification sent to the stage that asked the questions, parallel stages whose changes collide redone one at a time without using attempts | 30 |
| Run lifecycle | A failed run recovered on resume without redoing what succeeded; a provider outage (credit, rate limit) pausing the run without using an attempt | 3 |
| Release and repositories | Against real git, with bare repositories standing in for GitHub and only the `gh` calls answered: a release becomes a branch and a PR without touching the local checkout; refused if `main` changed since the run started; a new service's repository created only at its first approved release, template on `main` and `.github/` kept; an existing repository worked on from a fresh `main`; a target outside any repository refused; PR state and CI checks parsed; merged approves, closed rejects, the console cannot decide the merge | 11 |
| Activity feed | Tool calls described and recorded per stage, policy blocks and errors marked, model narration per turn | 3 |
| Live agents | Against a scripted model whose tool calls run through the real tool handlers: tools work on a private copy and every write is checked by policy (scope, released migration, secret rejected; new migration flagged); `finish` must carry valid traceability; a task stage implements its plan task; integration maps requirements to tests and carries feedback; an agent that never finishes fails; the planner's output shape; a plain request becomes a governed run with its workflow recorded; system prompt = role file + conventions (not for the analyst); model, turns and prompt-file hashes recorded; missing or empty prompt files stop startup; spec and design shapes; live/offline role mapping; the analyst sees the clarifier's questions and why its last spec was rejected | 20 |
| Governance | Graph validation (cycles, dangling edges, upstream-only reopen, rollback of invalid edits), every policy rule incl. comment and placeholder false positives, the dependency allowlist (new and changed POMs, and the real `application.yml` binding), audit tamper detection, readable approval summaries; browser-code rules (XSS sinks, inline code, third-party assets, keys in persistent storage) | 16 |
| Model providers | Per-role defaults and per-run choices, provider allowlist (also for configured defaults), one gateway per model; GitHub Models against an in-process OpenAI-compatible server: model id, system prompt, tools and bearer token on the wire, our handler run and its result sent back with the call id, usage summed, turn budget, content filter as a recorded refusal, length cut-off, strict JSON-schema response format, missing token; Claude structured-output schemas build with the libraries on the classpath; Ollama with no token, not running, or the model not pulled stops safely | 17 |
| Web console API | Starting a build from a typed request (an empty one is refused), runs listed newest first with their request. Checked by hand against a running server: the page and script are served, a checkpoint is returned with its readable summary, a decision without a name is refused, and approving resumes the run to its next checkpoint with the decision in the audit log. Also: model choices per run, provider policy, usage per stage, each agent's latest steps (running stages first) | 6 |
| Agents | Ambiguity detection, impact analysis on the real v1 code, docs from source, replace-anchor safety, the security review's two accepted API-protection designs and its allowlist, and a **CI guard** that every scenario parses into a valid graph and every replay attempt applies cleanly to its baseline; a surface left out with no reason becomes its own question; a schema change approved on the task that wrote it counts for the release | 11 |
| Production stack | A scratch application with exactly the conventions' stack (PostgreSQL 17 and Redis 7 through Testcontainers 2, Flyway, Spring Security with `springSecurity()` MockMvc, Actuator probes, ECS logs, springdoc 3.3.0) built and tested on the host, and inside the orchestrator container with Maven offline | manual |
| End to end | `demo --offline` (3 governed runs running the service's own suite at each `verify` stage), CLI and REST approval flows, HTTP smoke test of the packaged lightweight service, byte-for-byte reproducibility of the offline build | manual, see README |

### Defects the governed pipeline caught during development

The pipeline also caught genuine mistakes of mine while I built this. These were not injected:

| Defect | Caught by |
|---|---|
| v1.1 mapper used `ResultSet.wasNull()` after reading other columns: every uncapped link was treated as exhausted (all redirects 410) | `verify` stage (5 failing tests), reopen loop |
| Campaign test expected two clicks with different `utm_medium` to group together | `verify` stage |
| SEC-003 regex missed `new java.util.Random(`; CMP-001 missed `ALTER TABLE ... ADD COLUMN ip_address` | the injected faults passed the first demo runs; both rules fixed and covered by tests |
| YAML anchors silently resolved to the anchor name, so traceability vanished | `acceptance_verified` gate (0/9 requirements verified despite 38 passing tests) |
| A superseded `verify` kept running after a reopen and its stale result triggered a second reopen | Run log; fixed with cancellation and frozen snapshots; covered by tests |
| Impact analysis counted class names inside string literals as dependencies | Report review; fixed by scanning code only |

### What the first live run showed

The first run against the real model (greenfield, before the redesign) produced a strong spec (20
requirements, 8 quantified NFRs) and design in about 5 minutes. Then:

| Finding | Response |
|---|---|
| The single-reply implementer was declined by the model's safety system mid-reply, three times, after 2-6 minutes of output each; the category was not recorded | Refusals now raise `ModelRefusedException` with category, retry hint and tokens billed, and are not retried with the same prompt. A capped diagnostic call showed the model spends its first 16k tokens thinking before writing any code, so one huge reply is fragile and costly to lose. The implementer is now a task-by-task tool loop. |
| The stage then fell back to the recorded implementer, whose code answers the recorded spec, not the live one; the `acceptance_verified` gate caught it (REQ-10..20 had no tests) and the run safe-stopped without promoting anything | Replay fallback is refused when upstream stages ran live (`fallback.refused`); the stage stops for a human instead of wasting cycles |
| The security review recognised only the interceptor design of API protection and had its own hard-coded dependency list, so it would have blocked every Spring Security build | SEC-011 accepts either design; SEC-012 uses the shared allowlist (found before the run, from reading the code) |

Adding GitHub Models, a smoke test of the packaged app caught that Spring AI's JSON-schema library
replaced the version the Anthropic SDK needs, breaking Claude's structured outputs (see "Build vs buy");
and a test exposed that on Windows a reader of `state.json` (the web console polls it) can collide with
the coordinator's atomic rename, which could have safe-stopped a live run. Both sides now retry briefly.

Building the redesign, its tests caught two more defects of mine: task stages inherited an `ALWAYS`
approval from the integration stage (a person would have signed off every task), and `plan_valid` let a
duplicate task id overwrite the first task's dependencies, hiding an unknown dependency.

### What the end-to-end live runs showed

After the redesign, the flow ran live from a plain request to a merged, deployed release, eight times: on
Claude Opus 5.5 through the API for the first two runs, then on Claude Sonnet 5.5 through a Claude
subscription (switched mid-run when the API credit ran out):

| Run | Scenario | Result | Size | Stage runs | Est. cost |
|---|---|---|---|---|---|
| `build-20261222-194127-59d4` | Greenfield: "Build a URL shortener service with core APIs, analytics and reliability features" | 0.1.0: 13 requirements, 9 planned tasks, 294/294 tests, 0 blocking findings | 92 files, +7,955 lines | 46 (4 reopens, 4 rollbacks, 2 recoveries) | ~$25 |
| `build-20261223-183543-21bb` | Brownfield, with clarification: "Make the URL shortener usable by the people it is for ..." | 0.2.0: a web interface; the analyst asked three separate questions about who needs which interface before designing; 7 tasks (three ran in parallel); 366/366 tests; released as PR #2, CI green on a clean machine, merged on GitHub, run completed by the merge, image published | 38 files, +3,715 lines | 22, no failures | ~$12 |
| `build-20261223-204709-8302` | Ambiguous: "Remove temporary the need for a key to use the shortener" | 0.3.0: self-service registration; 2 clarification rounds rejected and 1 amended before the spec; 7 requirements, 6 tasks, 406/406 tests | 32 files, +1,435 lines | 58 (4 rollbacks, 6 recoveries, paused when the API credit ran out) | ~$14 on the API, then subscription |
| `build-20261224-093135-c6c9` | Bug fix: the home page opened the API docs; a generated password was logged | 0.3.1: 3 requirements, 3 tasks, 414/414 tests | 10 files, +132 lines | 14, no failures | subscription |
| `build-20261224-100616-4725` | Enhancement: sign in with e-mail and password, API keys hidden from the web | 0.4.0: a clarification about existing accounts; 15 requirements, 8 tasks, a schema migration and a 10,386-line change approved by policy checkpoint; 521/521 tests | 59 files, +14,253 lines | 34 (3 reopens, 3 rollbacks, 2 recoveries) | subscription |
| `build-20261224-143259-9ad2` | Bug fix: a CI latency test failed | 0.4.2: the first fix could not work (see below); the reviewer amended the requirements and the run re-planned; 8 requirements (2 of them the amendment's), 4 tasks, 536/536 tests | 14 files, +447 lines | 48 (4 rollbacks, 2 recoveries) | subscription |
| `build-20261224-174203-8a85` | Bug fix: `/` and `/app` did not redirect to the homepage | 0.4.3: 3 requirements, 2 tasks, 543/543 tests | 13 files, +209 lines | 13, no failures | subscription |
| `build-20261224-185311-e73c` | Refactor with no change in behaviour: one shared client-address hasher instead of three copies; the 446-line `WebPages` split by concern | 0.4.4: 5 requirements and 3 NFRs (byte-identical pages and Redis keys), 4 tasks, golden tests captured from the old code first; a build change approved by policy checkpoint; 614/614 tests | 85 files, +2,955 / -616 lines | 15, no failures | subscription |

Costs are estimates from recorded tokens at list prices; runs on the subscription use its plan limits, not
per-token billing. The live runs exposed real defects, in the
orchestrator and around it; each was fixed and, where it was code, covered by a test:

| Finding | Fix |
|---|---|
| The API credit ran out mid-run, and the run failed like a broken stage | Provider-side errors (credit, rate limit, overload, an unreachable local model) now pause the run safely without using an attempt; a failed run is recovered on resume, keeping everything that succeeded |
| Verify and security findings alternated: each reopen of implementation fixed the latest finding and could undo the previous fix | Every finding that reopened a stage is carried into each later pass |
| The release check failed three times: the schema-change approval was recorded on the plan task that wrote the migration, not on the integration stage it looked for | An approval on any task stage counts |
| Deployment files under `ops/` (Kubernetes manifest, alerts, load test) were blocked by the implementer's write scope, so one operational requirement was only partly proven | Kept: write scopes are deliberate. Recorded as a follow-up in the release decision |
| The generated service had no web interface: the request said "core APIs", and the analyst bundled "a web dashboard" with "accounts and login" in one question, so answering the authentication question dropped the interface | Every spec now records each user-facing surface with the reason it is or is not needed (gate `surfaces_declared`); a surface with no reason becomes its own question; web pages have conventions and policy rules (WEB-001..005) |
| Run 8302 stopped after two recovery cycles on two tests no agent could make pass: one read `README.md`, which no agent was allowed to write; the other read `docs/CONFIGURATION.md`, which the tech writer generates after the tests run and which listed only the service's own settings | The implementer may write `README.md` (the user-facing guide); policy TST-001 blocks a test that reads `docs/`, and the prompt says to test the sources the generator reads; the configuration reference also lists Spring Boot's settings from `application.yml` |
| A bug-fix run stopped after two recovery cycles with all 528 tests passing: the requirements said "WebLoginIT passes unchanged", the implementer traced them to whole test classes, and the acceptance gate matched only `Class#method`, so every class counted as not passing | A requirement may be traced to a whole test class, which proves it when it ran at least one passing test and none that failed; the implementer's prompt and `finish` tool say so |
| At a clarification checkpoint, Reject and Amend re-ran the step that presents the questions, not the agent that wrote them, so the same questions came back | The reviewer's words go to the asking stage: an amendment as a mandatory requirement, a rejection as what was wrong |
| The planner marked three tasks independent that all edited `pom.xml` and a shared properties class: run in parallel, each finished, the first won, the others were rejected as conflicting and redone in parallel again, until one ran out of attempts and the run failed | A conflict no longer uses an attempt: the stage is redone alone, on the current code; the planner is told that tasks touching the same files are not independent. The run was recovered without redoing its approved spec, design or plan |
| Releasing a new service would have failed: the pull-request release started `git` inside a folder that did not exist yet | Found by checking every scenario against the new release path; the repository is found from the nearest existing folder, and a new service gets its own repository |
| Around the release path: the gitleaks GitHub Action needs PR permissions the workflow did not grant; a registry package belongs to the repository that first published it; branch protection needs a paid plan for a private repository | The secret scan runs the gitleaks CLI; the package's Actions access is a one-time setting; branch protection is a documented gap |
| Operational: restarting the console while a run was executing interrupted the integration pass | A stage still marked running when a run resumes is re-run; restarts now wait for runs to pause |
| A latency requirement could not be met by any code change: the CI test asked for 20 sign-ins per second at bcrypt cost 12, each sign-in spends about 400 ms hashing, and CI measured a p95 of 11,523 ms. The agents' warm-up fix passed locally by chance (it failed twice in the same run before passing) and every gate was green | Not an orchestrator defect: caught by reviewing the release against the run's own measurements. The reviewer kept cost 12 and every limit, moved the load test to an opt-in profile and added CI-safe checks through an amendment. A capacity problem is a decision, not a fix for an agent to guess |
| Stopping a working run from the console forked its audit chain: the coordinator and the stop request appended through two writers, each with its own idea of the chain's end, so two events got the same sequence number (`build-20261222-194127-59d4` at 67, `build-20261223-204709-8302` at 345, `build-20261224-143259-9ad2` at 152; their reports say "BROKEN") | Each append now takes the chain's end from the file under a lock (per file in the process, and a lock file across processes); a test races four writers. Every event of the three logs is present and chained to its predecessor: they forked, nothing was edited. They are left as recorded, since rewriting a tamper-evident log would defeat it |
| Time "waiting for people" added up overlapping waits: two tasks waiting together overnight counted twice, so `8302` showed 19.3 h of waiting in a 12.6 h run | It is now the time during which at least one checkpoint waited (10.0 h for `8302`) |
| An amendment on the release checkpoint changed nothing visible: the stage to re-run defaulted to the release itself, which cannot act on a new requirement, so the same checkpoint came back (twice) | The console asks for the stage explicitly, with "requirements" marked as the usual choice |
| The acceptance gate accepts what the implementer traces: `9ad2`'s REQ-5 (a changelog entry, which the docs stage writes from the spec and tests may not read) was traced to a README test and an unrelated test, and the implementer said so | Not fixed: the gate checks that traced tests exist and pass, not that they test the requirement. The traceability is in the report for the reviewer, and the advisor can be asked about it; a model-based check of traces is a possible next step |
| The console's chat could lose an answer on Windows: reading a question while its answer replaced the file made one side fail (found by the test suite) | Reads and replaces retry briefly |

The live reports in [sample-runs/](sample-runs/): `live-greenfield-REPORT.md` (0.1.0),
`live-web-interface-REPORT.md` (0.2.0) and `live-ci-latency-fix-REPORT.md` (0.4.2), next to the recorded
ones.

### Reliability metrics

Every run derives its metrics from its audit log (`runs/<id>/metrics.json`; `metrics` aggregates across
runs), so they cannot drift from what happened. From the live runs and today's offline replay:

| Run | Stage runs | Stage success | Retries | Rollbacks | Re-plans | Policy blocks | Approvals | Safe stops | Incidents recovered | MTTR | End to end (active / waiting for people) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| Live greenfield 0.1.0 | 46 | 65% | 3 | 4 | 5 | 0 | 6 / 6 | 4 | 6 | 211 min | 13.4 h (84 min / 78 min) |
| Live brownfield 0.2.0 | 22 | 86% | 2 | 0 | 1 | 0 | 7 / 7 | 0 | 3 | 5 min | 99 min (61 min / 38 min) |
| Live ambiguous 0.3.0 | 58 | 57% | 5 | 4 | 7 | 0 | 8 / 11 (2 rejected, 1 amended) | 6 | 6 | 3.9 h | 12.6 h (86 min / 10.0 h) |
| Live bug fix 0.3.1 | 14 | 100% | 0 | 0 | 0 | 0 | 6 / 6 | 0 | 0 | - | 21 min (7 min / 14 min) |
| Live sign-in 0.4.0 | 34 | 85% | 0 | 3 | 4 | 0 | 8 / 8 | 1 | 2 | 26 min | 4.3 h (114 min / 2.5 h) |
| Live CI fix 0.4.2 | 48 | 79% | 0 | 4 | 17 | 0 | 12 / 15 (3 amended) | 3 | 2 | 34 min | 3.1 h (116 min / 70 min) |
| Live redirect fix 0.4.3 | 13 | 100% | 0 | 0 | 0 | 0 | 6 / 6 | 0 | 0 | - | 42 min (27 min / 15 min) |
| Live refactor 0.4.4 | 15 | 100% | 0 | 0 | 0 | 0 | 6 / 6 | 0 | 0 | - | 2.1 h (51 min / 77 min) |
| Replay greenfield | 12 | 75% | 0 | 1 | 1 | 0 | 5 / 5 | 0 | 1 | 6 s | 24 s |
| Replay brownfield | 14 | 79% | 1 | 0 | 2 | 1 | 5 / 6 (1 amended) | 0 | 1 | 6 s | 20 s |
| Replay ambiguous | 12 | 83% | 1 | 0 | 1 | 1 | 5 / 5 | 0 | 2 | 3 s | 20 s |

How to read them:

* **Stage success** counts every attempt, so a gate failure that sends work back (the intended behaviour)
  lowers it. The run-level outcome is what matters: every run above completed, and every failure was
  recovered by the orchestrator or after a person fixed its cause.
* **The live greenfield run's MTTR and end-to-end time are dominated by people, not the system.** Its four
  safe stops were two kill-switch stops (by the operator, to restart the console with fixes), the API
  credit running out (recovered once credit was added) and a release-check bug (recovered once the
  orchestrator was fixed). It was paused overnight in between: 84 minutes of active work in 13.4 hours.
* **The live brownfield run** had no rollbacks or safe stops, and both of its incidents recovered
  automatically within minutes: the architect's reply was cut off at its 16,000-token limit (retried), and
  two tasks running in parallel edited the same files, so the orchestrator detected the conflict and redid
  the later one on the updated code. A third of its time was people reviewing.
* **The live ambiguous run's 3.9 h MTTR** is mostly a night of waiting. Tasks T1 and T2 failed on change
  conflicts (the parallel-tasks defect in the findings above) and safe-stopped the run twice; once fixed
  and recovered, both finished and then waited overnight for approval, and a stage counts as recovered
  only when it succeeds, after its approval. That night is also most of its 10.0 h of waiting. Its six
  safe stops were those two, the API credit running out (7 minutes: the agents were switched to the
  subscription and the run resumed), two verify stops on tests no agent could make pass (fixed in the
  orchestrator) and one kill-switch stop to apply that fix.
* **The bug fixes (0.3.1, 0.4.3)** went through cleanly in under an hour each, a third to two thirds of it
  people reviewing. **The CI fix (0.4.2)** counts 17 re-plans: the amendment made every stage after the
  requirements stale and the plan was redone; 3 amendments because the console first re-ran only the
  release (since fixed).
* **The refactor (0.4.4)** is the only live run with no failed attempt at all: 15 stage runs, 15 successes.
  Its plan put the characterisation tests first (52 byte-exact page snapshots, literal rate-limit hashes,
  a Redis test with a pre-seeded counter), written while the production code was still 0.4.3, so the
  later tasks were checked against the old behaviour rather than their own.
* "Waiting for people" counts the time during which at least one checkpoint waited (overlapping waits
  once), so it never exceeds the end-to-end time.
* Replays run in seconds because their agent outputs are recorded; their failures are injected on purpose.

## 4. Risks, trade-offs and failure scenarios

| Risk / failure scenario | Control in place | Residual |
|---|---|---|
| Agent produces wrong or unsafe code | Write scopes, guardrails, compile gate, real tests, traceability gate, security review, human approval of the release, CI re-running the tests on the pull request, a person merging it | Tests are only as good as the acceptance criteria |
| Agent hangs or crashes | Per-attempt timeout, bounded retries, fallback agent, cancellation kills the build's process tree | - |
| Upstream decision changes mid-run | Amendment and reopen; staleness by content hash; in-flight work cancelled | - |
| Partial change after failure | Snapshot and rollback on every failure path; nothing leaves the sandbox before the release is approved | Workspace snapshots are full copies (fine at this size, not for monorepos) |
| Someone merges to the service's `main` during a run | Optimistic concurrency: the release is refused if `main` no longer matches the code the run started from | Run must start again from the new `main` |
| Runaway loop or cost | Recovery cycles per stage, stage-execution budget, wall-clock budget, kill switch | - |
| Tampered evidence | Hash-chained audit log, `verify` command | A local attacker can rewrite the whole chain; production should anchor hashes externally (WORM store) |
| Coordinator bug | Any exception becomes a safe stop with state persisted and resumable | - |
| Policy false negatives | Two layers (write-time + full review) and unit tests per rule | Regex rules are heuristics; production should add SAST (e.g. Semgrep) and dependency scanning |

**Trade-offs taken deliberately:**

* *Single-threaded coordinator.* Easy to reason about and test; throughput is bounded by agents, not by the
  coordinator.
* *File-based state* (JSON, JSONL) instead of a database. Zero setup for reviewers; one orchestrator process
  per run.
* *Replay agents as fallback.* Reproducible and free to run, but they replay reviewed outputs rather than
  generate them (see limitations).
* *Two builds of the service.* The production build needs Docker for its tests and an API key to exist;
  the lightweight replay build needs neither, which keeps the orchestrator demonstrable and its tests
  free, at the cost of a second, smaller implementation that is labelled as such everywhere.
* *Redis Streams for click events* rather than Kafka: durable enough (append-only file, at-least-once,
  idempotent inserts) without running another cluster; Kafka is the step up for higher volume.
* *Service image packages without re-running tests:* the production suite needs Docker, which an image
  build does not have; it has passed in the `verify` stage and again in CI on the pull request.

### Build vs buy

Teams building agentic systems in production usually assemble them from platforms: agent frameworks,
hosted agent runtimes, durable workflow engines and LLM observability tools. This prototype builds its
orchestration layer instead, because the assignment asks to *design and implement* it and names it the
critical differentiator; on a framework, the part being assessed would be the framework's. The design
keeps the seams where a platform would plug in.

| Concern | Built here | Production choice | What changes, what stays |
|---|---|---|---|
| Durable execution: state, retries, timeouts, resume after a crash, waiting for a human | `RunExecution` with `state.json`, atomic writes and `resume` | **Temporal** (Java SDK); alternatives Camunda, AWS Step Functions | The coordinator becomes a Temporal workflow and each agent an activity; approvals become signals. Persistence, timers, worker scaling and failover come from the platform. The graph, gates, policies and audit stay as they are. |
| Agent loop and tool calling | A tool loop driven in-process on each vendor's SDK: Anthropic's tool runner for Claude, chat completions with tools on the OpenAI SDK for GitHub Models. Every tool is our handler, so policy runs before each write. | **Spring AI** or **LangChain4j** for one abstraction over many providers | Spring AI 2.1 was evaluated for the GitHub provider and worked against a fake server, but it needs victools 5.x for JSON schemas while the Anthropic and OpenAI SDKs need 4.x in the same packages; with it, Claude's structured outputs failed at run time. Two vendor SDKs behind our own `LlmGateway` interface was the smaller, safer choice. A guard test now builds every Claude schema so a conflict like this fails the build. |
| Model providers | `ModelRouter`: a model per agent role (`anthropic:` Claude, `github:` GitHub Models), defaults in configuration, a per-run choice from the CLI or web console, and an allowlist of providers in policy | A model gateway (e.g. LiteLLM, Azure AI Foundry) in front of all vendors | Central keys, quotas and cost reporting move to the gateway; the per-role choice, the allowlist and the provenance in the audit log stay. |
| Sandbox for running model-written code | The run's staging workspace and a local Maven process | A disposable container per run, or a hosted agent sandbox (Anthropic Managed Agents, Bedrock Agents, Azure AI Foundry Agent Service) | Isolation improves. With a hosted sandbox, policy moves from checking proposed writes to checking the resulting change, so the write-time guardrails become a post-change review. |
| Tracing, cost and evaluation | Hash-chained `audit.jsonl`, `metrics.json`, model and prompt hashes per output | **OpenTelemetry** traces into the existing stack, plus Langfuse or LangSmith for model calls, prompt versions and evaluation sets | Per-call traces, cost dashboards and regression evaluations of prompt changes. The tamper-evident audit stays as the compliance record, anchored externally (WORM storage). |
| Policy and security scanning | Regex rules in `PolicyEngine`, the security-review stage | Semgrep (SAST), dependency and licence scanning, secret scanning in CI | Detection gets deeper. The gate that consumes the findings, and the rule that a blocking finding reopens implementation, stay. |
| Approvals | Web console, console prompt, CLI inbox, REST endpoint | Behind SSO, plus the team's existing tools: pull-request reviews, ServiceNow or Jira change approvals, Slack actions | Only the channel changes; decisions stay attributed and audited. |

**What stays custom whichever platform is used:** the governance layer. That means the gates that judge agent output
with the real build and tests, the write-time guardrails, attributed human approvals, re-planning on
upstream change with staleness detection, and an audit trail that links every artifact to its inputs, its
model and its prompts. Frameworks provide loops, state and hosting; they do not decide what an agent may
change, what counts as done, or who must sign off.

## 5. Assumptions

* Agents propose and humans approve: no change reaches the target without a recorded human decision.
* The orchestrator runs locally or in CI with Maven and a JDK on the path. Its REST API binds to
  `127.0.0.1` and has no authentication (put it behind SSO before sharing).
* Scenario files are trusted configuration (reviewed like code). Requirement text and model output are not.
* The production service runs as several instances behind a load balancer, with PostgreSQL and Redis
  provided by the platform. The lightweight replay build is single-instance only.
* The orchestrator's verify stage can reach a Docker daemon (Testcontainers): locally, or in the
  container through the opt-in socket mount.

## 6. Limitations

* **Two live end-to-end runs, on one model.** The greenfield and brownfield-with-clarification runs went
  from request to merged, deployed release on Claude Opus 5.5 (see "What the end-to-end live runs
  showed"). The README's ambiguous request has run live only up to its clarification; other models (GitHub
  Models, a local Ollama model) are tested against fake servers, not on a full build.
* **No branch protection.** GitHub enforces required checks and reviews only on paid plans for private
  repositories, so nothing technically stops a merge while CI is red. In a company, a ruleset requires
  the CI checks and a reviewer other than the author.
* **One run per repository at a time.** A second run's release is refused if the first one's PR was merged
  meanwhile (the code on `main` changed under it); it has to start again from the new `main`.
* **The recorded scenarios were written by hand.** Their outputs, including the flawed attempts, are
  mine, not an agent's; they demonstrate the governance paths reproducibly. Only live runs show the
  agents' own work.
* **The workflow's shape is a template, not planned by an agent.** Agents decide the requirements, design
  and the implementation tasks; the stages around them (gates, checkpoints, verification) are fixed by
  design, as governance a platform team owns.
* **Whole-file writes.** The implementer's `write_file` replaces a whole file. That is reliable at this
  size; a large codebase would want an edit tool for targeted changes.
* **Re-planning keeps earlier work.** When a revised plan replaces task stages, code the earlier tasks
  already wrote stays in the workspace; the new tasks build on it, and integration and verify judge the
  result.
* **Container builds run offline** from a pre-fetched Maven repository holding every allowlisted
  dependency (`docker/warmup/pom.xml`); a dependency a human approves beyond the allowlist needs
  `ORCHESTRATOR_MAVEN_OFFLINE=false`.
* **Testcontainers in the orchestrator container needs the Docker socket** (`docker-compose.testcontainers.yml`),
  which is root-equivalent on the host. Acceptable on a laptop or a dedicated CI runner; a shared runner
  should use a remote Docker host or Testcontainers Cloud instead.
* **Heuristic analysis.** Impact analysis is a lexical class-dependency graph (no type resolution); the
  ambiguity detector is a lexicon; policy rules are regex-based, and the security review recognises API
  protection by the two patterns the conventions prescribe, not by analysing the security configuration.
* **Not distributed.** One coordinator per run, local filesystem state; no queue, leases or multi-node
  failover. Concurrent runs on the same repository are protected only at release time.
* **No NFR performance testing.** NFR-4 (p99 < 50 ms) is stated and argued, not load-tested.
* **Tested on Windows 11** with JDK 26 and Maven 3.9 (code targets Java 21), and in Linux containers
  (Docker 29.4, Temurin 21) via `docker compose`.
