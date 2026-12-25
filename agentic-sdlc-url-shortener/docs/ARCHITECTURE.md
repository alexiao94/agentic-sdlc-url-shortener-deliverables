# Architecture

Two deliverables share one repository:

* **`orchestrator/`**: the agentic SDLC system (the focus of the assignment). Its entry point is a request
  in plain language: `build "<request>"`.
* **`shortener-service/`**: the product it builds, a URL shortener, created by a run.

**From request to reviewed service.** `build` fills the governed workflow template
(`resources/workflows/build.yaml`) with the request and records it as the run's `scenario.yaml`. The
template fixes the *process*: stages, gates, checkpoints, recovery and autonomy limits, owned by the
platform team and reviewed like code. The *work* is decided by agents: the requirements agent writes the
spec, the architect the design, and the planner the implementation tasks, which the coordinator adds to
the graph at run time once a human approves the plan.

```mermaid
flowchart LR
  REQ{{requirements<br/>analyst agent}} --> IMP[impact] --> DES{{design<br/>architect agent}}
  IMP --> TP[test plan]
  DES --> PLAN{{plan<br/>planner agent}}
  TP --> PLAN
  PLAN -. "approved plan expands into" .-> T1[task T1] --> T2[task T2]
  PLAN -.-> T3[task T3]
  T2 --> INT[implement<br/>integration]
  T3 --> INT
  INT --> V[verify] --> REL{{release}}
  INT --> S[security] --> REL
  INT --> D[docs] --> REL
  V -. reopen on failure .-> INT
  S -. reopen on failure .-> INT
```

Hexagons are human checkpoints. Task and integration stages run the tool-using implementer agent.

## 1. Orchestrator components

```mermaid
flowchart TB
  subgraph Humans
    PO[Product owner] ---|answers, sign-off| GW
    TL[Tech lead / DBA / release mgr] ---|approve, reject, amend| GW
    OPS[Operator] ---|kill switch, resume| CLI
  end
  CLI[CLI / REST API] --> SVC[OrchestratorService]
  SVC --> RE[RunExecution<br/>single-threaded coordinator]
  RE -->|schedule ready stages| POOL[[Worker pool<br/>agents run in parallel]]
  POOL -->|AgentResult: artifacts + proposed ChangeSet| RE
  RE --> G[WorkflowGraph<br/>validated DAG, dynamic re-plan]
  RE --> GATES[GateEvaluator<br/>entry/exit gates]
  RE --> POL[PolicyEngine<br/>change control, security, compliance]
  RE --> GW[ApprovalGateway<br/>scripted, interactive, inbox]
  RE --> WS[Workspace<br/>staging copy, snapshots, rollback]
  RE --> CTX[ContextStore<br/>versioned artifacts + lineage]
  RE --> AUD[AuditLog<br/>hash-chained JSONL]
  RE --> ST[(state.json<br/>durable run state)]
  AUD --> MET[MetricsCalculator]
  RE -->|after release approval only| TGT[(Pull request on GitHub<br/>or the target folder)]
```

