> Recorded run (offline replay); local paths made relative.

# Engineering report: URL shortener v1 - core APIs, analytics and reliability

| | |
|---|---|
| Run | `greenfield-20261221-192520-42aa` |
| Scenario | greenfield (greenfield) |
| Outcome | **COMPLETED** |
| Target | `shortener-service` |
| Stage executions | 12 |
| Audit chain | verified (83 events) |

## 1. Requirement and interpretation

> Build a URL shortener service. Users create a short link for a long URL, optionally with a custom alias,
> and anyone opening the short link is redirected to the original URL. Link owners can look up a link,
> disable it, and see click analytics: total clicks, unique visitors, clicks per day and top referrers.
> The management API must require an API key when keys are configured, link creation must be rate limited
> per client (60 per minute by default), and only http and https destinations are allowed.
> Analytics must not store personal data, and redirects must never wait for analytics writes.
> The service must expose liveness and readiness endpoints.

Ambiguity score: 0.0. 

| ID | Type | Requirement | Acceptance criteria |
|---|---|---|---|
| REQ-1 | functional | Create a short link for an http(s) URL; the service assigns a random 7-character base62 code. | POST /api/v1/links returns 201 with code, shortUrl, url, createdAt and a Location header |
| REQ-2 | functional | Optionally choose a custom alias (3-32 chars of letters, digits, '-', '_'), unique and not reserved. | Duplicate alias returns 409 alias_taken<br>Reserved or malformed alias returns 422 invalid_alias |
| REQ-3 | functional | Opening a short link redirects to the destination. | GET /{code} returns 302 with Location and Cache-Control no-store<br>Unknown code returns 404 not_found |
| REQ-4 | functional | Owners can read a link's details and disable it. | GET /api/v1/links/{code} returns the link<br>DELETE /api/v1/links/{code} returns 204 and the link reports disabled=true |
| REQ-5 | functional | Click analytics per link - total clicks, unique visitors, clicks per day and top referrers. | GET /api/v1/links/{code}/stats returns totals, per-day counts and top referrer hosts<br>Unique visitors are counted without storing raw IP addresses |
| REQ-6 | security | The management API requires X-API-Key when keys are configured; redirects stay public. | Missing or wrong key returns 401 unauthorized; redirects work without a key |
| REQ-7 | security | Link creation is rate limited per client (default 60 per minute). | Exceeding the limit returns 429 rate_limited with Retry-After |
| REQ-8 | security | Only http(s) destinations; no embedded credentials, self-links or private/loopback hosts. | javascript:, ftp:, credentials, loopback, private and self URLs return 422 invalid_url |
| REQ-9 | operational | Liveness and readiness endpoints for the orchestrator platform. | GET /healthz returns ok; GET /readyz returns ready with the schema version |

**Non-functional requirements**

- NFR-1: Redirects never wait for analytics writes (target: bounded async queue (10k events); overflow drops events and counts them)
- NFR-2: No personal data at rest (target: 0 raw IPs, user agents or full referrer URLs stored)
- NFR-3: Schema changes are versioned and forward-only (target: Flyway migrations, released files immutable)
- NFR-4: Redirect latency at the service (target: p99 < 50 ms excluding network, at 500 req/s on one instance)


**Assumptions**

- 'Users' are authenticated API clients (machine to machine); there are no end-user accounts in v1.
- The same destination URL may have several codes; no de-duplication.
- Disabling is a soft delete so analytics history is kept.
- H2 in PostgreSQL mode is acceptable for the prototype; SQL is kept portable to PostgreSQL.


**Out of scope**

- User accounts and per-user link ownership
- Malware/phishing reputation checks of destinations
- Link expiry (deferred to the next increment)

## 2. Plan: dependency graph and execution

