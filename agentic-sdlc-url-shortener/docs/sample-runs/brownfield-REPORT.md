> Recorded run (offline replay); local paths made relative.

# Engineering report: v1.1 - fix BUG-142 (disabled links keep redirecting) and add link expiry (FEAT-77)

| | |
|---|---|
| Run | `brownfield-20261221-192547-caa3` |
| Scenario | brownfield (brownfield) |
| Outcome | **COMPLETED** |
| Target | `shortener-service` |
| Stage executions | 14 |
| Audit chain | verified (99 events) |

## 1. Requirement and interpretation

> BUG-142 (support ticket): after a link is disabled through the API it keeps redirecting for a while,
> sometimes for hours. Disabling must take effect immediately.
> FEAT-77 (marketing): campaign links should be able to expire. When creating a link, a client may set an
> expiry time and/or a maximum number of clicks. Once a link has expired it must stop redirecting,
> but it must remain visible in the management API together with its status. Existing links and
> clients of the v1.0 API must keep working unchanged.

Ambiguity score: 0.0. 

| ID | Type | Requirement | Acceptance criteria |
|---|---|---|---|
| BUG-142 | defect | Disabling a link stops redirects immediately, including links already in the redirect cache. | After DELETE /api/v1/links/{code}, GET /{code} returns 404 even if it was just redirected |
| REQ-10 | functional | A link may be created with an optional expiresAt instant, which must be in the future. | After expiresAt, GET /{code} no longer redirects<br>expiresAt in the past returns 422 invalid_expiry |
| REQ-11 | functional | A link may be created with an optional maxClicks cap; once reached the link stops redirecting. | With maxClicks=2 the third GET /{code} no longer redirects, also under concurrent requests |
| REQ-12 | functional | The management API shows lifecycle status (ACTIVE, DISABLED, EXPIRED), expiresAt, maxClicks and clicks remaining. | GET /api/v1/links/{code} returns status EXPIRED for an expired link |
| REQ-13 | compatibility | v1.0 clients and existing links are unaffected; the schema change is additive. | All v1.0 API tests still pass; existing links have no expiry |
| AMD-1 | functional | Redirecting an expired link must return 410 Gone with error code link_expired, not 404, so clients and support can tell expired links from unknown ones. | Redirecting an expired link must return 410 Gone with error code link_expired, not 404, so clients and support can tell expired links from unknown ones. |

**Non-functional requirements**

- NFR-5: Uncapped links add no write to the redirect path (target: 0 extra statements per redirect for links without maxClicks)
- NFR-6: Rollback without data loss (target: previous version runs on the new schema)


**Assumptions**

- Expiry is evaluated against server time (UTC); clock skew between instances is under a second.
- Cache invalidation is per instance; multi-instance deployments need a short cache TTL or a shared cache (recorded as a risk).


**Out of scope**

- Re-activating an expired link
- Notifying link owners before expiry

## 2. Plan: dependency graph and execution

