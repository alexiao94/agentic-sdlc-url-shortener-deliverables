# Changelog

## 0.4.4 (2026-12-24) - Refactor the web layer, with no change in behaviour:

- REQ-1: Provide one component that computes the HMAC-SHA256 of the client address, keyed with "ratelimit|" + the analytics secret. RateLimitFilter, WebLoginController and WebRegistrationController must all use it, and none may keep its own copy.
- REQ-2: The Redis rate-limit keys must stay byte-for-byte identical to the pre-refactor keys, so existing counters stay valid after deploy.
- REQ-3: Split WebPages.java by concern into smaller classes: HTML escaping, page layout, per-page rendering (sign-in, registration, password, links, analytics, error pages) and building HTTP responses.
- REQ-4: Every page's HTML and every HTTP response (status, headers, content type, body) must stay byte-identical to the pre-refactor output.
- REQ-5: The refactor must change nothing visible to API clients or operators: same HTTP API, configuration, dependencies and database.

## 0.4.3 (2026-12-24) - There's a bug where when going to /app or / endpoint is not redirecting to the homepage...

- REQ-1: A GET request to / redirects the visitor to the homepage.
- REQ-2: A GET request to /app redirects the visitor to the homepage.
- REQ-3: The homepage redirects work for anonymous visitors and do not break existing routes.

## 0.4.2 (2026-12-24) - one of the tests in the CI failed:   WebLoginLatencyIT.p95OfSignInsAtTwentyPerSecondIsB...

- REQ-1: Separate the WebLoginLatencyIT load test from the default build: it stays unchanged in behaviour, is tagged @Tag("load"), is excluded from mvn verify, and runs under mvn verify -Pload.
- REQ-2: Add a CI-safe test proving every sign-in performs exactly one bcrypt comparison at cost 12, counted with the password.hash.compute timer.
- REQ-3: Add a CI-safe test checking that 20 sign-ins made one at a time each complete in under 1,500 ms.
- REQ-4: README.md explains how to run the load test and the hardware it needs.
- REQ-5: The docs stage writes a docs/CHANGELOG.md entry naming the cause, the measurements and how to run the load test.
- REQ-6: Remove the startup bcrypt warm-up, which had no measured effect, and keep the timing measurements and bcrypt-max-concurrent setting.
- AMD-1: Do not lower bcrypt cost 12, its minimum of 12, or any rate limit.
- AMD-2: Do not change any file under .github/.

## 0.4.0 (2026-12-24) - Change how people sign in to the web interface. Today, signing in at /app/login asks fo...

- REQ-1: Registration at /app/register accepts an e-mail address and a password, creates the account and shows no API key.
- REQ-2: Registration enforces a password policy.
- REQ-3: Passwords are stored only as a strong one-way hash.
- REQ-4: Sign-in at /app/login asks for e-mail and password and, on success, starts the existing browser session.
- REQ-5: Failed sign-in reveals only that the credentials are wrong.
- REQ-6: Repeated failed sign-ins are rate-limited per account and per client address.
- REQ-7: Signed-in users can sign out.
- REQ-8: Signed-in users can change their password.
- REQ-9: Links and analytics in the web interface work through the user's session and never involve an API key.
- REQ-10: No web page asks for, shows or stores an API key, and the web interface contains no links to the API documentation.
- REQ-11: The HTTP API at /api/** and /swagger-ui are unchanged.
- REQ-12: An operator can issue a single-use, time-limited set-password link for a legacy account.
- REQ-13: A legacy user sets a password through the set-password link and then signs in on the web.
- REQ-14: No default user is created and no password is logged.
- REQ-15: Automated tests cover the new behaviour and README.md describes the new sign-in.

## 0.3.1 (2026-12-24) - Fix two small issues in the released service, with a test for each:

- REQ-1: Requesting the home page (/) redirects to the web interface at /app instead of the API documentation.
- REQ-2: The service does not create a default Spring Security user and does not log a generated security password at startup.
- REQ-3: Documentation reflects the corrected behaviour where it mentions the home page or default credentials.

## 0.3.0 (2026-12-24) - Remove temporary the need for a key to use the shortener

- REQ-1: Provide a public web registration page that people can reach without logging in.
- REQ-2: Successful registration creates a USER-role API key for the registrant and shows it once.
- REQ-3: Validate registration input and reject invalid or duplicate submissions without creating a key.
- REQ-4: Registered users can immediately use the shortener through the web interface and the REST API with their key, without admin privileges.
- REQ-5: API key and login enforcement remain unchanged for all existing endpoints; there is no anonymous use.
- REQ-6: Protect the registration form against cross-site request forgery and automated mass sign-up.
- REQ-7: Document self-service registration and its configuration for users and operators.

## 0.2.0 (2026-12-23) - Make the URL shortener usable by the people it is for: work out who uses it, and add an...

- REQ-1: Browser users can sign in to the web interface with an operator-issued API key, and can sign out.
- REQ-2: Signed-in non-technical staff can create a short link in the browser by entering a target URL, an optional alias and an optional expiry, and are then shown the resulting short URL.
- REQ-3: Signed-in users can view a read-only click analytics page for a link they own.
- REQ-4: The web interface is protected against CSRF, clickjacking and session misuse, and browser sessions do not grant access to the REST API.
- REQ-5: The existing REST API, API-key authentication and redirects keep working unchanged when the web interface is added.
- REQ-6: Operators are given documentation on onboarding browser users and configuring the web interface.

## 0.1.0 (2026-12-23) - Build a URL shortener service with core APIs, analytics and reliability features

- REQ-1: Authenticated clients can create a short link for a target URL. The service generates a unique short code.
- REQ-2: Clients can optionally choose a custom alias as the short code.
- REQ-3: Clients can optionally set an expiry time on a link, after which it no longer redirects.
- REQ-4: The owner of a link can retrieve its details.
- REQ-5: The owner of a link can delete it.
- REQ-6: Anyone can follow a short link via a public redirect endpoint.
- REQ-7: Each successful redirect is recorded as a click with coarse dimensions only.
- REQ-8: Link owners can query aggregated analytics for their links.
- REQ-9: The management API is protected by API keys that are stored securely and can be revoked.
- REQ-10: Requests are rate limited per API key (management API) and per client IP (redirects).
- REQ-11: The service exposes liveness and readiness health checks for the load balancer.
- REQ-12: Redirect serving is decoupled from analytics so that analytics failures never block or fail redirects.
- REQ-13: The service is deployed for single-region high availability with monitoring against the 99.9% redirect SLO.