```mermaid
flowchart LR
  requirements{{"requirements<br/><i>requirements-analyst</i><br/>SUCCEEDED"}}
  design{{"design<br/><i>architect</i><br/>SUCCEEDED"}}
  test_plan["test-plan<br/><i>test-planner</i><br/>SUCCEEDED"]
  implement{{"implement<br/><i>implementer</i><br/>SUCCEEDED"}}
  verify["verify<br/><i>test-engineer</i><br/>SUCCEEDED"]
  security["security<br/><i>security-reviewer</i><br/>SUCCEEDED"]
  docs["docs<br/><i>tech-writer</i><br/>SUCCEEDED"]
  release{{"release<br/><i>release-manager</i><br/>SUCCEEDED"}}
  requirements --> design
  requirements --> test_plan
  design --> implement
  test_plan --> implement
  implement --> verify
  verify -. reopen on failure .-> implement
  implement --> security
  security -. reopen on failure .-> implement
  implement --> docs
  verify --> release
  security --> release
  docs --> release
```

Hexagons are human checkpoints. Dotted edges are non-linear recovery paths.

| Stage | Agent | Depends on | Status | Executions | Fallback used |
|---|---|---|---|---|---|
| requirements | requirements-analyst |  | SUCCEEDED | 1 | no |
| design | architect | requirements | SUCCEEDED | 1 | no |
| test-plan | test-planner | requirements | SUCCEEDED | 1 | no |
| implement | implementer | design, test-plan | SUCCEEDED | 2 | no |
| verify | test-engineer | implement | SUCCEEDED | 2 | no |
| security | security-reviewer | implement | SUCCEEDED | 2 | no |
| docs | tech-writer | implement | SUCCEEDED | 2 | no |
| release | release-manager | verify, security, docs | SUCCEEDED | 1 | no |

## 3. Timeline

