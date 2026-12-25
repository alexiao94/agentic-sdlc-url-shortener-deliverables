# Scenarios

## The three scenarios are three requests

The system takes a request in plain language. Greenfield, brownfield and ambiguous are not different
modes, just different requests and a different starting point:

| Scenario | Request | Starts from | What it exercises |
|---|---|---|---|
| Greenfield | `build "Build a URL shortener service with core APIs, analytics and reliability features" --repository=<owner>/<new-name>` | A repository that does not exist yet (the platform template) | Full decomposition: spec, design, planner tasks expanded into the graph, task-by-task implementation, integration |
| Brownfield | `build "Disabled links keep redirecting for a while. Fix it, and let links expire by date or click count."` | The service the greenfield run built (its repository's `main`) | Impact analysis on the real code, a bug fix plus a feature, changes kept compatible with the running version (additive migrations, version bump) |
| Ambiguous | `build "Our short links feel unsafe and marketing wants better insight. Improve the shortener."` | The current service | The analyst returns clarification questions instead of guessing; a clarification stage is inserted into the graph and the run waits for your answers |

At every checkpoint (clarification answers, spec, design, plan, policy-flagged changes, release) the run
waits for a person, and each run records its workflow, audit trail, lineage and report in `runs/<runId>/`.
The release is a pull request on the service's own repository; merging it on GitHub is the last
checkpoint, and the deploy workflow publishes what was merged.

## Live runs

The service in [alexiao94/shortener-service](https://github.com/alexiao94/shortener-service) was built and
changed this way, by live agents (Claude Opus 5.5 through the API for the first two runs; Claude Sonnet 5.5
through a Claude subscription from the ambiguous run on, switched mid-run when the API credit ran out), with
a person deciding every checkpoint:

| Scenario | Run | What happened | Outcome |
|---|---|---|---|
| **Greenfield** | `build-20261222-194127-59d4`: the greenfield request above, from nothing | 13 requirements; 9 planned tasks expanded into the graph; verify and security findings reopened implementation four times, each failed attempt rolled back; the run recovered twice from outages (API credit, then a release-check bug, fixed in the orchestrator) | 0.1.0: 294/294 tests, 0 blocking findings, 92 files. Approved by a person; built before releases became pull requests, so it was copied into the target and later moved, with its history, into its own repository |
| **Brownfield, with clarification** | `build-20261223-183543-21bb`: "Make the URL shortener usable by the people it is for: work out who uses it, and add any user-facing interface they need beyond the existing API" | The request does not say who uses the service, so the analyst asked three separate questions (create links in a browser? see analytics in a browser? operator tooling?) before designing. Answers: yes, yes, no. Impact analysis on the 0.1.0 code; 7 tasks, three of them in parallel once their shared foundation was done | 0.2.0, a web interface at `/app`: 366/366 tests, 38 files. Released as pull request #2, CI green on a clean machine, merged on GitHub; the merge completed the run and the deploy workflow published the image now running |
| **Ambiguous** | `build-20261223-204709-8302`: "Remove temporary the need for a key to use the shortener" | The analyst asked instead of guessing: which operations should stop needing a key, how the "temporary" relaxation is switched on and off, and whether the web interface opens too. The reviewer rejected that framing and amended it ("keep the API key, but create a registration form"), which exposed a defect: the amendment went to the step that presents the questions, not to the analyst, so the same questions came back. Fixed in the orchestrator, after which the analyst rewrote the spec around the amendment (self-registration that issues a CLIENT key, e-mail stored only as a keyed hash, CSRF and rate limiting), and the design flagged its three departures from the spec's wording for the reviewer. 7 requirements, 6 tasks. The API credit ran out mid-run: the run paused, the agents were switched to the subscription without restarting, and it resumed. Verify then stopped it twice: the implementer had written tests that read `README.md` (which no agent could write) and `docs/CONFIGURATION.md` (generated after the tests run); fixed in the orchestrator (README in the implementer's scope, policy TST-001) | 0.3.0, self-service registration: 406/406 tests, 0 blocking findings, 32 files. Released as pull request #1 on the service repository, merged after CI; 2 clarification rounds rejected, 1 amended |

### After the three scenarios: bug fixes and enhancements

The service kept changing through the same flow, each time from a plain request on the released code:

| Kind | Run | What happened | Outcome |
|---|---|---|---|
| **Bug fix** | `build-20261224-093135-c6c9`: two issues found while running 0.3.0 (the home page opened the API docs; Spring Security logged a generated password) | 3 requirements, 3 tasks, one test per fix; no retries, no rollbacks | 0.3.1: 414/414 tests, 10 files, 21 minutes end to end |
| **Enhancement** | `build-20261224-100616-4725`: "Change how people sign in to the web interface": e-mail and password instead of an API key, API keys hidden from the web | The analyst first asked how accounts created before the change get access (a clarification inserted into the graph). 15 requirements (password policy, one-way hashing, rate-limited sign-in, sign-out and password change, set-password links for existing accounts, the API left unchanged), 8 tasks, T1 and T2 in parallel. Policy flagged a new schema migration and a build change at T1 and a 10,386-line change at T2, each approved by the reviewer. Verify reopened implementation three times for requirements without passing tests, each failed attempt rolled back; the third safe-stopped the run, which the reviewer recovered | 0.4.0: 521/521 tests, 59 files |
| **Bug fix, with a decision** | `build-20261224-143259-9ad2`: "one of the tests in the CI failed: WebLoginLatencyIT…" (p95 of sign-ins at 20 per second over 500 ms) | The first fix (a startup warm-up) passed locally, but verify stopped the run with all 528 tests passing: the acceptance gate did not accept a whole test class as evidence (fixed in the orchestrator, then the run was stopped, restarted and resumed). Reviewing the release checkpoint (all checks green) against the run's own measurements and the failed CI log showed that the fix could not work: bcrypt (cost 12) takes about 400 ms per sign-in and CI measured a p95 of 11,523 ms, so CI lacks the CPU for 20 sign-ins per second and no code fix could pass. The reviewer amended the requirements (keep cost 12 and every limit, move the load test out of the default build, add CI-safe checks), and the run re-planned from the requirements (the amendment took three submissions: the console defaulted to re-running only the release, a defect fixed since) | 0.4.2: 536/536 tests, 14 files; CI green again |
| **Bug fix** | `build-20261224-174203-8a85`: "/ and /app do not redirect to the homepage" | 3 requirements, 2 tasks | 0.4.3: 543/543 tests, 13 files, 42 minutes end to end |
| **Refactor** | `build-20261224-185311-e73c`: "Refactor the web layer, with no change in behaviour": one component for the client-address HMAC copied into three classes; split the 446-line `WebPages` by concern; the same HTML, API, Redis keys and configuration | The spec made "no change" testable: byte-identical pages and responses, byte-identical rate-limit keys, existing tests changed only in imports and class names. The plan put characterisation tests first, on the unchanged code: 52 golden snapshots of every page and response, literal hashes from the old code, and a Redis test that pre-seeds a counter and checks it keeps counting. The hasher and the split followed, then the version bump (a build change, approved at its policy checkpoint). No failed attempt. The release review re-ran the golden tests on a copy of the old code: they pass there too, so they pin the old behaviour, not the new | 0.4.4: 614/614 tests, 85 files, `WebPages` replaced by nine classes of at most 150 lines; merged after CI |

The `9ad2` run's full report is in [sample-runs/live-ci-latency-fix-REPORT.md](sample-runs/live-ci-latency-fix-REPORT.md).
Its REQ-5 (a changelog entry naming the cause) shows a limit of the acceptance gate: the docs stage writes
the changelog from the spec, tests may not read `docs/`, so the implementer proved the same facts through
the README and said so; the gate checks that the traced tests exist and pass, not that they test what the
requirement says. The reviewer is the check on that, which is why the traceability is in the report.

The live runs found defects the recorded scenarios could not, because those were written to exercise
known paths; they are listed, with their fixes, in the engineering summary ("What the end-to-end live
runs showed").

## Recorded runs (offline replay)

Sections 1-3 below describe the recorded versions of these scenarios: each is one file under `scenarios/`
with the requirement, the dependency graph with gates and recovery policy, autonomy limits, recorded agent
outputs (replay fixtures) and recorded human decisions. `demo --offline` replays them; the full generated
report of each recorded run is in [sample-runs/](sample-runs/).

> The recorded agent outputs, including the deliberately flawed attempts, were written by hand to
> demonstrate every governance path reproducibly and without an API key. They build a lightweight version
> of the service (embedded H2, in-process cache and rate limiter) against the original, lighter greenfield
> brief. The orchestration around them (graph, gates, real tests, policy, rollback, audit) is the same
> code that governs live runs.

| | Greenfield | Brownfield | Ambiguous |
|---|---|---|---|
| Input | Clear product brief | Bug ticket + feature request on existing code | "Links feel unsafe, we need better insight" |
| Output | v1.0.0 (new service) | v1.1.0 (BUG-142 fix, link expiry) | v1.2.0 (denylist, campaign analytics) |
| Main demonstration | Full graph, parallel branches, **reopen loop** after a security finding, rollback | **Impact analysis** on real code, **reviewer amendment** re-plans upstream, change-control block | **Ambiguity detection**, **graph insertion** of a clarification stage, compliance block |
| Injected fault | Codes from `java.util.Random` | Edits the released V1 migration | Stores raw client IPs |
| Caught by | Security review (SEC-003), then reopen | Guardrail CC-002, then retry | Guardrail CMP-001, then retry |
| Stage executions / approvals | 12 / 5 | 14 / 6 | 12 / 5 |
| Tests at release | 38 / 38 | 43 / 43 | 48 / 48 |

---

## 1. Greenfield: build the service (v1.0.0)

**Requirement.** Short links with optional alias, redirect, link lookup and disable, click analytics
(totals, unique visitors, per day, referrers), API-key auth, per-client rate limit (60/min), http(s) only,
no personal data in analytics, redirects never wait for analytics, health endpoints.

**Decomposition.** The analyst normalises the brief into 9 requirements (REQ-1..9), each with acceptance
criteria, plus 4 quantified NFRs, assumptions and out-of-scope items. The ambiguity score is 0.0: every
quality is measured. The architect maps every requirement to a component (`design_covers_spec`) and
records 6 decisions with rejected alternatives. The test planner derives 13 test cases from the acceptance
criteria.

**Graph.**

```mermaid
flowchart LR
  requirements{{requirements}} --> design{{design}} & testplan[test-plan]
  design & testplan --> implement{{implement}}
  implement --> verify[verify] & security[security] & docs[docs]
  verify & security & docs --> release{{release}}
  verify -. reopen .-> implement
  security -. reopen .-> implement
```

**What happened** ([report](sample-runs/greenfield-REPORT.md)):

1. requirements → sign-off by the product owner; `design` and `test-plan` run **in parallel**.
2. `implement` attempt 1 (fault injected) passes the compile gate. The new V1 migration triggers
   **CC-002 approval**, and the DBA approves.
3. `verify`, `security` and `docs` start **in parallel**. Security finds `SEC-003 Predictable randomness`
   in `CodeGenerator.java:16`, and its gate fails.
4. **Reopen**: the workspace rolls back to before `implement`; the in-flight `verify` and `docs` are
   **cancelled** (superseded); `implement` re-runs with the finding as feedback.
5. Attempt 2 (SecureRandom) is approved again by the DBA. `verify` runs the real Maven build: 38/38 tests,
   9/9 requirements traced to passing tests. `security` and `docs` pass.
6. `release`: 9/9 readiness checks. On release approval the workspace is promoted to `shortener-service/`.

**Validation.** Compile gate, the real test suite, requirement-to-test traceability, full-tree security
scan, generated docs, readiness checklist, and four human sign-offs plus one schema approval.
Recovery took about 6 s (MTTR).

---

## 2. Brownfield: bug fix + enhancement (v1.1.0)

**Requirement.** *BUG-142*: disabled links keep redirecting for a while. *FEAT-77*: links can expire by time
or click count; expired links stop redirecting but stay visible with their status; v1.0 clients unaffected.

**Codebase reasoning** (impact analyzer, on the v1 source the run started from):

* Seeds from the requirement: `LinkService` and `LruCache` (cache, resolve, disable), `LinkRepository`,
  `RedirectController`. Propagated to callers: `LinkController`, `ClickRecorder`.
* Data flows: `RedirectController -> LinkService -> LinkRepository`, `LinkController -> LinkService -> LinkRepository`.
* Tables `links` and `clicks`; 5 public endpoints affected; tests to re-run: `LinkApiIntegrationTest`,
  `SecurityIntegrationTest`, `UnitTests`. Risk HIGH (repository layer + public API), which drives the
  design sign-off.
* The root cause of BUG-142 is in the impacted set: `LinkService.delete` never invalidates `LruCache`.

**What happened** ([report](sample-runs/brownfield-REPORT.md)):

1. requirements (sign-off) → impact → `design` and `test-plan` in parallel.
2. At the design checkpoint the tech lead **AMENDs the requirements**, not the design: *"expired links must
   return 410 Gone with `link_expired`, not 404."* The in-flight `test-plan` is cancelled, and `requirements`
   re-runs with the amendment as requirement **AMD-1** and is re-approved.
3. **Re-plan by staleness**: `impact` consumed the old spec, so it re-runs. Its output is identical, so
   nothing re-runs *because of impact*. `design` and `test-plan` re-run because the spec changed; the
   design now covers AMD-1.
4. `implement` attempt 1 (fault injected) edits the released `V1__create_links_and_clicks.sql`. Guardrail
   **CC-002 BLOCK**: nothing is applied, and the attempt is retried with the finding as feedback.
5. Attempt 2 adds `V2__link_expiry.sql` (additive, nullable), fixes the cache invalidation, adds expiry and
   an atomic click cap, and bumps to 1.1.0. CC-002 and CC-003 require approval; the DBA approves.
6. `verify`: 43/43 tests, including the new BUG-142 regression test and the AMD-1 410 tests.
   Release approval promotes v1.1.0. The promotion checks that `shortener-service/` still equals v1.0.0.

**Validation.** Same gates as greenfield, plus: the new migration is approval-gated, released migrations
are immutable, the rollback plan says no down-migration is needed (additive schema), and the readiness
check `schema-change-approved` confirms the DBA decision is in the lineage.

---

## 3. Ambiguous: "make links safer, better insight" (v1.2.0)

**Requirement (verbatim).** *"Our short links feel unsafe to some customers, and we need better insight into
how our campaigns perform. Please improve the shortener."*

**Requirement understanding.**

* Ambiguity detector: *feel* (subjective), *unsafe* (threat not identified), *better* (no baseline),
  *insight* (which questions, for whom?), *improve* (no definition of done). Score 0.67: two of the three
  sentence fragments contain an unmeasured vague term.
* The spec comes back with **no requirements and two open questions**, each with options, impact and a
  recommended default:
  * Q1 "unsafe": operator denylist (recommended) / interstitial warning page / Google Safe Browsing.
  * Q2 "insight": UTM campaign attribution (recommended) / clicks by country / CSV export.
  The impact notes say why geo is costly: it needs IPs, which conflicts with NFR-2 (no personal data).

**Dynamic re-planning.** The `no_open_questions` gate fails, so the coordinator **inserts a `clarification`
stage** in front of `requirements` (the graph is validated, persisted and audited as `replan.inserted`).
The marketing lead answers Q1 = denylist and Q2 = utm. `requirements` re-runs, turns the chosen options into
REQ-20..23, and records the rejected options as decisions.

**What happened** ([report](sample-runs/ambiguous-REPORT.md)): clarification → requirements → impact
→ `design` and `test-plan` in parallel → `implement` attempt 1 (fault: an `ip_address` column "for future geo
insight") → guardrail **CMP-001 BLOCK** (personal data at rest) → attempt 2 (V3 migration with bounded UTM
columns and a `blocked_domains` table, plus denylist service and API) → DBA approval → `verify` (48/48,
REQ-20..24 traced), `security` and `docs` in parallel → release approval → promotion of v1.2.0.

**Validation.** On top of the shared gates, the implementer's own decision log records *why* geo was not
built: the compliance block, and that the product owner chose UTM.

---

## 4. Live mode and a requirement with no replay fixtures

Runs are live by default (locally and in the container): the three scenarios above run with Claude
writing the spec, design and code, under exactly the same graph, gates, policies and approvals.
Recorded decisions apply first; **standing approvals** in each scenario file cover the extra checkpoints a
live run may hit (more attempts), so it can run unattended. Release is never pre-approved.

A live run builds the **production-grade** service. The architect and implementer receive
[scenarios/conventions.md](../scenarios/conventions.md) with their instructions: PostgreSQL and Redis,
Spring Security with hashed, owned API keys, Actuator probes and metrics, OpenAPI, and Testcontainers
integration tests. The same rules are enforced, not just requested:

* a dependency outside the allowlist waits for a human (CC-006 at write time, SEC-012 in the review);
* the security review blocks a management API that does not require authentication (SEC-011);
* the `verify` stage runs the generated Testcontainers suite against real PostgreSQL and Redis, so Docker
  must be running.

Implementation runs task by task from the approved plan, each task a tool-using agent loop that runs the
tests itself, followed by an integration pass over the whole suite.

Any request works the same way, including ones this repository has no prepared answer for, e.g.:

```bash
java -jar orchestrator/target/sdlc-orchestrator-1.0.0.jar build "Campaign landing pages move. Let link owners \
change where an existing short link points, keep a readable history of changes, apply the same safety \
checks as for a new link, and keep click statistics continuous."
```

Without credentials a `build` stops at its first stage (`AgentUnavailableException`; there is nothing to
fall back to): the expected, audited outcome.