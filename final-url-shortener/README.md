# shortener-service

A URL shortener: short links with optional aliases and expiry, a public redirect, click analytics
(referrer host, device and browser class, country; no raw IPs stored), API keys with owner and operator
roles, rate limiting, and a web interface at `/app/` for people who do not write code.

Built and changed by the [agentic SDLC orchestrator](https://github.com/alexiao94/agentic-sdlc-url-shortener):
0.1.0 was its greenfield build, 0.2.0 (the web interface) a brownfield change, 0.3.0 added self-service
registration, 0.3.1 fixed the home page redirect and removed the generated default password, 0.4.0 moved
web sign-in from API keys to e-mail and password, 0.4.2 fixed a sign-in latency test that could not pass in
CI, 0.4.3 made `/` and `/app` redirect to the web interface, and 0.4.4 refactored the web layer with no
change in behaviour. Its changes arrive as pull
requests from orchestrator runs (branches `agent/<run-id>`), each carrying the approved requirements,
design decisions, readiness checks and rollback plan. Review and merge them like any other PR.

## Run it

```bash
cp .env.example .env          # fill in the secrets
docker compose up -d --build  # the service, PostgreSQL and Redis
curl -s localhost:8080/actuator/health/readiness
```

To run a released image instead of this checkout, set `SHORTENER_IMAGE=ghcr.io/alexiao94/shortener-service:<version>`
in `.env`, then `docker compose pull shortener && docker compose up -d`.

### Secrets in `.env`

The service refuses to start without its two secrets: it has no defaults for them. Use long random values,
for example `openssl rand -base64 48` (bash) or the PowerShell line in `.env.example`. Never commit them:
`.env` is git-ignored.

| Variable | What it is for | Can it be changed later? |
|---|---|---|
| `SHORTENER_API_KEY_PEPPER` | A server-side secret mixed into every hash of account data. API keys are stored only as HMAC-SHA-256(pepper, key), and e-mail addresses only as HMAC-SHA-256(`"email\|"` + pepper, address). It lives in configuration, never in the database, so a copy of the database alone cannot be used to check guessed keys or addresses | **No, not once the service is in use.** A new pepper invalidates every API key at once (each must be re-issued) and resets e-mail uniqueness: addresses already registered no longer count as taken |
| `SHORTENER_ANALYTICS_SECRET` | Keys the HMAC of client addresses: the rate-limit keys in Redis and the daily visitor hash in click analytics, so no raw IP is stored | Yes, with side effects: current rate-limit counters start over, and visitors already counted today are counted again |
| `SHORTENER_BOOTSTRAP_API_KEY` | The first operator API key, stored hashed. Use it to issue client keys | It is read only while no API key exists yet; changing it afterwards has no effect |
| `POSTGRES_PASSWORD` | The password of the bundled PostgreSQL container | Only together with the database's own password |

Web sign-in passwords do not use the pepper: they are hashed with bcrypt.

Opening `/` redirects to the web interface at `/app/`. `/app` also redirects there. It does not open the API documentation.

API: [docs/API.md](docs/API.md) and the OpenAPI description at `/v3/api-docs`. Swagger UI is at `/swagger-ui/index.html`
(for developers; the web interface does not link to it).
Configuration: [docs/CONFIGURATION.md](docs/CONFIGURATION.md). Changes: [docs/CHANGELOG.md](docs/CHANGELOG.md).

## Web interface: register, sign in, sign out

People never see or handle an API key in the browser.

- **Register**: open `/app/register`, enter an e-mail address and a password, and submit. The account is
  created and you are sent to the sign-in page. The e-mail is stored only as a one-way hash and the password
  only as a salted bcrypt hash (cost 12).
- **Sign in**: at `/app/login` enter the e-mail address and password. A failed sign-in says only
  "Invalid e-mail or password", whether or not the account exists. After 5 failed attempts for one e-mail, or
  20 failed attempts from one client address, within 15 minutes, further attempts get HTTP 429 with a
  `Retry-After` header (even with the right password) until the window ends.
- **Sign out**: use the "Sign out" button in the page header. It signs the browser out on the server.
- **Change password**: signed in, open "Change password" (`/app/password`), enter the current password and the
  new one twice. All your other browser sessions are signed out; the current one stays signed in. A wrong
  current password counts as a failed attempt towards the limit above.

### Password policy

At least 12 characters and at most 72 bytes in UTF-8 (the bcrypt limit; longer passwords are rejected, not
truncated). The password must not be in the bundled list of common passwords (compared case-insensitively)
and must not equal the e-mail address.

### API keys are for `/api/**` only

API keys, issued by an operator, are for programmatic clients: send the key in the `X-API-Key` header (or as a
bearer token) to `/api/v1`. They do not sign anyone in to the web interface, and a web session cookie never
authenticates `/api/**`. Revoking an account's API key also disables that account's web sign-in.

### Accounts from before 0.4.0 (operators)

Accounts that have an API key but no password cannot sign in on the web until they set one. An operator issues
a single-use link for each such account with an `OPERATOR` key:

```bash
curl -s -X POST -H "X-API-Key: $OPERATOR_KEY" localhost:8080/api/v1/keys/<account-id>/set-password-link
# {"url":"http://.../app/set-password?token=...","expiresAt":"..."}
```

Hand the `url` to the user through a private channel. It is shown once, valid for 24 hours, works once, and a
new link replaces any earlier unused link. The user opens it, types their e-mail address and a password
that meets the policy, and then signs in at `/app/login`; their existing links and analytics are still
there, and the API key keeps working on `/api/**`. The call returns `409` when the account already has a
password and `404` for an unknown account.

## Registration settings

Self-service registration is configured with `shortener.registration.enabled` (default `true`, env
`SHORTENER_REGISTRATION_ENABLED`) and `shortener.registration.rate-limit-per-hour` (default `5` per client
IP, env `SHORTENER_REGISTRATION_RATE_LIMIT_PER_HOUR`). Sign-in limits, bcrypt cost and the set-password link
lifetime are under `shortener.auth.*` ([docs/CONFIGURATION.md](docs/CONFIGURATION.md)).

Behind a load balancer, make sure `server.tomcat.remoteip.internal-proxies` covers it so the remote IP
(`X-Forwarded-For`) is the real client address. Otherwise all users share one per-address sign-in and
registration counter, and 20 failures lock everyone out. Rotating `SHORTENER_API_KEY_PEPPER` resets e-mail
uniqueness and breaks sign-in lookups by e-mail.

## Develop

`mvn verify` runs the unit and integration tests (Docker running: PostgreSQL and Redis via Testcontainers).
`mvn verify` leaves the load test out (JUnit tag `load`), so the default build does not depend on the number
of CPU cores. Two CI-safe sign-in checks run instead: one proves every sign-in does exactly one bcrypt
comparison at cost 12, the other that 20 sequential sign-ins each finish in under 1,500 ms.

### Load test

`WebLoginLatencyIT` signs in 100 times at 20 per second and requires a p95 below 500 ms. Run it with:

```bash
mvn verify -Pload
```

It needs about 8 cores: a bcrypt cost-12 sign-in takes about 400 ms of CPU, so 20 sign-ins per second need
about 8 cores. On a CI runner with 2 cores there was not enough CPU for that rate (CI p95 was 11,523 ms), which
is a capacity limit, not a defect. The bcrypt cost (12, never lower) and the rate limits are unchanged.

| Workflow | What it does |
|---|---|
| [CI](.github/workflows/ci.yml) | Tests, image build and secret scan on every PR and push to `main` |
| [Deploy](.github/workflows/deploy.yml) | On every merge to `main`, publishes `ghcr.io/alexiao94/shortener-service` tagged with the version, `sha-<commit>` and `latest` |
