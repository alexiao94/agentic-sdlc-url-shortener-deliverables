# Engineering conventions: shortener-service

Owned by the product team. Every model-backed design and implementation stage receives this file
verbatim, and its SHA-256 is recorded in the audit log with each agent output. Change it through
review like code. The stack below was verified to build and pass its tests together.

## Project

- Java 21, Maven, parent `org.springframework.boot:spring-boot-starter-parent:4.2.1`;
  groupId `com.acme`, artifactId `shortener-service`, base package `com.acme.shortener`.
- Packages: `web` (controllers, filters, DTOs), `service`, `repository`, `domain` (records),
  `config`, `security`, `error`.
- The service is stateless and runs as several instances behind a load balancer. Nothing that must
  be correct may depend on per-process state: shared state lives in PostgreSQL or Redis.
- Bump the project `<version>` (minor for features, patch for fixes) when changing an existing service.

## Allowed dependencies

Anything else needs human approval (policy CC-006). Versions come from the Spring Boot parent unless
given here.

- `spring-boot-starter-webmvc`, `spring-boot-starter-jdbc`, `spring-boot-starter-validation`,
  `spring-boot-starter-flyway`, `spring-boot-starter-data-redis`, `spring-boot-starter-security`,
  `spring-boot-starter-actuator`
- `org.flywaydb:flyway-database-postgresql`, `org.postgresql:postgresql` (runtime),
  `io.micrometer:micrometer-registry-prometheus`
- `org.springdoc:springdoc-openapi-starter-webmvc-ui` version `3.3.0`
- Test scope: `spring-boot-starter-test`, `org.springframework.security:spring-security-test`,
  `spring-boot-testcontainers`, `org.testcontainers:testcontainers-postgresql`,
  `org.testcontainers:testcontainers-junit-jupiter`

## Persistence (PostgreSQL 17)

- `JdbcTemplate` or `NamedParameterJdbcTemplate` with bind parameters only; never build SQL by
  concatenation.
- Flyway migrations in `src/main/resources/db/migration`. NEVER edit an existing migration; add
  `V<next>__description.sql`. Changes to an existing schema must be additive and nullable, so the
  previous version can still run against it during a rolling deploy.
- Enforce invariants in the schema: primary keys, foreign keys, unique and check constraints. Every
  query path has an index. Timestamps are `TIMESTAMP WITH TIME ZONE`.
- Resolve races with constraints, not check-then-act: e.g. retry code generation on
  `DuplicateKeyException`.
- Connections use Spring Boot's standard properties (`spring.datasource.*`), so deployments set
  `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`.

## Redis 7

- Connections use `spring.data.redis.*` (deployments set `SPRING_DATA_REDIS_HOST`,
  `SPRING_DATA_REDIS_PORT`). Set a command timeout (`spring.data.redis.timeout`, e.g. 250ms).
- Redirect cache: only what a redirect needs, with a TTL; evicted on every write that changes the
  outcome of a redirect (disable, expiry, destination, block list).
- Rate limiting is shared across instances and atomic (a single Lua script per decision).
- Click events go to a Redis Stream and are written to PostgreSQL in batches by a consumer group:
  at-least-once delivery, idempotent inserts (unique event id, `ON CONFLICT DO NOTHING`), and the
  stream is capped (`MAXLEN ~`).
- A Redis failure must never fail a redirect: fall back to PostgreSQL, let the rate limiter fail
  open, count the failure in a metric, and log it without personal data.

## Security

- Spring Security, stateless (no sessions, CSRF disabled for the API). Protect the management API in the
  `SecurityFilterChain` bean with `requestMatchers("/api/**").authenticated()` (or a role check); the
  security review verifies that `/api/**` requires authentication.
- The management API (`/api/**`) requires an API key in the `X-API-Key` header. Keys are stored only as
  SHA-256 hashes and are never logged. Each key has an owner and a role (`CLIENT` or `OPERATOR`).
- A link belongs to the owner of the key that created it. Acting on another owner's link returns
  `404`, so existence is not revealed. Operator-only endpoints return `403` to other roles.
- Public: `GET /{code}`, `/actuator/health/**`, `/v3/api-docs/**`, `/swagger-ui/**`, and the web
  interface's pages and assets (see Web interface).
  `/actuator/prometheus` requires an `OPERATOR` key.
- The first operator key comes from `shortener.bootstrap-api-key` (env `SHORTENER_BOOTSTRAP_API_KEY`):
  stored hashed at startup when no keys exist yet.
- Redirects are `302` with `Cache-Control: no-store` (a `301` is cached by browsers, which defeats
  analytics and disabling). Only `http` and `https` destinations.