| Component | Responsibility |
|---|---|
| `WorkflowGraph` | Explicit DAG from the scenario file. Validates on every change (no cycles, no dangling edges, recovery edges only point upstream). Supports insertion of stages and edges at run time. |
| `RunExecution` | The coordinator. Owns all state on **one thread**; agents run on a worker pool and only return results. Every transition is persisted and audited before the next. |
| Agents (`agents/`) | The base contract sits at the top: `Agent` (`AgentResult execute(AgentContext)`), `AgentContext`, `AgentResult`, `AgentUnavailableException` and `Promoting`. Concrete agents live one level down. `agents/deterministic/` holds the requirements analyst, clarifier, ambiguity detector, impact analyzer, architect, test planner, replay implementer, test engineer, security reviewer, tech writer and release manager. `agents/llm/` holds the Claude-backed analyst, architect, planner and tool-using implementer, the implementer's policy-checked workspace tools, the prompt library (Markdown prompts in `resources/prompts/`) and `ModelRouter`. The provider gateways sit in one subpackage per brand: `agents/llm/anthropic/` (the Claude API, and a Claude subscription through Claude Code) and `agents/llm/openai/` (GitHub Models and Ollama, which share OpenAI's API). |
| `GateEvaluator` | Named, deterministic entry/exit predicates (`spec_complete`, `no_open_questions`, `design_covers_spec`, `build_compiles`, `tests_passed`, `acceptance_verified`, `no_blocking_findings`, `release_ready`, `artifact:<key>`). |
| `PolicyEngine` | Write-time guardrails on every ChangeSet, plus the full-tree scan used by the security review stage. |
| `ApprovalGateway` | Human checkpoints. Writes what is being approved to `approvals/<stage>.request.json`; takes decisions from the scenario (scripted), the console, or the inbox (CLI `approve` / `POST /runs/{id}/approvals/{stage}`). |
| `Workspace` | Staging copy of the codebase. Snapshot before each change, restore on failure. The real target is touched only by promotion. |
| `ContextStore` | Cross-stage context. Every artifact version is kept with its producer, attempt and the hashes of the inputs it was derived from. |
| `AuditLog` | Append-only JSON Lines, each event chained to the previous by SHA-256; `verify` detects any edit, deletion or reorder. |
| `MetricsCalculator` | Reliability metrics derived from the audit log only. |
| `ReportWriter` | Writes `REPORT.md` (the reviewable engineering outcome), `changes.patch` and `metrics.json`. |

## 2. Orchestration model

### Stage lifecycle

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> RUNNING: all transitive upstream SUCCEEDED,<br/>entry gates pass, budget left
  RUNNING --> PENDING: attempt failed (retry with backoff,<br/>feedback to agent) or fallback agent
  RUNNING --> AWAITING_APPROVAL: policy, risk or stage requires a human
  RUNNING --> SUCCEEDED: guardrails, exit gates pass
  AWAITING_APPROVAL --> SUCCEEDED: APPROVE (commit; promote if release)
  AWAITING_APPROVAL --> PENDING: REJECT (rollback, comment as feedback)<br/>or AMEND (re-plan)
  SUCCEEDED --> PENDING: re-plan (stale inputs, reopened by downstream failure)
  RUNNING --> FAILED: attempts, fallback and recovery cycles exhausted
  PENDING --> SKIPPED: an upstream stage FAILED
