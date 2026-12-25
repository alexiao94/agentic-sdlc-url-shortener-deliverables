# Reviewer's guide

Where each part of the assignment is met, and the shortest route through the evidence.

## In 10 minutes

1. **What it is** (1 min): the top of the [README](../README.md): a request in plain language becomes a
   governed run of agents, people approve each high-impact step, and the result is a pull request on the
   service's own repository.
2. **What it produced** (2 min): the service, [alexiao94/shortener-service](https://github.com/alexiao94/shortener-service),
   built (0.1.0) and changed by the orchestrator through eight live runs up to 0.4.4: a web interface,
   self-service registration, sign-in with e-mail and password, three bug fixes and a refactor. Its history shows
   the agents' releases, each a merged pull request.
3. **What a release looks like** (2 min): [pull request #2](https://github.com/alexiao94/agentic-sdlc-url-shortener/pull/2),
   opened by the orchestrator when the release was approved: requirements, design decisions, readiness
   checks, risks and rollback in the description; CI on it; merged by a person, which completed the run.
4. **How the run went** (3 min): [the live run's report](sample-runs/live-web-interface-REPORT.md):
   the clarification questions, the spec, design decisions with rejected alternatives, the plan, every
   stage with its attempts, the audit trail and lineage. For a run where the checks were green but the
   fix could not work, and a person decided instead: [the CI fix's report](sample-runs/live-ci-latency-fix-REPORT.md)
   and its story in [SCENARIOS.md](SCENARIOS.md#after-the-three-scenarios-bug-fixes-and-enhancements).
   Then the reliability metrics and what the live runs exposed, defects in the orchestrator included:
   [engineering summary, section 3](ENGINEERING_SUMMARY.md#what-the-end-to-end-live-runs-showed).
5. **Run it yourself, free** (2 min, no API key): `mvn -f orchestrator/pom.xml verify` (153 tests), then
   `java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar demo --offline --target=build/replay/shortener-service`
   replays the three scenarios with injected faults in about a minute; `java -jar ... serve` opens the
   console at http://localhost:8090 to browse them.

## The assignment's scope, case by case

Each kind of work the assignment names, and the runs that did it. The live runs are in
[SCENARIOS.md](SCENARIOS.md#live-runs); the replays are recorded and run offline.

| Scope | Live runs | Replay |
|---|---|---|
| Greenfield | `59d4`: the service from nothing (0.1.0) | Greenfield |
| Brownfield: enhancement | `21bb`: web interface (0.2.0); `8302`: self-service registration (0.3.0); `4725`: sign-in with e-mail and password (0.4.0) | Brownfield (link expiry) |
| Brownfield: refactor | `e73c`: shared hasher, `WebPages` split, no change in behaviour (0.4.4) | - |
| Brownfield: bug fix | `c6c9`: home page and a logged password (0.3.1); `9ad2`: a failing CI latency test (0.4.2); `8a85`: `/` and `/app` redirects (0.4.3) | Brownfield (disabled links still redirecting) |
| Test improvements | `e73c`: characterisation tests (52 byte-exact page snapshots, literal hashes, a Redis key test) before any change; `9ad2`: a load test that could not pass in CI moved to an opt-in profile, with CI-safe checks in its place | - |
| Documentation | Every release: the docs stage regenerates `docs/API.md` and `docs/CHANGELOG.md` from the spec and code; `9ad2`: a README runbook for the opt-in load test. No run was a documentation-only request | Every replay's docs stage |
| Well-defined requirement | `c6c9`, `8a85`, `e73c`: precise requests, specified without questions | Brownfield |
| Ambiguous requirement | `8302`: "remove temporary the need for a key" (2 rounds rejected, 1 amended); `21bb`: three questions about who uses the service; `4725`: a question about existing accounts | Ambiguous |

## The assignment, requirement by requirement

| Requirement | Where it is met | Evidence |
|---|---|---|
| **1. Requirement understanding**: intent, ambiguity, a clear problem | Requirements analyst ([prompt](../orchestrator/src/main/resources/prompts/requirements-analyst.md)): testable acceptance criteria, quantified NFRs, assumptions, out of scope. Ambiguity it cannot settle becomes questions; the `no_open_questions` gate inserts a clarification stage. Every user-facing surface is decided with a reason (`surfaces_declared`) | Live: the web-interface run asked three questions before designing. Replay: the ambiguous scenario |
| **2. Task decomposition** with dependencies and sequencing | Planner agent; `plan_valid` gate (unique ids, known acyclic dependencies, every requirement delivered); an approved plan becomes task stages in the graph | Live plans of 9 and 7 tasks, some run in parallel ([report](sample-runs/live-web-interface-REPORT.md)) |
| **3. Codebase reasoning** (brownfield) | Impact analysis on the real code (class dependency graph, affected APIs and data, regression tests) before design; the design states what changes and what stays compatible | The brownfield reports' impact sections |
| **4. Workflow orchestration**: dependency graph with entry/exit gates | `WorkflowGraph` (validated DAG), `GateEvaluator`; the workflow is data: [build.yaml](../orchestrator/src/main/resources/workflows/build.yaml) | [Architecture, sections 1-2](ARCHITECTURE.md) |
| Sequential and parallel paths with synchronisation | Stages start when all upstream stages succeeded; independent stages run in parallel; colliding parallel changes are detected and redone alone | Live: three tasks in parallel, a detected conflict redone on the current code |
| Cross-stage context and decision lineage | `ContextStore`: every artifact versioned with the hashes of the inputs it was derived from; decisions recorded with rejected alternatives; a re-run is triggered only by inputs that changed | `context.json`, `graph.mmd` per run; "Lineage" in each report |
| Human approval checkpoints for high-impact actions | Spec, design, plan, policy-flagged changes (migrations, dependencies, size), release; the final one is merging the pull request on GitHub | Approvals in every report; PR #2 |
| Bounded retries, fallback, rollback, safe stop | Per-stage attempts with backoff, recovery cycles, replay fallback (refused when it would not match live upstream work), workspace snapshot before every change and rollback on failure, kill switch, budgets, safe stop on provider outages | Engine tests; the live greenfield run (4 rollbacks, 4 safe stops, all recovered) |
| Policy guardrails: security, compliance, change control | `PolicyEngine` checks every write before it happens (write scope, released migrations, secrets, personal data, dependency allowlist, browser-code rules) and the whole tree in the security review | [Architecture: governance](ARCHITECTURE.md); `GovernanceTest` |
| Audit-grade observability and traceability | Hash-chained `audit.jsonl` (`verify` detects tampering); every output linked to its model, prompt-file hashes and inputs; requirement-to-test traceability gate; live activity feed per agent | `verify <runId>`; each report's audit section |
| Reliability metrics: success rate, retry/rollback frequency, MTTR, end-to-end latency | Derived from the audit log per run (`metrics.json`) and across runs (`metrics`) | [Metrics table](ENGINEERING_SUMMARY.md#reliability-metrics) |
| Dynamic re-planning when upstream outputs change | Clarification inserted on a failing gate; downstream failures reopen upstream stages with feedback; amendments reopen a chosen stage; content-hash staleness re-runs only affected stages; the plan expands into stages | Replay brownfield (amendment), greenfield (reopen); live runs |
| **5. Engineering output** | Production stack per [conventions](../scenarios/conventions.md): PostgreSQL, Redis, Spring Security, Flyway, Actuator, OpenAPI; integration tests on real databases (Testcontainers); generated API, configuration and changelog docs | The service repository: 614 tests at 0.4.4, CI green on every release |
| **6. Validation and risk control** | Gates on real builds and tests, two policy layers, CI on the PR; risks, trade-offs and failure scenarios | [Engineering summary, section 4](ENGINEERING_SUMMARY.md) |
| **7. Controlled autonomy** | Agents propose, the coordinator applies after policy; write scopes per role; agents never see or change CI and deploy (`.github/`); people approve and merge | [Architecture: controlled autonomy](ARCHITECTURE.md) |
| **8. Final engineering summary** | Plan and rationale, artifacts, testing, risks and trade-offs, build vs buy, assumptions, limitations | [ENGINEERING_SUMMARY.md](ENGINEERING_SUMMARY.md) |

## Deliverables

| Deliverable | Where |
|---|---|
| Working prototype, runnable end to end | `orchestrator/`; [setup in the README](../README.md#setup-jdk-21-maven-39-docker-running) |
| Architecture overview | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Three scenarios: greenfield, brownfield, ambiguous | [SCENARIOS.md](SCENARIOS.md): live runs and recorded replays, each with decomposition, orchestration and validation |
| Setup instructions | [README](../README.md) |
| Testing approach, limitations, trade-offs | [ENGINEERING_SUMMARY.md](ENGINEERING_SUMMARY.md), sections 3, 4 and 6 |