- Randomness for codes and keys: `java.security.SecureRandom` only.

## Configuration

- Typed `@ConfigurationProperties` with prefix `shortener` (env overrides, e.g.
  `SHORTENER_BASE_URL`, `SHORTENER_ANALYTICS_SECRET`).
- Secrets have no defaults in `application.yml`: the service refuses to start without
  `shortener.analytics-secret`. Only `application-test.yml` may contain test values.
- `server.shutdown: graceful`; explicit Hikari pool size and connection timeout.

## Errors and API

- REST under `/api/v1`, JSON. One error envelope `{"error":{"code","message"}}` from
  `ShortenerException` subclasses and a `@RestControllerAdvice`; security errors (401, 403) use the
  same envelope.
- Validate every `@RequestBody` with `@Valid`.
- The OpenAPI document at `/v3/api-docs` (springdoc) describes every endpoint.

## Web interface

Only when the approved spec puts a web surface in scope; otherwise build none.

- Static pages under `src/main/resources/static/`: `index.html` at `/`, other pages and assets under
  `/ui/**` (`/ui/assets/app.css`, `/ui/assets/app.js`, ...). No server-side templates, no Node build,
  no CDN or third-party scripts, fonts or images: everything ships in the jar.
- Pages call the service's own JSON API with `fetch`; all rules stay in the API, which the tests cover.
  A page that needs an API key asks for it in a password field and keeps it in `sessionStorage` only;
  never put it in a URL, a cookie or `localStorage`.
- Render user-supplied values (target URLs, aliases, referrers) with `textContent`, never `innerHTML`.
  Show target URLs as text, not as clickable links on the stats page.
- Security headers on the web interface's pages and assets (not Swagger UI, which needs inline code): a `Content-Security-Policy` of `default-src 'self'; script-src 'self';
  style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none';
  form-action 'self'` (so no inline scripts, styles or event handlers), plus `X-Content-Type-Options:
  nosniff` and `Referrer-Policy: no-referrer`.
- Public: `/`, `/index.html`, `/ui/**`. Reserve `ui` as an alias so a short code cannot shadow a page.
- Accessible and responsive: semantic HTML, a `<label>` for every input, visible focus, errors announced
  with `role="alert"`, usable from 360 px wide, contrast at WCAG AA.
- Tests: MockMvc checks that each page and asset is served without a key, with the headers above; the
  behaviour behind the pages is tested through the API.

## Observability

- `management.endpoint.health.probes.enabled: true`: liveness at `/actuator/health/liveness`,
  readiness at `/actuator/health/readiness` including the database and Redis.
- Expose `health,info,prometheus`. Metrics at least: redirect latency (timer), cache hits and misses,
  rate-limited requests, click events published, failed and written.
- Structured JSON logs: `logging.structured.format.console: ecs`.

## Privacy

- Never store or log raw IP addresses, user agents, e-mails or full referrer URLs. Visitors are
  counted by HMAC(analytics secret, IP, user agent, day); only the referrer host is kept.

## Tests

- JUnit 5, AssertJ, MockMvc built with
  `MockMvcBuilders.webAppContextSetup(context).apply(SecurityMockMvcConfigurers.springSecurity()).build()`
  so security filters run (no `@AutoConfigureMockMvc`).
- Integration tests run against real PostgreSQL and Redis with Testcontainers 2. Define the containers
  once in a `@TestConfiguration(proxyBeanMethods = false)` class imported by every `@SpringBootTest`,
  so the cached Spring context reuses them:

  ```java
  @Bean @ServiceConnection
  PostgreSQLContainer postgres() { return new PostgreSQLContainer("postgres:17-alpine"); }

  @Bean @ServiceConnection(name = "redis")
  GenericContainer<?> redis() { return new GenericContainer<>("redis:7-alpine").withExposedPorts(6379); }
  ```

  Imports: `org.testcontainers.postgresql.PostgreSQLContainer` (Testcontainers 2; not
  `org.testcontainers.containers.PostgreSQLContainer`), `org.testcontainers.containers.GenericContainer`,
  `org.springframework.boot.testcontainers.service.connection.ServiceConnection`.
  Profile `test` with `src/test/resources/application-test.yml`. Running the tests needs Docker.
- Unit tests for pure logic (code generation, anonymisation, validation).
- Every requirement has at least one test. Never delete, weaken or `@Disabled` an existing test; when
  you change behaviour that existing tests assert, update those tests in the same change.

## Spring Boot 4 specifics

- Jackson 3: package `tools.jackson`; annotations stay `com.fasterxml.jackson.annotation`.
- `HttpStatus.UNPROCESSABLE_CONTENT` (not `UNPROCESSABLE_ENTITY`).
