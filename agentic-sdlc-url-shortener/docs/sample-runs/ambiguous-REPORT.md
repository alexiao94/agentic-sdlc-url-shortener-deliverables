> Recorded run (offline replay); local paths made relative.

# Engineering report: v1.2 - "make links safer and give marketing better insight"

| | |
|---|---|
| Run | `ambiguous-20261221-192608-5b4a` |
| Scenario | ambiguous (ambiguous) |
| Outcome | **COMPLETED** |
| Target | `shortener-service` |
| Stage executions | 12 |
| Audit chain | verified (88 events) |

## 1. Requirement and interpretation

> From the marketing lead: our short links feel unsafe to some customers, and we need better insight into
> how our campaigns perform. Please improve the shortener.

Ambiguity score: 0.67. Vague terms found: *feel* (subjective perception, not a testable property); *unsafe* (the threat is not identified); *some* (unbounded quantity); *better* (comparative with no baseline or measure); *insight* (which questions must the data answer, for whom?); *improve* (no definition of done); 

Clarifications answered by a human: `{"Q1-unsafe":"denylist","Q2-insight":"utm"}`

| ID | Type | Requirement | Acceptance criteria |
|---|---|---|---|
| REQ-24 | compatibility | All v1.1 behaviour and API fields stay unchanged; new stats fields are additive. | All existing API and expiry tests still pass |
| REQ-20 | security | Operators can block a destination domain (and its subdomains) through the API. | Creating a link to a blocked domain returns 422 unsafe_destination<br>Invalid domain names are rejected with 422 |
| REQ-21 | security | Existing links to a newly blocked domain stop redirecting; unblocking restores them. | GET /{code} returns 403 destination_blocked while the domain is blocked |
| REQ-22 | functional | Clicks carrying UTM parameters on the short link are attributed to source, medium and campaign. | GET /api/v1/links/{code}/stats returns campaigns with clicks per (source, medium, campaign) |
| REQ-23 | security | UTM values are untrusted input; they are normalised to [a-z0-9._-] and capped at 100 characters. | Script tags and oversized values are neutralised before storage |

**Non-functional requirements**

- NFR-7: Denylist check on the redirect path (target: in-memory lookup, no database query per redirect)
- NFR-2: No personal data at rest (unchanged) (target: no IP, user agent or full referrer stored)


**Assumptions**