```

### What happens when an agent returns

1. **Policy guardrails** on the proposed ChangeSet: `CRITICAL` safe-stops the run, `BLOCK` fails the attempt
   (retried with the finding as feedback), `APPROVAL` forces a human checkpoint.
2. **Apply** to the workspace after a snapshot, so the change is reversible.
3. **Publish artifacts** to the context store with lineage: the hashes of every upstream artifact consumed.
4. **Exit gates.** On failure, roll back the snapshot, then either retry, or follow the stage's
   `onFailure` (reopen an upstream stage, or insert a stage).
5. **Human checkpoint** if the stage requires sign-off, its risk is HIGH, or a policy finding asks for one.
   The run keeps executing other branches and pauses durably only when nothing else can run.
6. **Commit**: mark SUCCEEDED, measure recovery time if it had failed, and re-plan stale downstream stages.
   For the release stage, promote to the target first.

### Sequential and parallel paths, synchronisation

Stages run as soon as their **whole upstream chain** has succeeded, up to `orchestrator.parallelism`
concurrent agents. In the scenarios, `design` and `test-plan` run in parallel. `verify`, `security` and
`docs` run in parallel after `implement`, and `release` is the barrier that waits for all three.
Agents receive an immutable snapshot of the workspace taken when their stage starts, so parallel stages
never see a half-applied change or a rollback in progress.

### Non-linear execution and dynamic re-planning

| Mechanism | Trigger | Effect |
|---|---|---|
| **Reopen** | A downstream stage's exit gate fails and it declares `onFailure.reopen` (security finding, failing tests) | The workspace rolls back to before the upstream stage. The upstream stage re-runs with the failure as feedback; everything downstream is invalidated and in-flight work cancelled. Bounded by `maxCycles`. |
| **Insert** | A gate fails and the stage declares `onFailure.insertBefore` (open clarification questions) | A new stage and edge are added to the live graph, validated and persisted, so a resumed run rebuilds the same graph. |
| **Expand** | An approved `plan` is committed | One stage per task is added in front of `implement`, wired by the tasks' dependencies; task stages inherit the integration stage's agent, gates and limits, and pause only for policy-flagged changes. A revised plan (e.g. after an amendment reopens it) replaces the earlier task stages. Persisted like an insertion. |
| **Amend** | A reviewer amends an *upstream* input at any checkpoint (`AMEND` with `reopen`) | The amended stage re-runs with the amendment as a first-class requirement. Every stage that consumed the old output is detected as stale by hash and re-runs. Stages whose inputs did not change do not. |
| **Stale detection** | An upstream stage re-succeeds with a different output hash | Succeeded stages that consumed the old hash return to PENDING; running ones are cancelled. |

### Reliability controls

| Control | Implementation |
|---|---|
| Bounded retries | `maxAttempts` per stage per cycle, exponential backoff (`retryBackoffMillis`), failure reason fed back to the agent |
| Fallback | `fallbackAgent` takes over when the primary exhausts its attempts (e.g. Claude analyst to recorded analyst), unless an upstream stage ran live: a recorded output would not match the live spec, so the stage stops for a human instead (`fallback.refused`) |
| Model refusals | A refusal (after any server-side fallback model) raises `ModelRefusedException` with the reported category and tokens billed; it is not retried with the same prompt |
| Rollback | Snapshot before every workspace change; restored on gate failure, rejection, amendment, reopen or superseded approval |
| Timeouts | Per-attempt `timeoutSeconds`; hung agents are cancelled, and a cancelled Maven build has its process tree killed |
| Safe stop | Kill switch (`stop` / `runs/<id>/STOP`), stage-execution budget, wall-clock budget, critical policy finding, refused promotion, or any coordinator error. No new work starts, in-flight work is cancelled and not committed, state is persisted, and the run is resumable. |
| Durability | `state.json` and `context.json` are written atomically after every transition; a crashed run resumes and re-runs any stage that was mid-flight |
| Promotion concurrency | The target must still hash to the baseline the run started from; otherwise promotion is refused, so nobody's work is overwritten |

### Governance and policy guardrails

| Rule | Severity | What it enforces |
|---|---|---|
| CC-001 | BLOCK / CRITICAL | Per-agent write scopes (implementer: `pom.xml`, `src/**`; tech writer: `docs/**`); path traversal is critical |
| CC-002 | BLOCK / APPROVAL | Released migrations are immutable; a new migration needs DBA approval |
| CC-003 | APPROVAL | Build or dependency changes |
| CC-004 | APPROVAL | Change-size limit (`maxChangedLines`) |
| CC-005 | BLOCK / APPROVAL | Agents may not disable tests; removing or deleting tests needs approval |
| TST-001 | BLOCK | A test may not read `docs/`: the tech writer generates it after the tests run, so such a test fails or passes by timing, and sending the work back cannot fix it |
| CC-006 | APPROVAL | A dependency a new or changed build file adds that is not on the organisation allowlist (`orchestrator.policy.allowed-dependencies`) |
| SEC-001 | CRITICAL | Hard-coded credentials or private keys (safe stop) |
| SEC-002..005 | BLOCK / WARN | SQL built by concatenation, predictable randomness, process execution or deserialization, permanent redirects (review stage) |
| SEC-010..012 | BLOCK / APPROVAL | Unvalidated request bodies; a management API (`/api/**`) that does not require authentication, through an interceptor or a Spring Security filter chain; any dependency off the allowlist (review stage) |
| CMP-001 | BLOCK | Schema columns storing personal data (IP, user agent, e-mail, phone, full referrer) |
| CMP-002 | BLOCK | Client IP written to logs |

Two layers: **write-time guardrails** (CC, SEC-001, CMP) run on every ChangeSet before anything touches the
workspace. The **security-review stage** scans the whole tree (pre-existing code too), and a blocking finding
there reopens implementation.

### Controlled autonomy: who may do what

| Actor | May | May not |
|---|---|---|
| Agents | Read the workspace snapshot and context; return artifacts, decisions and a proposed ChangeSet | Write files, run arbitrary commands, approve, change the plan, touch the target |
| Coordinator | Apply policy-cleared changes to the staging workspace; retry, roll back, re-plan within declared bounds | Exceed budgets or recovery cycles; promote without approval |
| Humans | Answer clarifications; approve, reject or amend at checkpoints; stop and resume runs | Approve anonymously (every decision is attributed and audited) |

### Context, lineage and observability

* `context.json`: every artifact version with producer, attempt and inputs, e.g. `design v2 (architect)
  derived from spec@aa69…, impact@5466…`. Human decisions are artifacts too (`approval.<stage>`).
  The report's lineage table shows which exact spec, design and workspace each output was built from.
* `audit.jsonl`: about 80-400 events per run (stage start and output, artifact publication, gates, policy
  findings, decisions with rejected alternatives, approvals, re-plans, rollbacks, model changes,
  promotion), hash-chained. Several writers can share it (the coordinator, and a person stopping or
  recovering the run from the console or a terminal): each append takes the chain's end from the file
  under a lock, so the chain cannot fork.
* Metrics (`metrics.json`, `metrics` command): success rate, retries, fallbacks, rollbacks, policy blocks,
  re-plans, approvals, safe stops, MTTR (first failure to recovery per incident), end-to-end and active
  latency, and human wait time (the time during which at least one checkpoint waited).
* `activity/` and `transcripts/`: per stage execution, what the agent did step by step (files read and
  written, searches, test runs, reasoning summaries where the provider returns them) and everything it
  exchanged with its model (prompt, brief, tool calls and results, replies, tokens).

### The console: oversight in one place

The web console (`serve`, `static/console.js` on the oversight API in `web/`) is where people oversee
runs. Everything it shows comes from the run's own records; it holds no state of its own.

| View | What it shows | From |
|---|---|---|
| Progress | The run's dependency graph, live: rows by dependency depth (side by side may run in parallel), task stages added by re-planning, checkpoints, and the reopen-on-failure loops; hover a stage for everything upstream and downstream | `GET /runs/{id}/graph`, rebuilt from the saved state the way the engine does |
| Checkpoint | What is up for review (spec, design, plan, change, readiness, clarification questions), with Approve, Reject or Amend; an amendment names the stage that re-runs | `approvals/<stage>.request.json` |
| Agents at work | Each running stage's steps as they happen, its model, and its full transcript | `activity/`, `transcripts/` |
| Ask about this run | A chat, open at all times: a model answers from where the run stands, any waiting checkpoint, the conversation, and, through read-only tools, the artifacts, the full event history and the code. It cannot change anything; the run never reads the chat | `GET/POST /runs/{id}/questions`, kept in `questions/` |
| Models | The model per agent role and how it is paid for; Change models applies to stages started afterwards, recorded in the audit log | `GET/PUT /runs/{id}/models` |
| Activity, usage, files, report | The audit events, tokens and estimated cost per stage, the staging workspace, the generated report | `audit.jsonl`, provenance, `workspace/`, `REPORT.md` |

## 3. Agents: live and offline

Every agent implements one interface. Two kinds of work are split deliberately:

* **Creative work goes to a model**: requirements, design, task planning and implementation, via
  `requirements-analyst-llm`, `architect-llm`, `planner-llm` and `implementer-llm` (`agents/llm/`).
* **Judgement on that work is always computed**, never delegated to a model:
  * impact analysis parses the real code;
  * the test engineer runs the real Maven build;
  * the security reviewer scans the real tree;
  * docs are generated from the source;
  * the release checklist evaluates evidence.

How a live agent works:

1. `PromptLibrary` builds the system prompt from Markdown files: the agent's role prompt
   (`orchestrator/src/main/resources/prompts/<role>.md`, loaded and checked at startup) and, for the
   architect, planner and implementer, the product conventions the run names (`scenarios/conventions.md`:
   stack, allowed dependencies, security, testing). The requirements analyst does not get them: it
   decides *what* to build, not how.
2. **Analyst, architect, planner:** one request each through `ClaudeGateway`, with the reply constrained
   to a JSON schema derived from a Java record (`Schemas`), streamed, with server-side refusal fallback.
3. **Implementer: an agent loop with tools** (the Anthropic Java SDK's tool runner). It works on a private
   copy of the stage's workspace snapshot with `list_files`, `read_file`, `search`, `write_file`,
   `delete_file`, `run_tests` (Maven, real Testcontainers) and `finish`. Tools run in the orchestrator's
   process, so **every `write_file` and `delete_file` passes `PolicyEngine` before anything is written**:
   a blocked write is refused with its rule and reason, and the agent must change approach. It iterates
   until the tests pass, within a turn budget. In a task stage it implements one plan task; in the
   integration stage it runs the whole suite, fixes what verify or security reported, and must `finish`
   with a requirement-to-test map that the verify stage then checks against real results.
4. When the loop ends, the difference between the copy and the snapshot becomes a ChangeSet that the
   coordinator checks against policy again, applies with a snapshot, compiles and puts through the gates.
5. The audit log's `stage.output` event records the model that answered, tokens and turns, and the
   SHA-256 of every prompt file, so each artifact can be traced to the exact instructions behind it.

**Which model.** `ModelRouter` gives each role its model, written `provider:model`: Claude (`anthropic:`,
through the Anthropic Java SDK), GitHub Models (`github:`, GitHub's OpenAI-compatible API through the
OpenAI Java SDK), a local Ollama (`ollama:`), or, for personal use, Claude through a Claude subscription
(`claude-code:`, the Claude Code program in print mode with its built-in tools off; the tool loop's
handlers reach it through `McpToolBridge`, a loopback MCP server that lives for one loop). Defaults per
role come from `orchestrator.models`; a run can choose per role from the
CLI (`--model`) or the web console, and its choice is recorded in the run's state and audit log. Only
providers on `orchestrator.policy.allowed-providers` are used. Every gateway implements the same
`LlmGateway` contract (structured replies, an in-process tool loop with our handlers, refusals recorded
and not retried, truncation fails the attempt), so the gates, policy and approvals do not depend on the
vendor, and provenance records the provider, the model requested and the model that answered.

`build` runs are always live. Scenario runs (`run`, `demo`) are live by default with the replay agent as
fallback; `--offline` uses replay agents only. Missing credentials raise `AgentUnavailableException`, so
the coordinator skips the retries; no request containing the codebase is sent.

Replay agents read the scenario's **replay fixtures**: recorded, reviewed agent outputs. They serve
three purposes:

* anyone can run the prototype without an API key;
* governance can be demonstrated on demand: a fixture can script a deliberately flawed first attempt
  (`faultInjection: true`), so the recovery paths always trigger;
* the engine and scenario tests run deterministically and for free.

`--offline` runs replay agents only. A `build` request has no replay fixtures, so only the live
agents can complete it.

## 4. The product: shortener-service

The agents build the service from a `build` request (or the greenfield scenario's requirement) and
[scenarios/conventions.md](../scenarios/conventions.md). The architect stage chooses the classes, and a
human approves that design; the requirement and conventions fix the shape below. The generated
`shortener-service/docs/API.md` and the OpenAPI document (`/v3/api-docs`) are the contract of a given build.

```mermaid
flowchart LR
  LB[Load balancer] --> Instance
  subgraph Instance [N stateless Spring Boot instances]
    SEC{{Spring Security<br/>hashed, owned API keys}} --> API[Management API /api/v1]
    RED[Redirect GET /code]
    API --> SVC[Link service<br/>validation, block list]
    RED --> SVC
    RED -->|publish, never waits| PUB[Click publisher]
    CON[Click consumer<br/>batch, idempotent]
    ACT[Actuator<br/>probes, Prometheus]
  end
  SVC --> R[(Redis<br/>redirect cache, rate limits)]
  PUB --> S[(Redis Stream<br/>click events, AOF)]
  S --> CON
  SVC --> PG[(PostgreSQL 17<br/>Flyway migrations)]
  CON --> PG
```

| Concern | How the conventions require it to be built |
|---|---|
| Scale out | No correctness depends on one process: cache, rate limits and click events live in Redis; links, keys and analytics in PostgreSQL |
| Redirect path | Redis cache, then PostgreSQL; `302` + `no-store`; a Redis failure falls back to PostgreSQL and never fails the redirect |
| Durable analytics | Clicks go to a capped Redis Stream (append-only file on), consumed in batches into PostgreSQL with idempotent inserts: at-least-once, survives instance restarts |
| Rate limiting | One atomic Lua script per decision, shared by all instances; fails open, counted in a metric |
| Security | API keys stored as SHA-256 hashes, each with an owner and a role; another owner's link is a `404`; operator-only endpoints and metrics; first operator key from configuration |
| Configuration | Typed properties, standard `spring.datasource.*` / `spring.data.redis.*`; refuses to start without secrets; graceful shutdown |
| Operability | Liveness and readiness probes (database and Redis), Prometheus metrics for redirects, cache, rate limiting and the click pipeline, JSON (ECS) logs |
| Privacy | Visitors counted by HMAC(secret, IP, user agent, day); only the referrer host stored |
| Tests | Integration tests against real PostgreSQL and Redis (Testcontainers 2), unit tests for pure logic, one or more tests per requirement |

### The lightweight replay version

The recorded replay fixtures build a smaller service: embedded H2, an in-process LRU cache and token-bucket
rate limiter, an in-memory click queue and an API-key interceptor. It runs as a single instance and loses
queued clicks on restart. It exists so the workflow and its governance can be run and tested without an
API key, and it is labelled as such everywhere it appears (`demo --offline`, `docker compose --profile lite`).

## 5. Release and the path to production

The orchestrator governs everything up to a reviewed, evidenced change; from there the change goes through
the same path as any developer's.

```mermaid
flowchart LR
  REL[release stage<br/>readiness checks] -->|you approve| PR[branch agent/&lt;run&gt;<br/>pull request]
  PR --> CI[CI: service tests on PostgreSQL + Redis,<br/>orchestrator tests, image build, secret scan]
  CI -->|reviewer merges| MAIN[main]
  MAIN --> DEP[deploy workflow:<br/>image to GHCR, labelled version + commit]
  DEP --> RUN[running service<br/>Deployed panel in the console]
  PR -.->|closed| STOP[run stops: not released]
```

* **Each service has its own repository.** The orchestrator is the platform; the services it builds are
  products in their own GitHub repositories, with their own CI, deploy, reviews and history
  (`alexiao94/shortener-service`). `Repositories` keeps the orchestrator's clone of each in `repos/`, reset
  to `origin/main` before every run, so a run always starts from what was merged. A request naming a
  repository that does not exist yet starts from the platform template (`repo-template/`: CI and deploy
  workflows, Dockerfile, secret-scan rules); `.github/` is platform-owned and never in an agent's workspace.
* **Release stage.** Approving it runs `PullRequestPromoter`. For a new service it first creates the
  repository, private, with the template as the first commit on `main`: nothing is created on GitHub before a
  person approves a release. Then, in a temporary git worktree from `origin/main`, it checks that `main` is
  still the code the run started from, applies the workspace, commits, pushes `agent/<run-id>` and opens a PR
  whose description carries the requirements, design decisions, readiness checks, risks and rollback plan.
* **Merge checkpoint.** The `merge` stage waits like any approval, but the console cannot decide it: the
  `PullRequestWatcher` polls GitHub and records *merged* as an approval by the GitHub user who merged, and
  *closed* as a rejection. The audit log therefore names the person who actually shipped it.
* **CI** (the service repository's `ci.yml`, from the template) re-runs the service's whole test suite
  independently of the sandbox, plus the image build and a gitleaks scan. The orchestrator's own CI runs
  its tests and the same secret scan.
* **Deploy** (the service repository's `deploy.yml`) publishes the image for every merge to `main`, with
  OCI labels for version and commit; rollback is running the previous tag or reverting the merge.

What a company would add on top, and why it is not in the prototype:

| Gap | Production practice | Here |
|---|---|---|
| Identity | SSO in front of the console; approvers are authenticated users with roles | Localhost only; the approver is a typed name, except at merge, where GitHub is the identity |
| Enforcement | Branch protection / rulesets: required CI checks and a reviewer other than the author | Configurable on paid plans; on a free private repository GitHub does not enforce them |
| Durable execution | A workflow engine (Temporal, Step Functions) with workers that survive restarts | One process; state is persisted after every transition and runs resume, but nothing restarts them automatically |
| Agent isolation | Each run in its own container or VM with restricted network | Agents run in-process; every write is policy-checked, but the test commands run on the host |
| Environments | Staging then production, progressive rollout, automatic rollback on SLO breach | The registry is the end of the pipeline; the local stack plays staging |
| Observability | OpenTelemetry traces across agents, LLM observability, cost budgets with alerts | Audit log, activity feed, token and cost estimates per run |

## 6. Key decisions

| Decision | Chosen | Main alternative and why not |
|---|---|---|
| Coordination model | Single-threaded coordinator, parallel stateless agents | Agents mutating shared state: races between rollback, apply and parallel reads. In development, an earlier design that let a cancelled stage's result through caused exactly such a bug. |
| Plan representation | Declarative DAG (workflow template or scenario file), validated, mutable only through re-plan operations | Hard-coded pipeline: cannot express per-scenario graphs or be reviewed as data |
| Who decomposes the work | The process is a reviewed template; the implementation tasks come from a planner agent, gated (`plan_valid`) and approved before they become stages | Fixed stages only: the agents never plan; fully agent-generated graphs: no governed shape to rely on |
| How code gets written | A tool-using agent loop per task, every write checked by policy in-process | One reply with the whole codebase: our first live run spent minutes thinking before writing, and a mid-reply refusal discarded all of it; hosted sandboxes: policy could only review after the fact |
| Change application | Agents propose, coordinator applies after policy | Agents write files: guardrails would be advisory |
| Recovery for quality failures | Reopen upstream with feedback, bounded cycles | Retry the failing stage: re-running tests cannot fix code |
| Staleness | Content hashes of consumed inputs | Re-run everything downstream: wasteful, and hides which inputs actually changed |
| Audit | Hash-chained append-only log; metrics derived from it | Mutable log tables: not tamper-evident |
| Release | A pull request behind the release approval, with optimistic concurrency against `main`; merging on GitHub is the final checkpoint, CI and the deploy workflow do the rest | Copying into the folder (kept as `directory` mode for offline use): no independent CI, no review where the team reviews, no deployable artifact |
| Product data stores | PostgreSQL (source of truth) and Redis (cache, rate limits, click stream), JdbcTemplate + Flyway | JPA (hides SQL from review); Kafka for clicks (another cluster to run for one stream); in-process state (wrong as soon as there are two instances) |
| Prompts and conventions | Markdown files, hashed into the audit trail; product rules owned by the project, role prompts by the orchestrator | Java string constants: reviewed as code, invisible to non-engineers, no record of which version produced an output |
| Dependency control | One organisation allowlist, enforced at write time (CC-006) and in the security review (SEC-012) | Rules in the prompt only: advisory, a model can ignore them |
| Redirect status | 302 + `no-store` | 301 is cached by browsers: loses analytics, and links cannot be disabled |
| Analytics privacy | HMAC(ip, user agent, day) visitor id; referrer host only | Storing IPs (personal data at rest) |
