# Configuration

_Generated from the code: the `@ConfigurationProperties` record(s) and `src/main/resources/application.yml`._ Spring Boot binds each property from the environment variable shown, which overrides `application.yml`.

## Required

The service refuses to start without these. They have no default on purpose: set them in the environment (secrets come from the platform's secret store, never from a file in the repository).

| Property | Environment variable | Type | Constraint |
|---|---|---|---|
| `shortener.analytics-secret` | `SHORTENER_ANALYTICS_SECRET` | String | not blank |
| `shortener.api-key-pepper` | `SHORTENER_API_KEY_PEPPER` | String | not blank |

## Optional

| Property | Environment variable | Type | Default |
|---|---|---|---|
| `shortener.base-url` | `SHORTENER_BASE_URL` | String | `http://localhost:8080` |
| `shortener.bootstrap-api-key` | `SHORTENER_BOOTSTRAP_API_KEY` | String | none |
| `shortener.rate-limit.write-per-minute` | `SHORTENER_RATE_LIMIT_WRITE_PER_MINUTE` | int | `60` |
| `shortener.rate-limit.read-per-minute` | `SHORTENER_RATE_LIMIT_READ_PER_MINUTE` | int | `600` |
| `shortener.rate-limit.redirect-per-minute` | `SHORTENER_RATE_LIMIT_REDIRECT_PER_MINUTE` | int | `300` |
| `shortener.analytics.buffer-capacity` | `SHORTENER_ANALYTICS_BUFFER_CAPACITY` | int | `100000` |
| `shortener.analytics.stream-max-len` | `SHORTENER_ANALYTICS_STREAM_MAX_LEN` | long | `1000000` |
| `shortener.analytics.batch-size` | `SHORTENER_ANALYTICS_BATCH_SIZE` | int | `500` |
| `shortener.redirect-cache-ttl` | `SHORTENER_REDIRECT_CACHE_TTL` | Duration | `10m` |
| `shortener.reserved-aliases` | `SHORTENER_RESERVED_ALIASES` | List<String> | `api,healthz,readyz,actuator,v3,swagger-ui,app` |
| `shortener.geoip.csv-path` | `SHORTENER_GEOIP_CSV_PATH` | String | none |
| `shortener.web.session-idle-timeout` | `SHORTENER_WEB_SESSION_IDLE_TIMEOUT` | Duration | `30m` |
| `shortener.web.session-max-lifetime` | `SHORTENER_WEB_SESSION_MAX_LIFETIME` | Duration | `8h` |
| `shortener.web.cookie-secure` | `SHORTENER_WEB_COOKIE_SECURE` | boolean | `true` |
| `shortener.registration.enabled` | `SHORTENER_REGISTRATION_ENABLED` | boolean | `true` |
| `shortener.registration.rate-limit-per-hour` | `SHORTENER_REGISTRATION_RATE_LIMIT_PER_HOUR` | int | `5` |
| `shortener.auth.bcrypt-cost` | `SHORTENER_AUTH_BCRYPT_COST` | int | `12` |
| `shortener.auth.account-failure-limit` | `SHORTENER_AUTH_ACCOUNT_FAILURE_LIMIT` | int | `5` |
| `shortener.auth.address-failure-limit` | `SHORTENER_AUTH_ADDRESS_FAILURE_LIMIT` | int | `20` |
| `shortener.auth.failure-window` | `SHORTENER_AUTH_FAILURE_WINDOW` | Duration | `15m` |
| `shortener.auth.set-password-link-ttl` | `SHORTENER_AUTH_SET_PASSWORD_LINK_TTL` | Duration | `24h` |
| `shortener.auth.bcrypt-max-concurrent` | `SHORTENER_AUTH_BCRYPT_MAX_CONCURRENT` | Integer | none |

## Other settings

Set in `application.yml` for Spring Boot and the libraries the service uses. A value written `${VARIABLE:default}` reads that environment variable.

| Property | Environment variable | Value |
|---|---|---|
| `spring.application.name` | `SPRING_APPLICATION_NAME` | `shortener-service` |
| `spring.datasource.hikari.maximum-pool-size` | `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE` | `20` |
| `spring.datasource.hikari.connection-timeout` | `SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT` | `3000` |
| `spring.data.redis.timeout` | `SPRING_DATA_REDIS_TIMEOUT` | `250ms` |
| `spring.lifecycle.timeout-per-shutdown-phase` | `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` | `20s` |
| `server.shutdown` | `SERVER_SHUTDOWN` | `graceful` |
| `server.forward-headers-strategy` | `SERVER_FORWARD_HEADERS_STRATEGY` | `native` |
| `server.tomcat.remoteip.internal-proxies` | `SERVER_TOMCAT_REMOTEIP_INTERNAL_PROXIES` | `10\.\d{1,3}\.\d{1,3}\.\d{1,3}\|192\.168\.\d{1,3}\.\d{1,3}\|172\.1[6-9]\.\d{1,3}\.\d{1,3}\|172\.2[0-9]\.\d{1,3}\.\d{1,3}\|172\.3[0-1]\.\d{1,3}\.\d{1,3}\|127\.\d{1,3}\.\d{1,3}\.\d{1,3}\|0:0:0:0:0:0:0:1\|::1` |
| `springdoc.paths-to-exclude` | `SPRINGDOC_PATHS_TO_EXCLUDE` | `/app/**` |
| `management.endpoints.web.exposure.include` | `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` | `health,info,prometheus` |
| `management.endpoint.health.probes.enabled` | `MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED` | `true` |
| `management.endpoint.health.group.liveness.include` | `MANAGEMENT_ENDPOINT_HEALTH_GROUP_LIVENESS_INCLUDE` | `livenessState` |
| `management.endpoint.health.group.liveness.additional-path` | `MANAGEMENT_ENDPOINT_HEALTH_GROUP_LIVENESS_ADDITIONAL_PATH` | `server:/healthz` |
| `management.endpoint.health.group.readiness.include` | `MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE` | `readinessState,db` |
| `management.endpoint.health.group.readiness.additional-path` | `MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_ADDITIONAL_PATH` | `server:/readyz` |
| `management.metrics.tags.application` | `MANAGEMENT_METRICS_TAGS_APPLICATION` | `${spring.application.name}` |
| `management.metrics.distribution.percentiles-histogram.[http.server.requests]` | — | `true` |
| `management.metrics.distribution.percentiles-histogram.[redirect.latency]` | — | `true` |
| `logging.structured.format.console` | `LOGGING_STRUCTURED_FORMAT_CONSOLE` | `ecs` |