- 'Unsafe' refers to phishing reports about links pointing to malicious sites (per the marketing lead's answer).
- Campaign parameters are put on the short link by marketing; they are not forwarded to the destination.


**Out of scope**

- Interstitial warning pages
- Third-party reputation services
- Geographic analytics (needs a privacy review first)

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
  clarification{{"clarification<br/><i>clarifier</i><br/>SUCCEEDED"}}
  clarification --> requirements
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
| clarification | clarifier |  | SUCCEEDED | 1 | no |
| requirements | requirements-analyst | clarification | SUCCEEDED | 2 | no |
| impact | impact-analyzer | requirements | SUCCEEDED | 1 | no |
| design | architect | impact | SUCCEEDED | 1 | no |
| test-plan | test-planner | impact | SUCCEEDED | 1 | no |
| implement | implementer | design, test-plan | SUCCEEDED | 2 | no |
| verify | test-engineer | implement | SUCCEEDED | 1 | no |
| security | security-reviewer | implement | SUCCEEDED | 1 | no |
| docs | tech-writer | implement | SUCCEEDED | 1 | no |
| release | release-manager | verify, security, docs | SUCCEEDED | 1 | no |

## 3. Timeline

| # | Time | Stage | Actor | Event | Detail |
|---|---|---|---|---|---|
| 2 | 01:26:08 |  | system | run.started | {"graph":["requirements","impact","design","test-plan","implement","verify","security","docs","release"],"scenario":"ambiguous"} |
| 3 | 01:26:08 | requirements | agent:requirements-analyst | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{},"execution":1} |
| 6 | 01:26:08 | requirements | system | gate.exit_failed | {"failures":["spec_complete: spec has no requirements","no_open_questions: 2 open clarification question(s)"],"gates":["spec_complete","no_open_questions"]} |
| 7 | 01:26:08 | requirements | system | replan.inserted | {"agent":"clarifier","reason":["spec_complete: spec has no requirements","no_open_questions: 2 open clarification question(s)"],"inserted":"clarification","graph":["clarification","requirements","impact","design","tes... |
| 8 | 01:26:08 | clarification | agent:clarifier | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{},"execution":1} |
| 12 | 01:26:08 | clarification | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 13 | 01:26:08 | clarification | human:lena.marketing | approval.approve | {"decision":"APPROVE","comment":"Phishing complaints are the trigger, so a denylist we control. Campaign split matters more than geography.","reasons":["stage requires sign-off"],"answers":{"Q2-insight":"utm","Q1-unsa... |
| 14 | 01:26:08 | clarification | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"264166832eb3a3c7fcea1bedab9beb794a357b80d6b4c334a72a16b003274418"} |
| 15 | 01:26:08 | requirements | agent:requirements-analyst | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"},"execution":2} |
| 21 | 01:26:08 | requirements | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 22 | 01:26:08 | requirements | human:priya.pm | approval.approve | {"decision":"APPROVE","comment":"Spec reflects Lena's answers; geo and interstitials deferred.","reasons":["stage requires sign-off"]} |
| 23 | 01:26:08 | requirements | system | stage.recovered | {"recoveryMillis":112} |
| 24 | 01:26:08 | requirements | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"1586658cfc550f8ad91a42a2363eba88d23f25c34a64a90bc602302b5e960d16"} |
| 25 | 01:26:08 | impact | agent:impact-analyzer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 30 | 01:26:08 | impact | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"1cd527537669d59408f973e98c9c32f9a4290ecb3b0108afc1258db85823827e"} |
| 31 | 01:26:08 | design | agent:architect | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 32 | 01:26:09 | test-plan | agent:test-planner | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 39 | 01:26:09 | design | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 40 | 01:26:09 | design | human:marcus.techlead | approval.approve | {"decision":"APPROVE","comment":"In-memory denylist is fine for one instance; ticket opened for refresh across instances.","reasons":["stage requires sign-off"]} |
| 41 | 01:26:09 | design | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"4376aaf3d767ff8b527adcd74f77a2e0242df77431aadcd71c4102b171ea3f47"} |
| 46 | 01:26:09 | test-plan | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"5ba6f23417f6a94e42500784ed704ef3c635fa58e8b9c335a05ca116a0600c7c"} |
| 47 | 01:26:09 | implement | agent:implementer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 50 | 01:26:09 | implement | policy | change.blocked | {"findings":["[BLOCK] CMP-001 src/main/resources/db/migration/V3__campaigns_and_denylist.sql:4 - Schema stores personal data (raw IP, user agent, e-mail, phone, full referrer)"]} |
| 51 | 01:26:09 | implement | system | stage.attempt_failed | {"attempt":1,"reason":"change blocked by policy: [[BLOCK] CMP-001 src/main/resources/db/migration/V3__campaigns_and_denylist.sql:4 - Schema stores personal data (raw IP, user agent, e-mail, phone, full referrer)]"} |
| 52 | 01:26:09 | implement | system | retry.scheduled | {"nextAttempt":2,"backoffMillis":200} |
| 53 | 01:26:09 | implement | agent:implementer | stage.started | {"feedback":["change blocked by policy: [[BLOCK] CMP-001 src/main/resources/db/migration/V3__campaigns_and_denylist.sql:4 - Schema stores personal data (raw IP, user agent, e-mail, phone, full referrer)]"],"fallback":... |
| 60 | 01:26:14 | implement | system | approval.requested | {"reasons":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources/db/migration/V3__campaigns_and_denylist.sql - New schema migration: requires DBA/owner approval"]} |
| 61 | 01:26:14 | implement | human:dana.dba | approval.approve | {"decision":"APPROVE","comment":"V3 additive; utm columns bounded at 100 chars; no personal data.","reasons":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources/db/migration... |
| 62 | 01:26:14 | implement | system | stage.recovered | {"recoveryMillis":5787} |
| 63 | 01:26:14 | implement | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"75f81fb739af41502711ffcb6d4a7b48583bc3f5ff9eaeed88718e25fafea1ff"} |
| 64 | 01:26:14 | verify | agent:test-engineer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 65 | 01:26:14 | security | agent:security-reviewer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 66 | 01:26:14 | docs | agent:tech-writer | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 70 | 01:26:14 | security | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"1dc733f3af6d4834545b756f5949653b33cfed9d3466e00680c7b66f158c0a61"} |
| 75 | 01:26:15 | docs | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"e5118211fe7021d6753b7f712370b8338817ec6f9e223ca363e2c49ad8cfaba3"} |
| 79 | 01:26:29 | verify | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"576b0820f37e0990b3a0afc512370dfdc64be00756de5af77340bf215ce9362c"} |
| 80 | 01:26:29 | release | agent:release-manager | stage.started | {"feedback":[],"fallback":false,"attempt":1,"inputs":{"spec":"35e4b48a4494bdfc30a011aaaca53e6b32dffe660ea0d5c0666525edb4f1661b","clarificationRequest":"89397c1312977837e6e5e012eb4773f096870a1b72c90f5068f9e45b62e3578c"... |
| 84 | 01:26:29 | release | system | approval.requested | {"reasons":["stage requires sign-off"]} |
| 85 | 01:26:29 | release | human:sam.release | approval.approve | {"decision":"APPROVE","comment":"Promote v1.2.0.","reasons":["stage requires sign-off"]} |
| 86 | 01:26:29 | release | system | release.promoted | {"target":"shortener-service","fromTree":"3a0ce9f08821d1e5c11fc94a9750956df49c2ef8e32978e4daf01f2e1ce87049","toTree":"020d4efe4eaf37e665bb71ea75b925346dd87a286e22491... |
| 87 | 01:26:29 | release | system | stage.succeeded | {"changedSinceLastSuccess":false,"outputHash":"c8be0f4253df906ad17a1b3d9e0c3cb1057480d3ee2780b79873f88f7e345430"} |
| 88 | 01:26:29 |  | system | run.completed | {"stageStatus":{"requirements":"SUCCEEDED","impact":"SUCCEEDED","design":"SUCCEEDED","test-plan":"SUCCEEDED","implement":"SUCCEEDED","verify":"SUCCEEDED","security":"SUCCEEDED","docs":"SUCCEEDED","release":"SUCCEEDED"... |

## 4. Decisions (with alternatives considered)

- **What does 'links feel unsafe' refer to, and what should the service do about it?**: Block known-bad destination domains with an operator-managed denylist (new and existing links). _chosen by the product owner at the clarification checkpoint_ Rejected: Show a warning page with the destination before redirecting; Check destinations against Google Safe Browsing (agent:requirements-analyst, requirements)
- **Which questions should 'better insight' answer?**: Which channel/campaign drove each click (utm_source / utm_medium / utm_campaign on the short link). _chosen by the product owner at the clarification checkpoint_ Rejected: Clicks by country; CSV export of the raw click log (agent:requirements-analyst, requirements)
- **Change risk classification**: HIGH. _risk HIGH: impact reaches layers [domain, repository, service, web] and tables [clicks, links] and public endpoints_ Rejected: LOW; MEDIUM; HIGH (agent:impact-analyzer, impact)
- **Where the denylist is checked**: At creation and on every redirect. _Phishing domains are usually reported after links were shared; checking only at creation would leave them live_ Rejected: Creation only; Periodic job disabling matching links (lag, irreversible) (agent:architect, design)
- **Denylist storage**: Table plus in-memory set, updated on change. _Redirect path stays a hash lookup; the table is the source of truth across restarts_ Rejected: Query per redirect; Config file (needs a deploy to block a domain) (agent:architect, design)
- **UTM storage**: Normalised, length-capped columns on clicks. _Grouped queries stay simple; normalisation removes injection and cardinality blow-ups from case and spaces_ Rejected: JSON blob of all query params (unbounded, may capture personal data) (agent:architect, design)
- **Test strategy**: integration tests through the HTTP API on a real database, unit tests for pure logic. _acceptance criteria are phrased as HTTP behaviour; mocking the database would hide SQL and migration defects_ Rejected: mock-based controller tests only; end-to-end tests against a deployed instance (agent:test-planner, test-plan)
- **Geo insight**: Not implemented; no IP column. _CMP-001 blocked attempt 1, and the product owner chose UTM attribution, not geography_ Rejected: Store IP for later geolocation (personal data at rest) (agent:implementer, implement)

## 5. Human oversight

| Stage | Who | Decision | Comment | Why a human was needed |
|---|---|---|---|---|
| clarification | lena.marketing | APPROVE | Phishing complaints are the trigger, so a denylist we control. Campaign split matters more than geography. | stage requires sign-off |
| requirements | priya.pm | APPROVE | Spec reflects Lena's answers; geo and interstitials deferred. | stage requires sign-off |
| design | marcus.techlead | APPROVE | In-memory denylist is fine for one instance; ticket opened for refresh across instances. | stage requires sign-off |
| implement | dana.dba | APPROVE | V3 additive; utm columns bounded at 100 chars; no personal data. | [APPROVAL] CC-003 pom.xml - Build or dependency change; [APPROVAL] CC-002 src/main/resources/db/migration/V3__campaigns_and_denylist.sql - New schema migration: requires DBA/owner approval |
| release | sam.release | APPROVE | Promote v1.2.0. | stage requires sign-off |

## 6. Governance: policy findings and control actions

- `policy.evaluated` implement: {"findings":["[APPROVAL] CC-002 src/main/resources/db/migration/V3__campaigns_and_denylist.sql - New schema migration: requires DBA/owner approval","[BLOCK] CMP-001 src/main/resources/db/migration/V3__campaigns_and_de...
- `change.blocked` implement: {"findings":["[BLOCK] CMP-001 src/main/resources/db/migration/V3__campaigns_and_denylist.sql:4 - Schema stores personal data (raw IP, user agent, e-mail, phone, full referrer)"]}
- `policy.evaluated` implement: {"findings":["[APPROVAL] CC-003 pom.xml - Build or dependency change","[APPROVAL] CC-002 src/main/resources/db/migration/V3__campaigns_and_denylist.sql - New schema migration: requires DBA/owner approval"]}

## 7. Codebase impact analysis

risk HIGH: impact reaches layers [domain, repository, service, web] and tables [clicks, links] and public endpoints

| Class | Layer | Why |
|---|---|---|
| Link | domain | seed |
| LinkStats | domain | seed |
| LinkRepository | repository | seed |
| ClickAnonymizer | service | seed |
| ClickRecorder | service | seed |
| LinkService | service | seed |
| LinkController | web | seed |
| RedirectController | web | seed |
| LinkResponse | web | seed |

**Data flows**

- LinkController -> LinkService -> LinkRepository
- LinkController -> TokenBucketRateLimiter
- RedirectController -> ClickRecorder -> LinkRepository
- RedirectController -> LinkService -> LinkRepository

Endpoints: ["DELETE /api/v1/links/{code}","GET /api/v1/links/{code}","GET /api/v1/links/{code}/stats","GET /{code}","POST /api/v1/links"]. Tables: ["clicks","links"]. Tests to re-run: ["LinkApiIntegrationTest","LinkExpiryIntegrationTest","SecurityIntegrationTest","UnitTests"]

## 8. Validation evidence

Tests: **48/48 passed**, 0 failed.

| Requirement | Verified | Tests |
|---|---|---|
| REQ-24 | yes | LinkApiIntegrationTest#redirectIsCountedInStats, LinkExpiryIntegrationTest#linkStopsRedirectingAfterExpiry, SecurityIntegrationTest#apiKeyRequiredForManagementButNotForRedirects |
| REQ-20 | yes | CampaignAndDenylistIntegrationTest#blockedDomainIsRejectedAtCreation, CampaignAndDenylistIntegrationTest#invalidDomainIsRejected |
| REQ-21 | yes | CampaignAndDenylistIntegrationTest#existingLinksStopRedirectingWhenTheirDomainIsBlocked |
| REQ-22 | yes | CampaignAndDenylistIntegrationTest#clicksAreAttributedToCampaigns |
| REQ-23 | yes | CampaignAndDenylistIntegrationTest#utmValuesAreSanitisedAndCapped |

Security and compliance review: 41 files, 0 blocking finding(s).

| Readiness check | Result | Detail |
|---|---|---|
| requirements-clear | pass | no open clarification questions |
| design-covers-requirements | pass | uncovered: [] |
| tests-green | pass | 48/48 passed |
| requirements-verified | pass | unverified: [] |
| security-clean | pass | 0 blocking finding(s) |
| docs-generated | pass | docs/API.md, docs/CHANGELOG.md |
| has-changes | pass | 16 file(s) changed |
| schema-change-approved | pass | new migration; owner approval recorded |
| version-bumped | pass | 1.1.0 -> 1.2.0 |

Rollback plan: Schema migrations are additive (new nullable columns), so the previous version runs against the new schema: roll back by redeploying 1.1.0; no down-migration needed.

## 9. Risks and trade-offs

| Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|
| Denylist not refreshed on other instances | medium | high | Single instance today; periodic reload or pub/sub before scale-out (ticket) |
| UTM cardinality explosion from arbitrary values | medium | low | Normalisation + 100-char cap; stats query limited per link |
| Marketing expected geo data as well | medium | low | Recorded as out of scope with the privacy reason; revisit after a privacy review |

## 10. Change set

16 file(s), +404 / -11 lines. Full diff: `changes.patch`.

- A `src/main/java/com/acme/shortener/domain/Campaign.java`
- A `src/main/java/com/acme/shortener/repository/BlockedDomainRepository.java`
- A `src/main/java/com/acme/shortener/service/BlockedDomainService.java`
- A `src/main/java/com/acme/shortener/web/BlockedDomainController.java`
- A `src/main/resources/db/migration/V3__campaigns_and_denylist.sql`
- A `src/test/java/com/acme/shortener/CampaignAndDenylistIntegrationTest.java`
- M `docs/API.md`
- M `docs/CHANGELOG.md`
- M `pom.xml`
- M `src/main/java/com/acme/shortener/domain/LinkStats.java`
- M `src/main/java/com/acme/shortener/error/ShortenerException.java`
- M `src/main/java/com/acme/shortener/repository/LinkRepository.java`
- M `src/main/java/com/acme/shortener/service/ClickRecorder.java`
- M `src/main/java/com/acme/shortener/service/LinkService.java`
- M `src/main/java/com/acme/shortener/web/RedirectController.java`
- M `src/test/java/com/acme/shortener/LinkApiIntegrationTest.java`

## 11. Reliability metrics

| Metric | Value |
|---|---|
| stageExecutions | 12 |
| stageSuccesses | 10 |
| successRate | 0.833 |
| failedAttempts | 1 |
| retries | 1 |
| fallbacks | 0 |
| rollbacks | 0 |
| policyBlocks | 1 |
| replans | 1 |
| approvalsRequested | 5 |
| approvalsGranted | 5 |
| approvalsRejected | 0 |
| amendments | 0 |
| safeStops | 0 |
| incidentsRecovered | 2 |
| mttrMillis | 2949 |
| endToEndMillis | 21018 |
| activeMillis | 21014 |
| humanWaitMillis | 51 |

## 12. Lineage (artifact versions and what they were derived from)

| Artifact | v | Producer | Hash | Derived from |
|---|---|---|---|---|
| spec | 1 | requirements | `805236677ba5` | - |
| spec | 2 | requirements | `35e4b48a4494` | clarificationRequest@89397c131297 |
| clarificationRequest | 1 | clarification | `89397c131297` | - |
| approval.clarification | 1 | human:lena.marketing | `d5fc3e9cef04` | stage-output@264166832eb3 |
| approval.requirements | 1 | human:priya.pm | `5e0210dd3ebb` | stage-output@1586658cfc55 |
| impact | 1 | impact | `dcb1dfdb9ecd` | clarificationRequest@89397c131297, spec@35e4b48a4494 |
| design | 1 | design | `8b3aabf37aaf` | clarificationRequest@89397c131297, spec@35e4b48a4494, impact@dcb1dfdb9ecd |
| approval.design | 1 | human:marcus.techlead | `08beb0ea0e0b` | stage-output@4376aaf3d767 |
| testPlan | 1 | test-plan | `b5333d6de7bb` | clarificationRequest@89397c131297, spec@35e4b48a4494, impact@dcb1dfdb9ecd |
| workspace | 1 | implement | `4375ec945317` | spec@35e4b48a4494, testPlan@b5333d6de7bb, clarificationRequest@89397c131297, impact@dcb1dfdb9ecd, design@8b3aabf37aaf |
| workspace | 2 | docs | `5b498e91517a` | impact@dcb1dfdb9ecd, clarificationRequest@89397c131297, spec@35e4b48a4494, workspace@4375ec945317, testPlan@b5333d6de7bb, design@8b3aabf37aaf, implementation@8738c369a1a5 |
| implementation | 1 | implement | `8738c369a1a5` | spec@35e4b48a4494, testPlan@b5333d6de7bb, clarificationRequest@89397c131297, impact@dcb1dfdb9ecd, design@8b3aabf37aaf |
| approval.implement | 1 | human:dana.dba | `a91790ef255b` | stage-output@75f81fb739af |
| securityReport | 1 | security | `7df321e7f4b0` | impact@dcb1dfdb9ecd, clarificationRequest@89397c131297, spec@35e4b48a4494, workspace@4375ec945317, testPlan@b5333d6de7bb, design@8b3aabf37aaf, implementation@8738c369a1a5 |
| docs | 1 | docs | `f3fe77b04758` | impact@dcb1dfdb9ecd, clarificationRequest@89397c131297, spec@35e4b48a4494, workspace@4375ec945317, testPlan@b5333d6de7bb, design@8b3aabf37aaf, implementation@8738c369a1a5 |
| testReport | 1 | verify | `377fa452b52c` | impact@dcb1dfdb9ecd, clarificationRequest@89397c131297, spec@35e4b48a4494, workspace@4375ec945317, testPlan@b5333d6de7bb, design@8b3aabf37aaf, implementation@8738c369a1a5 |
| releaseReadiness | 1 | release | `078b645b740b` | docs@f3fe77b04758, implementation@8738c369a1a5, workspace@5b498e91517a, spec@35e4b48a4494, testReport@377fa452b52c, testPlan@b5333d6de7bb, clarificationRequest@89397c131297, impact@dcb1dfdb9ecd, design@8b3aabf37aaf, securityReport@7df321e7f4b0 |
| approval.release | 1 | human:sam.release | `bc16880b8b3c` | stage-output@c8be0f4253df |