```mermaid
flowchart LR
  requirements{{"requirements<br/><i>requirements-analyst</i><br/>SUCCEEDED"}}
  impact["impact<br/><i>impact-analyzer</i><br/>SUCCEEDED"]
  design{{"design<br/><i>architect</i><br/>SUCCEEDED"}}
  test_plan["test-plan<br/><i>test-planner</i><br/>SUCCEEDED"]
  implement{{"implement<br/><i>implementer</i><br/>SUCCEEDED"}}
  verify["verify<br/><i>test-engineer</i><br/>SUCCEEDED"]
  security["security<br/><i>security-reviewer</i><br/>SUCCEEDED"]
  docs["docs<br/><i>tech-writer</i><br/>SUCCEEDED"]
  release{{"release<br/><i>release-manager</i><br/>SUCCEEDED"}}
  requirements --> impact
  impact --> design
  impact --> test_plan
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
| requirements | requirements-analyst |  | SUCCEEDED | 2 | no |
| impact | impact-analyzer | requirements | SUCCEEDED | 2 | no |
| design | architect | impact | SUCCEEDED | 2 | no |
| test-plan | test-planner | impact | SUCCEEDED | 2 | no |
| implement | implementer | design, test-plan | SUCCEEDED | 2 | no |
| verify | test-engineer | implement | SUCCEEDED | 1 | no |
| security | security-reviewer | implement | SUCCEEDED | 1 | no |
| docs | tech-writer | implement | SUCCEEDED | 1 | no |
| release | release-manager | verify, security, docs | SUCCEEDED | 1 | no |

## 3. Timeline

| # | Time | Stage | Actor | Event | Detail |
|---|---|---|---|---|---|
| 2 | 01:25:47 |  | system | run.started | {"graph":["requirements","impact","design","test-plan","implement","verify","security","docs","release"],"scenario":"brownfield"} |
| 3 | 01:25:47 | requirements | agent:requirements-analyst | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{},"execution":1} |
| 7 | 01:25:47 | requirements | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 8 | 01:25:47 | requirements | human:priya.pm | approval.approve | {"decision":"APPROVE","comment":"Matches BUG-142 and FEAT-77.","reasons":["stage requires sign-off"]} |
| 9 | 01:25:47 | requirements | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"74c158f778f050ae41351588c9594e558cd6b79cb1f7d6489cfd9dee0c726920"} |
| 10 | 01:25:47 | impact | agent:impact-analyzer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"3a48c49e5bf76947575041245e16042e00646db570f202603285563fdb22fba8"},"execution":1} |
| 15 | 01:25:47 | impact | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"e5b3da531f1f3b479593ecc8bf4a420d9ba69cc804c4d821da46fa5b470cfe83"} |
| 16 | 01:25:47 | design | agent:architect | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"3a48c49e5bf76947575041245e16042e00646db570f202603285563fdb22fba8","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849"},"execution":1} |
| 17 | 01:25:47 | test-plan | agent:test-planner | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"3a48c49e5bf76947575041245e16042e00646db570f202603285563fdb22fba8","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849"},"execution":1} |
| 24 | 01:25:47 | design | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 25 | 01:25:47 | design | human:marcus.techlead | approval.amend | {"decision":"AMEND","comment":"Design is fine, but the spec treats expired links as not found. Amending the requirement, not the design.","reasons":["stage requires sign-off"],"amendment":"Redirecting an expired link ... |
| 26 | 01:25:47 | test-plan | system | stage.cancelled | {"execution":1,"reason":"superseded: amendment to 'requirements'"} |
| 27 | 01:25:47 | requirements | human:marcus.techlead | replan.amended | {"amendment":"Redirecting an expired link must return 410 Gone with error code link_expired, not 404, so clients and support can tell expired links from unknown ones.","raisedAt":"design"} |
| 28 | 01:25:47 | requirements | agent:requirements-analyst | stage.started | {"feedback":["AMENDMENT: Redirecting an expired link must return 410 Gone with error code link_expired, not 404, so clients and support can tell expired links from unknown ones."],"fallback":false,"attempt":1,"inputs"... |
| 32 | 01:25:47 | requirements | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 33 | 01:25:47 | requirements | human:priya.pm | approval.approve | {"decision":"APPROVE","comment":"Re-approved with AMD-1 (410 Gone).","reasons":["stage requires sign-off"]} |
| 34 | 01:25:47 | requirements | system | stage.succeeded | {"changedSinceLastSuccess":true,"outputHash":"4898b9349086359bf4af451656583c8e6a2bd59bec932a42a00507c38c1616ee"} |
| 35 | 01:25:47 | impact | system | replan.stale | {"changedInputs":["spec"],"trigger":"requirements"} |
| 36 | 01:25:47 | impact | agent:impact-analyzer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c"},"execution":2} |
| 41 | 01:25:47 | impact | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"e5b3da531f1f3b479593ecc8bf4a420d9ba69cc804c4d821da46fa5b470cfe83"} |
| 42 | 01:25:47 | design | agent:architect | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849"},"execution":2} |
| 43 | 01:25:47 | test-plan | agent:test-planner | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849"},"execution":2} |
| 50 | 01:25:48 | design | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 51 | 01:25:48 | design | human:marcus.techlead | approval.approve | {"decision":"APPROVE","comment":"Amended design covers AMD-1 via the new Expired error.","reasons":["stage requires sign-off"]} |
| 52 | 01:25:48 | design | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"9ca21e7c805bb021bf1212f726cbd0b71cf29d9c458eac5bea2d6fe6b60ab28c"} |
| 57 | 01:25:48 | test-plan | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"2110d5c06c23ca61858e6856a9cdc5c5c81e413d0480446426355a2a262defdc"} |
| 58 | 01:25:48 | implement | agent:implementer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849","design":"322... |
| 61 | 01:25:48 | implement | policy | change.blocked | {"findings":["[BLOCK] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - Released migrations are immutable; add a new V<n>__ migration instead"]} |
| 62 | 01:25:48 | implement | system | stage.attempt_failed | {"attempt":1,"reason":"change blocked by policy: [[BLOCK] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - Released migrations are immutable; add a new V<n>__ migration instead]"} |
| 63 | 01:25:48 | implement | system | retry.scheduled | {"nextAttempt":2,"backoffMillis":200} |
| 64 | 01:25:48 | implement | agent:implementer | stage.started | {"feedback":["change blocked by policy: [[BLOCK] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - Released migrations are immutable; add a new V<n>__ migration instead]"],"fallback":false,"atte... |
| 71 | 01:25:54 | implement | system | approval.requested | {"reasons":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources/db/migration/V2__link_expiry.sql - New schema migration: requires DBA/owner approval"]} |
| 72 | 01:25:54 | implement | human:dana.dba | approval.approve | {"decision":"APPROVE","comment":"V2 is additive and nullable; v1.0 stays compatible, no down-migration needed.","reasons":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources... |
| 73 | 01:25:54 | implement | system | stage.recovered | {"recoveryMillis":5940} |
| 74 | 01:25:54 | implement | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"79c83621e31315aa52d883d0ded9d09ad32e8017593490dff4e3dee0d98baaf5"} |
| 75 | 01:25:54 | verify | agent:test-engineer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849","design":"322... |
| 76 | 01:25:54 | security | agent:security-reviewer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849","design":"322... |
| 77 | 01:25:54 | docs | agent:tech-writer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849","design":"322... |
| 81 | 01:25:54 | security | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"976ed33d5e37bea4b5b5982f4eac76494fe5875784d60350c4f78b5642f07879"} |
| 86 | 01:25:54 | docs | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"3145e54a62fbfe8b136c2a9f5cdec53786993fdf9aa6b31b092bc3ca4851b464"} |
| 90 | 01:26:08 | verify | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"2a4035194878a20afa17d6fa2820585b6d5476442a2e0265d191c654905e8e00"} |
| 91 | 01:26:08 | release | agent:release-manager | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"cca1ecdc310eb5b169427e19073fdf8f6f72a50953a745230d101b5536a2c59c","impact":"e78594975fc02ae0b30d81ca19d908467345b813be3540086bedb9041afb1849","design":"322... |
| 95 | 01:26:08 | release | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 96 | 01:26:08 | release | human:sam.release | approval.approve | {"decision":"APPROVE","comment":"Promote v1.1.0. Rollback = redeploy 1.0.0.","reasons":["stage requires sign-off"]} |
| 97 | 01:26:08 | release | system | release.promoted | {"target":"shortener-service","fromTree":"0bff749eaed6282c012c85d4a1888a0b28c90a857130533fd32c1a4de9226207","toTree":"3a0ce9f08821d1e5c11fc94a9750956df49c2ef8e32978e... |
| 98 | 01:26:08 | release | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"3be7571f6233227ac783b09d74569eee1ccc8dea804716337cc6e4d50b4fd0eb"} |
| 99 | 01:26:08 |  | system | run.completed | {"stageStatus":{"requirements":"SUCCEEDED","impact":"SUCCEEDED","design":"SUCCEEDED","test-plan":"SUCCEEDED","implement":"SUCCEEDED","verify":"SUCCEEDED","security":"SUCCEEDED","docs":"SUCCEEDED","release":"SUCCEEDED"... |

## 4. Decisions (with alternatives considered)

- **Change risk classification**: HIGH. _risk HIGH: impact reaches layers [repository, service, web] and tables [clicks, links] and public endpoints_ Rejected: LOW; MEDIUM; HIGH (agent:impact-analyzer, impact)
- **Enforcing maxClicks**: UPDATE ... SET capped_clicks = capped_clicks + 1 WHERE code = ? AND capped_clicks < max_clicks. _Atomic in the database, so concurrent redirects cannot overshoot; only capped links pay the write_ Rejected: COUNT(*) on clicks per redirect (slow, racy); Count in the async click recorder (cap would overshoot) (agent:architect, design)
- **Expiry check placement**: Check expiresAt against the clock on every redirect, after the cache lookup. _A cached entry can never outlive its expiry; no cache TTL coupling_ Rejected: Scheduled job flipping a status column (lag, extra moving part) (agent:architect, design)
- **BUG-142 root cause fix**: Invalidate the cache entry in LinkService.delete. _Root cause is a missing invalidation; disabling the cache would trade the bug for latency_ Rejected: Remove the cache; Short TTL only (bug persists for TTL) (agent:architect, design)
- **Change risk classification**: HIGH. _risk HIGH: impact reaches layers [repository, service, web] and tables [clicks, links] and public endpoints_ Rejected: LOW; MEDIUM; HIGH (agent:impact-analyzer, impact)
- **Enforcing maxClicks**: UPDATE ... SET capped_clicks = capped_clicks + 1 WHERE code = ? AND capped_clicks < max_clicks. _Atomic in the database, so concurrent redirects cannot overshoot; only capped links pay the write_ Rejected: COUNT(*) on clicks per redirect (slow, racy); Count in the async click recorder (cap would overshoot) (agent:architect, design)
- **Expiry check placement**: Check expiresAt against the clock on every redirect, after the cache lookup. _A cached entry can never outlive its expiry; no cache TTL coupling_ Rejected: Scheduled job flipping a status column (lag, extra moving part) (agent:architect, design)
- **BUG-142 root cause fix**: Invalidate the cache entry in LinkService.delete. _Root cause is a missing invalidation; disabling the cache would trade the bug for latency_ Rejected: Remove the cache; Short TTL only (bug persists for TTL) (agent:architect, design)
- **Test strategy**: integration tests through the HTTP API on a real database, unit tests for pure logic. _acceptance criteria are phrased as HTTP behaviour; mocking the database would hide SQL and migration defects_ Rejected: mock-based controller tests only; end-to-end tests against a deployed instance (agent:test-planner, test-plan)
- **Schema evolution**: New V2 migration instead of editing V1. _CC-002 blocked attempt 1; environments that already ran V1 would never apply an edited V1 (checksum mismatch)_ Rejected: Edit V1 (breaks every existing database) (agent:implementer, implement)

## 5. Human oversight

| Stage | Who | Decision | Comment | Why a human was needed |
|---|---|---|---|---|
| requirements | priya.pm | APPROVE | Matches BUG-142 and FEAT-77. | stage requires sign-off |
| design | marcus.techlead | AMEND | Design is fine, but the spec treats expired links as not found. Amending the requirement, not the design. Amendment: Redirecting an expired link must return 410 Gone with error code link_expired, not 404, so clients and support can tell expired links from unknown ones. | stage requires sign-off |
| requirements | priya.pm | APPROVE | Re-approved with AMD-1 (410 Gone). | stage requires sign-off |
| design | marcus.techlead | APPROVE | Amended design covers AMD-1 via the new Expired error. | stage requires sign-off |
| implement | dana.dba | APPROVE | V2 is additive and nullable; v1.0 stays compatible, no down-migration needed. | [APPROVAL] CC-003 pom.xml - Build or dependency change; [APPROVAL] CC-002 src/main/resources/db/migration/V2__link_expiry.sql - New schema migration: requires DBA/owner approval |
| release | sam.release | APPROVE | Promote v1.1.0. Rollback = redeploy 1.0.0. | stage requires sign-off |

## 6. Governance: policy findings and control actions

- `policy.evaluated` implement: {"findings":["[BLOCK] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - Released migrations are immutable; add a new V<n>__ migration instead"]}
- `change.blocked` implement: {"findings":["[BLOCK] CC-002 src/main/resources/db/migration/V1__create_links_and_clicks.sql - Released migrations are immutable; add a new V<n>__ migration instead"]}
- `policy.evaluated` implement: {"findings":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources/db/migration/V2__link_expiry.sql - New schema migration: requires DBA/owner approval"]}

## 7. Codebase impact analysis

risk HIGH: impact reaches layers [repository, service, web] and tables [clicks, links] and public endpoints

| Class | Layer | Why |
|---|---|---|
| LinkRepository | repository | seed |
| LinkService | service | seed |
| LruCache | service | seed |
| RedirectController | web | seed |
| ClickRecorder | service | depends on LinkRepository |
| LinkController | web | depends on LinkService |

**Data flows**

- RedirectController -> ClickRecorder -> LinkRepository
- RedirectController -> LinkService -> LinkRepository
- LinkController -> LinkService -> LinkRepository
- LinkController -> TokenBucketRateLimiter

Endpoints: ["DELETE /api/v1/links/{code}","GET /api/v1/links/{code}","GET /api/v1/links/{code}/stats","GET /{code}","POST /api/v1/links"]. Tables: ["clicks","links"]. Tests to re-run: ["LinkApiIntegrationTest","SecurityIntegrationTest","UnitTests"]

## 8. Validation evidence

Tests: **43/43 passed**, 0 failed.

| Requirement | Verified | Tests |
|---|---|---|
| BUG-142 | yes | LinkExpiryIntegrationTest#disabledLinkStopsRedirectingImmediately |
| REQ-10 | yes | LinkExpiryIntegrationTest#linkStopsRedirectingAfterExpiry, LinkExpiryIntegrationTest#expiresAtMustBeInTheFutureAndMaxClicksPositive |
| REQ-11 | yes | LinkExpiryIntegrationTest#linkStopsRedirectingAfterMaxClicks |
| REQ-12 | yes | LinkExpiryIntegrationTest#linkResponseReportsLifecycleStatus, LinkExpiryIntegrationTest#linkStopsRedirectingAfterExpiry |
| REQ-13 | yes | LinkApiIntegrationTest#createReturnsShortLink, LinkApiIntegrationTest#redirectIsCountedInStats, LinkApiIntegrationTest#healthAndReadiness |
| AMD-1 | yes | LinkExpiryIntegrationTest#linkStopsRedirectingAfterExpiry, LinkExpiryIntegrationTest#linkStopsRedirectingAfterMaxClicks |

Security and compliance review: 35 files, 0 blocking finding(s).

| Readiness check | Result | Detail |
|---|---|---|
| requirements-clear | pass | no open clarification questions |
| design-covers-requirements | pass | uncovered: [] |
| tests-green | pass | 43/43 passed |
| requirements-verified | pass | unverified: [] |
| security-clean | pass | 0 blocking finding(s) |
| docs-generated | pass | docs/API.md, docs/CHANGELOG.md |
| has-changes | pass | 13 file(s) changed |
| schema-change-approved | pass | new migration; owner approval recorded |
| version-bumped | pass | 1.0.0 -> 1.1.0 |

Rollback plan: Schema migrations are additive (new nullable columns), so the previous version runs against the new schema: roll back by redeploying 1.0.0; no down-migration needed.

## 9. Risks and trade-offs

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Other instances keep a stale cache entry after disable (multi-instance) | medium | medium | Single instance today; add cache TTL or pub/sub invalidation before scale-out |
| Clients relying on 404 for dead links | low | low | 410 only for links that set expiry (new feature); documented in API.md and CHANGELOG |
| Migration lock on a large links table | low | medium | Nullable ADD COLUMN is metadata-only on PostgreSQL 11+ |

## 10. Change set

13 file(s), +267 / -20 lines. Full diff: `changes.patch`.

- A `src/main/resources/db/migration/V2__link_expiry.sql`
- A `src/test/java/com/acme/shortener/LinkExpiryIntegrationTest.java`
- M `docs/API.md`
- M `docs/CHANGELOG.md`
- M `pom.xml`
- M `src/main/java/com/acme/shortener/domain/Link.java`
- M `src/main/java/com/acme/shortener/error/ShortenerException.java`
- M `src/main/java/com/acme/shortener/repository/LinkRepository.java`
- M `src/main/java/com/acme/shortener/service/LinkService.java`
- M `src/main/java/com/acme/shortener/web/LinkController.java`
- M `src/main/java/com/acme/shortener/web/dto/CreateLinkRequest.java`
- M `src/main/java/com/acme/shortener/web/dto/LinkResponse.java`
- M `src/test/java/com/acme/shortener/LinkApiIntegrationTest.java`

## 11. Reliability metrics

| Metric | Value |
|---|---|
| stageExecutions | 14 |
| stageSuccesses | 11 |
| successRate | 0.786 |
| failedAttempts | 1 |
| retries | 1 |
| fallbacks | 0 |
| rollbacks | 0 |
| policyBlocks | 1 |
| replans | 2 |
| approvalsRequested | 6 |
| approvalsGranted | 5 |
| approvalsRejected | 0 |
| amendments | 1 |
| safeStops | 0 |
| incidentsRecovered | 1 |
| mttrMillis | 5940 |
| endToEndMillis | 20900 |
| activeMillis | 20891 |
| humanWaitMillis | 55 |

## 12. Lineage (artifact versions and what they were derived from)

| Artifact | v | Producer | Hash | Derived from |
|---|---|---|---|---|
| spec | 1 | requirements | `3a48c49e5bf7` | - |
| spec | 2 | requirements | `cca1ecdc310e` | - |
| approval.requirements | 1 | human:priya.pm | `32aa82945b21` | stage-output@74c158f778f0 |
| approval.requirements | 2 | human:priya.pm | `41a9d7bb5457` | stage-output@4898b9349086 |
| impact | 1 | impact | `e78594975fc0` | spec@3a48c49e5bf7 |
| impact | 2 | impact | `e78594975fc0` | spec@cca1ecdc310e |
| design | 1 | design | `2dc730dffcd5` | impact@e78594975fc0, spec@3a48c49e5bf7 |
| design | 2 | design | `3222df031028` | impact@e78594975fc0, spec@cca1ecdc310e |
| approval.design | 1 | human:marcus.techlead | `c664181db81a` | stage-output@7c7c3690a52b |
| approval.design | 2 | human:marcus.techlead | `9dc22bc9d672` | stage-output@9ca21e7c805b |
| testPlan | 1 | test-plan | `f27b0dc67ffd` | impact@e78594975fc0, spec@cca1ecdc310e |
| workspace | 1 | implement | `3199f68abbb6` | testPlan@f27b0dc67ffd, spec@cca1ecdc310e, design@3222df031028, impact@e78594975fc0 |
| workspace | 2 | docs | `ca32f042d77d` | implementation@2e4e8166d0d3, spec@cca1ecdc310e, design@3222df031028, testPlan@f27b0dc67ffd, impact@e78594975fc0, workspace@3199f68abbb6 |
| implementation | 1 | implement | `2e4e8166d0d3` | testPlan@f27b0dc67ffd, spec@cca1ecdc310e, design@3222df031028, impact@e78594975fc0 |
| approval.implement | 1 | human:dana.dba | `592bc0eb7433` | stage-output@79c83621e313 |
| securityReport | 1 | security | `96431c9a8668` | implementation@2e4e8166d0d3, spec@cca1ecdc310e, design@3222df031028, testPlan@f27b0dc67ffd, impact@e78594975fc0, workspace@3199f68abbb6 |
| docs | 1 | docs | `da0a0d710663` | implementation@2e4e8166d0d3, spec@cca1ecdc310e, design@3222df031028, testPlan@f27b0dc67ffd, impact@e78594975fc0, workspace@3199f68abbb6 |
| testReport | 1 | verify | `6f2192d9e549` | implementation@2e4e8166d0d3, spec@cca1ecdc310e, design@3222df031028, testPlan@f27b0dc67ffd, impact@e78594975fc0, workspace@3199f68abbb6 |
| releaseReadiness | 1 | release | `4284183c9b2b` | securityReport@96431c9a8668, docs@da0a0d710663, testPlan@f27b0dc67ffd, testReport@6f2192d9e549, spec@cca1ecdc310e, design@3222df031028, impact@e78594975fc0, implementation@2e4e8166d0d3, workspace@ca32f042d77d |
| approval.release | 1 | human:sam.release | `93976d691c91` | stage-output@3be7571f6233 |