| # | Time | Stage | Actor | Event | Detail |
|---|---|---|---|---|---|
| 2 | 01:25:20 |  | system | run.started | {"graph":["requirements","design","test-plan","implement","verify","security","docs","release"],"scenario":"greenfield"} |
| 3 | 01:25:20 | requirements | agent:requirements-analyst | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{},"execution":1} |
| 7 | 01:25:20 | requirements | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 8 | 01:25:20 | requirements | human:priya.pm | approval.approve | {"decision":"APPROVE","comment":"Scope matches the product brief. NFR-4 latency target accepted.","reasons":["stage requires sign-off"]} |
| 9 | 01:25:20 | requirements | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"7a71883dd30df010e7febfd0c3fa2124af3d11ef411255b7783f1e27abe4796b"} |
| 10 | 01:25:20 | design | agent:architect | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018"},"execution":1} |
| 11 | 01:25:20 | test-plan | agent:test-planner | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018"},"execution":1} |
| 21 | 01:25:20 | design | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 22 | 01:25:20 | design | human:marcus.techlead | approval.approve | {"decision":"APPROVE","comment":"ADRs accepted. Revisit Redis rate limiting before multi-instance rollout.","reasons":["stage requires sign-off"]} |
| 23 | 01:25:20 | design | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"37810976f8626ce2b68cc9870048a6dd63397091e3d9f53fa5b0e97934bc572c"} |
| 28 | 01:25:20 | test-plan | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"8896539454175b2588af9dd7f6eb7bd1e846c2dc3e3304c855873df572cb8c4e"} |
| 29 | 01:25:20 | implement | agent:implementer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 35 | 01:25:26 | implement | system | approval.requested | {"reasons":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval"]} |
| 36 | 01:25:26 | implement | human:dana.dba | approval.approve | {"decision":"APPROVE","comment":"V1 schema reviewed: PK on code, index on (code, click_day).","reasons":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requi... |
| 37 | 01:25:26 | implement | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"56bae59172fa009fc0614f982036cea1817efdf3642f16ea1f549ccf8c23869f"} |
| 38 | 01:25:26 | verify | agent:test-engineer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 39 | 01:25:26 | security | agent:security-reviewer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 40 | 01:25:26 | docs | agent:tech-writer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 43 | 01:25:26 | security | system | gate.exit_failed | {"failures":["no_blocking_findings: 1 blocking finding(s): [\"[BLOCK] SEC-003 src/main/java/com/acme/shortener/service/CodeGenerator.java:16 - Predictable randomness (java.util.Random / Math.random); use SecureRandom\... |
| 44 | 01:25:26 | implement | system | workspace.rolled_back | {"reason":"reopened by 'security'","snapshot":"implement-exec1"} |
| 45 | 01:25:26 | verify | system | stage.cancelled | {"execution":1,"reason":"superseded: upstream 'implement' reopened"} |
| 46 | 01:25:26 | docs | system | stage.cancelled | {"execution":1,"reason":"superseded: upstream 'implement' reopened"} |
| 47 | 01:25:26 | implement | system | replan.reopened | {"invalidated":["verify","security","docs","release"],"trigger":"security","feedback":"downstream stage 'security' failed: [no_blocking_findings: 1 blocking finding(s): [\"[BLOCK] SEC-003 src/main/java/com/acme/shorte... |
| 48 | 01:25:26 | implement | agent:implementer | stage.started | {"feedback":["downstream stage 'security' failed: [no_blocking_findings: 1 blocking finding(s): [\"[BLOCK] SEC-003 src/main/java/com/acme/shortener/service/CodeGenerator.java:16 - Predictable randomness (java.util.Ran... |
| 55 | 01:25:32 | implement | system | approval.requested | {"reasons":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval"]} |
| 56 | 01:25:32 | implement | human:dana.dba | approval.approve | {"decision":"APPROVE","comment":"Re-approved after the security fix; schema unchanged.","reasons":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DB... |
| 57 | 01:25:32 | implement | system | stage.succeeded | {"changedSinceLastSuccess":true,"outputHash":"b0d49b6297a409459afb006138e9c523877be13c7c78e7a25866465cda79272a"} |
| 58 | 01:25:32 | verify | agent:test-engineer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 59 | 01:25:32 | security | agent:security-reviewer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 60 | 01:25:32 | docs | agent:tech-writer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 64 | 01:25:32 | security | system | stage.recovered | {"recoveryMillis":5815} |
| 65 | 01:25:32 | security | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"53fbd546426eba9b78d63f625a13efc1e0ea9fd0b0b5ee66bf69f449ad9060a0"} |
| 70 | 01:25:32 | docs | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"9da4398f8f989a0af7d003bfab3b90fcb4e6f17410a1039a7cbdca041ac7c182"} |
| 74 | 01:25:47 | verify | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"1dcb200b4e534bcf6b0826960c514495c8bed53318fba33ba4cd17e91b172efa"} |
| 75 | 01:25:47 | release | agent:release-manager | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"63469c26d5e0d8e547a058243fe1d21f721f213445857fe9750c3f7fbf533018","design":"23ae90f871d17c908c715301fd3021fd674c5624add9fce616f4ae8cf842b233","testPlan":"d... |
| 79 | 01:25:47 | release | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 80 | 01:25:47 | release | human:sam.release | approval.approve | {"decision":"APPROVE","comment":"All readiness checks green. Promote v1.0.0.","reasons":["stage requires sign-off"]} |
| 81 | 01:25:47 | release | system | release.promoted | {"target":"shortener-service","fromTree":"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855","toTree":"0bff749eaed6282c012c85d4a1888a0b28c90a857130533... |
| 82 | 01:25:47 | release | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"7ffa6cbf12f35d1c77bcc7d26496d3a9d61db0ea97c0a33caec79428f3b1eb2b"} |
| 83 | 01:25:47 |  | system | run.completed | {"stageStatus":{"requirements":"SUCCEEDED","design":"SUCCEEDED","test-plan":"SUCCEEDED","implement":"SUCCEEDED","verify":"SUCCEEDED","security":"SUCCEEDED","docs":"SUCCEEDED","release":"SUCCEEDED"},"reason":"null"} |

## 4. Decisions (with alternatives considered)

- **Short-code scheme**: Random 7-char base62 from SecureRandom, retry on primary-key collision (max 5). _Not enumerable (unlike sequential ids); 3.5e12 space keeps collisions rare; the DB constraint avoids check-then-insert races_ Rejected: Sequential id + base62 (enumerable); Hash of URL (collisions, same URL -> same code leaks usage) (agent:architect, design)
- **Redirect status**: 302 with Cache-Control no-store. _Every click reaches the service (accurate analytics) and disabling a link takes effect immediately_ Rejected: 301 (cached by browsers forever: loses analytics, cannot disable) (agent:architect, design)
- **Click recording**: Bounded async queue, drop-and-count on overflow. _Redirect latency is independent of analytics; overload degrades analytics, never redirects_ Rejected: Synchronous insert (couples redirect latency to DB writes); Kafka (durable but heavy for v1) (agent:architect, design)
- **Visitor identity**: HMAC-SHA256(ip|ua|day) with a server secret, truncated. _Counts daily unique visitors with no personal data at rest; not joinable across days_ Rejected: Store IP (personal data); Cookie id (consent banner needed) (agent:architect, design)
- **Persistence**: JdbcTemplate + Flyway, H2 (PostgreSQL mode) for the prototype. _Explicit SQL is reviewable; portable SQL makes Postgres a configuration change_ Rejected: JPA (hides SQL, heavier); Postgres now (needs infra for reviewers to run) (agent:architect, design)
- **Rate limiting**: In-process token bucket per client IP. _No extra infrastructure; interface allows a Redis-backed replacement_ Rejected: Redis (shared across instances); API gateway limits (agent:architect, design)
- **Test strategy**: integration tests through the HTTP API on a real database, unit tests for pure logic. _acceptance criteria are phrased as HTTP behaviour; mocking the database would hide SQL and migration defects_ Rejected: mock-based controller tests only; end-to-end tests against a deployed instance (agent:test-planner, test-plan)
- **Remediation of SEC-003**: Use SecureRandom for code generation. _Codes from java.util.Random can be predicted from a few samples, enabling enumeration of private links_ Rejected: Keep Random and add rate limiting (does not remove predictability) (agent:implementer, implement)

## 5. Human oversight

| Stage | Who | Decision | Comment | Why a human was needed |
|---|---|---|---|---|
| requirements | priya.pm | APPROVE | Scope matches the product brief. NFR-4 latency target accepted. | stage requires sign-off |
| design | marcus.techlead | APPROVE | ADRs accepted. Revisit Redis rate limiting before multi-instance rollout. | stage requires sign-off |
| implement | dana.dba | APPROVE | V1 schema reviewed: PK on code, index on (code, click_day). | [APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval |
| implement | dana.dba | APPROVE | Re-approved after the security fix; schema unchanged. | [APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval |
| release | sam.release | APPROVE | All readiness checks green. Promote v1.0.0. | stage requires sign-off |

## 6. Governance: policy findings and control actions

- `policy.evaluated` implement: {"findings":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval"]}
- `workspace.rolled_back` implement: {"reason":"reopened by 'security'","snapshot":"implement-exec1"}
- `policy.evaluated` implement: {"findings":["[APPROVAL] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - New schema migration: requires DBA/owner approval"]}

## 8. Validation evidence

Tests: **38/38 passed**, 0 failed.

| Requirement | Verified | Tests |
|---|---|---|
| REQ-1 | yes | LinkApiIntegrationTest#createReturnsShortLink, UnitTests$Codes#generatesUniqueBase62Codes |
| REQ-2 | yes | LinkApiIntegrationTest#customAliasConflictIs409, LinkApiIntegrationTest#invalidAliasesRejected |
| REQ-3 | yes | LinkApiIntegrationTest#redirectIsCountedInStats, LinkApiIntegrationTest#unknownCodeIs404 |
| REQ-4 | yes | LinkApiIntegrationTest#deleteDisablesLink |
| REQ-5 | yes | LinkApiIntegrationTest#redirectIsCountedInStats, UnitTests$Privacy#visitorIdIsStablePerDayAndNotTheRawIp, UnitTests$Privacy#referrerKeepsHostOnly |
| REQ-6 | yes | SecurityIntegrationTest#apiKeyRequiredForManagementButNotForRedirects |
| REQ-7 | yes | SecurityIntegrationTest#apiKeyRequiredForManagementButNotForRedirects, UnitTests$RateLimiting#bucketRefillsOverTime |
| REQ-8 | yes | LinkApiIntegrationTest#invalidUrlsRejected, UnitTests$Urls#rejectsPrivateAndNonHttp |
| REQ-9 | yes | LinkApiIntegrationTest#healthAndReadiness |

Security and compliance review: 30 files, 0 blocking finding(s).

| Readiness check | Result | Detail |
|---|---|---|
| requirements-clear | pass | no open clarification questions |
| design-covers-requirements | pass | uncovered: [] |
| tests-green | pass | 38/38 passed |
| requirements-verified | pass | unverified: [] |
| security-clean | pass | 0 blocking finding(s) |
| docs-generated | pass | docs/API.md, docs/CHANGELOG.md |
| has-changes | pass | 33 file(s) changed |
| schema-change-approved | pass | new migration; owner approval recorded |
| version-bumped | pass | 0.0.0 -> 1.0.0 |

Rollback plan: Schema migrations are additive (new nullable columns), so the previous version runs against the new schema: roll back by redeploying 0.0.0; no down-migration needed.

## 9. Risks and trade-offs

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Open-redirect abuse (phishing/malware links) | high | high | Scheme allowlist, private hosts blocked, disable endpoint, API keys; reputation checks are out of scope (documented) |
| Click events lost on crash or overload | medium | low | Drops are counted and logged; durable log (Kafka) when analytics becomes billing-relevant |
| Per-instance rate limits multiply with replicas | high | medium | Accepted for single instance; Redis limiter before scale-out |
| H2 is not a production database | high | medium | Portable SQL, Postgres via SHORTENER_DB_URL; Flyway migrations shared |

## 10. Change set

33 file(s), +1507 / -0 lines. Full diff: `changes.patch`.

- A `.gitignore`
- A `docs/API.md`
- A `docs/CHANGELOG.md`
- A `docs/CONFIGURATION.md`
- A `pom.xml`
- A `src/main/java/com/acme/shortener/ShortenerApplication.java`
- A `src/main/java/com/acme/shortener/config/AppConfig.java`
- A `src/main/java/com/acme/shortener/config/ShortenerProperties.java`
- A `src/main/java/com/acme/shortener/domain/Link.java`
- A `src/main/java/com/acme/shortener/domain/LinkStats.java`
- A `src/main/java/com/acme/shortener/error/ApiExceptionHandler.java`
- A `src/main/java/com/acme/shortener/error/ShortenerException.java`
- A `src/main/java/com/acme/shortener/repository/LinkRepository.java`
- A `src/main/java/com/acme/shortener/service/ClickAnonymizer.java`
- A `src/main/java/com/acme/shortener/service/ClickRecorder.java`
- A `src/main/java/com/acme/shortener/service/CodeGenerator.java`
- A `src/main/java/com/acme/shortener/service/LinkService.java`
- A `src/main/java/com/acme/shortener/service/LruCache.java`
- A `src/main/java/com/acme/shortener/service/TokenBucketRateLimiter.java`
- A `src/main/java/com/acme/shortener/validation/UrlValidator.java`
- A `src/main/java/com/acme/shortener/web/ApiKeyInterceptor.java`
- A `src/main/java/com/acme/shortener/web/HealthController.java`
- A `src/main/java/com/acme/shortener/web/LinkController.java`
- A `src/main/java/com/acme/shortener/web/RedirectController.java`
- A `src/main/java/com/acme/shortener/web/dto/CreateLinkRequest.java`
- A `src/main/java/com/acme/shortener/web/dto/ErrorResponse.java`
- A `src/main/java/com/acme/shortener/web/dto/LinkResponse.java`
- A `src/main/resources/application.yml`
- A `src/main/resources/db/migration/V1__create_links_and_clicks.sql`
- A `src/test/java/com/acme/shortener/LinkApiIntegrationTest.java`
- A `src/test/java/com/acme/shortener/SecurityIntegrationTest.java`
- A `src/test/java/com/acme/shortener/UnitTests.java`
- A `src/test/resources/application-test.yml`

## 11. Reliability metrics

| Metric | Value |
|---|---|
| stageExecutions | 12 |
| stageSuccesses | 9 |
| successRate | 0.75 |
| failedAttempts | 0 |
| retries | 0 |
| fallbacks | 0 |
| rollbacks | 1 |
| policyBlocks | 0 |
| replans | 1 |
| approvalsRequested | 5 |
| approvalsGranted | 5 |
| approvalsRejected | 0 |
| amendments | 0 |
| safeStops | 0 |
| incidentsRecovered | 1 |
| mttrMillis | 5815 |
| endToEndMillis | 26503 |
| activeMillis | 26467 |
| humanWaitMillis | 65 |

## 12. Lineage (artifact versions and what they were derived from)

| Artifact | v | Producer | Hash | Derived from |
|---|---|---|---|---|
| spec | 1 | requirements | `63469c26d5e0` | - |
| approval.requirements | 1 | human:priya.pm | `98a1bde095ce` | stage-output@7a71883dd30d |
| design | 1 | design | `23ae90f871d1` | spec@63469c26d5e0 |
| approval.design | 1 | human:marcus.techlead | `0c206b5fea16` | stage-output@37810976f862 |
| testPlan | 1 | test-plan | `d2ea1870fa27` | spec@63469c26d5e0 |
| workspace | 1 | implement | `708424c6bb6d` | testPlan@d2ea1870fa27, spec@63469c26d5e0, design@23ae90f871d1 |
| workspace | 2 | system | `a49e4ce9d7a0` | - |
| workspace | 3 | implement | `18ed11aa9e97` | workspace@a49e4ce9d7a0, testPlan@d2ea1870fa27, spec@63469c26d5e0, design@23ae90f871d1 |
| workspace | 4 | docs | `af93ea52b41c` | spec@63469c26d5e0, implementation@493723e45817, testPlan@d2ea1870fa27, workspace@18ed11aa9e97, design@23ae90f871d1 |
| implementation | 1 | implement | `2ef736f504f4` | testPlan@d2ea1870fa27, spec@63469c26d5e0, design@23ae90f871d1 |
| implementation | 2 | implement | `493723e45817` | workspace@a49e4ce9d7a0, testPlan@d2ea1870fa27, spec@63469c26d5e0, design@23ae90f871d1 |
| approval.implement | 1 | human:dana.dba | `f51b63833042` | stage-output@56bae59172fa |
| approval.implement | 2 | human:dana.dba | `6728ed127ecc` | stage-output@b0d49b6297a4 |
| securityReport | 1 | security | `b27763a13c49` | spec@63469c26d5e0, implementation@2ef736f504f4, testPlan@d2ea1870fa27, workspace@708424c6bb6d, design@23ae90f871d1 |
| securityReport | 2 | security | `e6505bf65d3a` | spec@63469c26d5e0, implementation@493723e45817, testPlan@d2ea1870fa27, workspace@18ed11aa9e97, design@23ae90f871d1 |
| docs | 1 | docs | `2fa0e6ff54a5` | spec@63469c26d5e0, implementation@493723e45817, testPlan@d2ea1870fa27, workspace@18ed11aa9e97, design@23ae90f871d1 |
| testReport | 1 | verify | `b3a8f24ee09f` | spec@63469c26d5e0, implementation@493723e45817, testPlan@d2ea1870fa27, workspace@18ed11aa9e97, design@23ae90f871d1 |
| releaseReadiness | 1 | release | `06651bcc3c3e` | testPlan@d2ea1870fa27, spec@63469c26d5e0, testReport@b3a8f24ee09f, workspace@af93ea52b41c, securityReport@e6505bf65d3a, implementation@493723e45817, design@23ae90f871d1, docs@2fa0e6ff54a5 |
| approval.release | 1 | human:sam.release | `24dc0566d487` | stage-output@7ffa6cbf12f3 |
