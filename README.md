# generic-boot

A generic Spring Boot 4.2.1 / Java 21 starter template with JWT auth, role-based access control, Flyway migrations,
OpenAPI docs, and a reusable generic CRUD/filter architecture.

---

## Tech stack

| Area        | Technology                                |
|-------------|-------------------------------------------|
| Runtime     | Java 21, Spring Boot 4.2.1, WAR           |
| API         | Spring Web MVC, SpringDoc OpenAPI 3.3.1   |
| Security    | Spring Security, JWT (jjwt 0.13.0)        |
| Persistence | Spring Data JPA, Flyway, PostgreSQL 17    |
| Mapping     | MapStruct 1.6.3, Lombok 1.18.48           |
| Logging     | Log4j2 with MDC correlation IDs           |

---

## Running locally (IDE — no Maven build required)

### Prerequisites

- Java 21
- PostgreSQL 17 (local or Docker — see below)

### Environment variables (IntelliJ Run/Debug Configuration)

```
SPRING_PROFILES_ACTIVE=dev
APP_NAME=generic-boot
APP_VERSION=0.1.0-SNAPSHOT
JWT_SECRET=...          # optional in dev; at least 32 characters
```

Or as VM options:

```
-Dspring.profiles.active=dev -DAPP_NAME=generic-boot
```

When no profile is set, `spring.profiles.default=dev` activates `application-dev.yaml` automatically.

Outside `dev`, `JWT_SECRET` is required, with at least 32 characters: without it the application does not start. So
always set the profile when deploying, or it runs as `dev`, whose secret is public.

### Database — Docker (quickest)

```bash
docker pull postgres:17.5-alpine
docker run -d --name postgres_db \
  -e POSTGRES_USER=user \
  -e POSTGRES_PASSWORD=pass \
  -e POSTGRES_DB=generic \
  -p 2345:5432 \
  postgres:17.5-alpine

docker exec -it postgres_db psql -U user -d generic -c "CREATE SCHEMA IF NOT EXISTS generic;"
docker exec -it postgres_db psql -U user -d generic -c "ALTER ROLE \"user\" SET search_path TO generic, public;"
docker exec -it postgres_db psql -U user -d generic -c "CREATE EXTENSION IF NOT EXISTS unaccent SCHEMA generic;"
```

### Database — local PostgreSQL

```sql
-- connect as postgres
CREATE DATABASE generic;
\c generic
CREATE ROLE "user" WITH LOGIN PASSWORD 'pass' SUPERUSER CREATEDB CREATEROLE INHERIT REPLICATION BYPASSRLS;
CREATE SCHEMA IF NOT EXISTS generic AUTHORIZATION "user";
ALTER ROLE "user" SET search_path TO generic;
CREATE EXTENSION IF NOT EXISTS unaccent;
ALTER EXTENSION unaccent SET SCHEMA generic;
```

Flyway migrations run automatically on startup and create all tables + seed data.

Usernames and emails are unique ignoring case (`V1_4`). If a database that already has users contains some that differ
only in case, that migration fails and the application doesn't start. This query finds them; rename or delete all but
one of each, and start again:

```sql
SET search_path TO generic;
SELECT lower(username) AS value, array_agg(username) AS users FROM users GROUP BY 1 HAVING count(*) > 1
UNION ALL
SELECT lower(email), array_agg(username) FROM users GROUP BY 1 HAVING count(*) > 1;
```

---

## Profiles

| Profile | Purpose                                                                                     |
|---------|---------------------------------------------------------------------------------------------|
| `dev`   | Long JWT expiry (86400s), permissive CORS, context path `/{APP_NAME}`                       |
| `prod`  | Short access token (600s), `JWT_SECRET` required, context path `/`                            |

SQL is not logged in any profile. To see it in `dev`, set `show_sql: true` in `application-dev.yaml`.

Activate via `SPRING_PROFILES_ACTIVE=prod` or `-Dspring.profiles.active=prod`.

---

## Security model

- **Stateless JWT** — no server-side session. Access tokens (10 min default) + refresh tokens (7 days).
- **Session tracking** — issued JTIs are stored in `user_sessions`; logout revokes both tokens. At
  `security.max-concurrent-sessions`, a new login ends the oldest session.
- **Blocked users** — an administrator (`ADM`) can disable or ban a user, which ends their sessions at once and cancels
  their verification token. Nobody can do it to their own account. Failed logins on a banned account change nothing.
- **Failed logins** — 10 wrong passwords in a row (`accounts.max-failed-logins`) lock the account for 30 minutes
  (`accounts.lock-duration`). Meanwhile even the right password gets the usual wrong-credentials error, and more failures
  neither count nor make it longer. `unban` or a new password set with a code ends it sooner. Open sessions go on and can
  be refreshed, or anyone could log a user out by guessing passwords. It is not a ban: it never lifts one, and only
  administrators see it, as `lockedUntil` in the `security` of a user, which is there only while the account is locked.
  Up to `V1_5` the lockout was a ban without an end. The accounts it banned stay banned until an administrator lifts it.
- **Simultaneous changes** — whoever changes the security data of an account, its password or its sessions locks its row
  first (`UserRepository.findLocked`), so a login, a refresh or a verification cannot undo a ban or leave a session open
  after it. New code that changes any of that must start there too.
- **Reading users** — only `ADM` lists, searches and reads other users. Everyone else gets their own account, and the
  same 403 for any other, whether it exists or not. A login with an unknown username gets the same answer as a wrong
  password and takes about as long.
- **Passwords** — changing or resetting a password ends all the sessions of the user. An administrator can get a code for
  a user who has forgotten it, valid once and for `accounts.reset-code-validity` (24 hours by default). The database keeps
  only its SHA-256. A new code, a password change, a ban or disabling the account cancels it, and it never enables or
  unbans an account. It does end the lock of the failed logins.
- **Rate limit** — login, registration, verification, refresh, password change and password reset share one allowance for
  each address, or for each /64 network with IPv6. It is on unless `security.rate-limit.enabled` is `false`.
- **CSRF** — disabled for this API (Bearer tokens in `Authorization` headers are not CSRF-prone).
- **CORS** — configured per profile via `security.cors.allowed.origins`.
- **CORS rules and security headers** — `SecurityConfiguration` takes them from core's `CorsSupport` and `SecurityHeaders`.
- **Unknown addresses** — 404 with a valid token, 401 without one.
- **Header validation** — every request needs the header `app-called-service: generic`, or it gets an empty 400. Only
  paths starting with `/public`, `/error`, `/version` or `/actuator/health` don't (`AppHeaderValidatorFilter`; the value is
  `security.app-validator-filter.app-self-name`).

### Default credentials (dev seed)

| Username | Password | Role |
|----------|----------|------|
| `keit`   | `1234`   | ADM  |

### Auth flow

```
POST /auth/register     → verification token, URL-encoded; the account is disabled and has the role USR
PUT  /auth/verify?t=... → enables the account; a token works once, and any other text is a 404
POST /auth/login        → { token, refreshToken, expireAt, expireRefreshAt }
POST /auth/refresh      → new token pair (pass refresh token in refresh-token header)
POST /auth/logout       → revokes session
POST /auth/check        → validates session: 401 if it is missing, expired, ended or not valid

PUT  /users/me/password → changes the password, given the current one, and ends all sessions

Forgotten password:
PUT  /users/id/{id}/reset-password → an administrator gets a code of 8 characters and gives it to the user
PUT  /auth/password/reset          → the user sets a new password with that code, without logging in
```

`register` returns the verification token because this template sends no email. That proves nothing about the address: a
real project must send the token by email (`EmailUtil`, called from `UserCrudService.save`) and stop returning it.

The bodies of the last requests are `{"currentPassword": "...", "newPassword": "..."}` and
`{"code": "...", "newPassword": "..."}`. Case, spaces and hyphens in the code are ignored.

---

## Main endpoints

All endpoints are prefixed with `/api/v1` (configurable via `server.servlet.api-path`) and, except `/version` and
`/public/**`, need the header `app-called-service: generic`:

```bash
curl -X POST http://localhost:9891/{APP_NAME}/api/v1/auth/login \
  -H "app-called-service: generic" -H "Content-Type: application/json" \
  -d '{"username":"keit","password":"1234"}'
```

| Endpoint                 | Auth            | Description                                          |
|--------------------------|-----------------|------------------------------------------------------|
| `GET /version`           | public          | App name, version, build, environment                |
| `/auth/**`               | public          | Authentication flows, and setting a new password with a code |
| `GET /public/**`         | public          | OpenAPI docs                                         |
| `GET /users/me`          | authenticated   | The logged-in user                                   |
| `PUT /users/me/password` | authenticated   | Change your own password and end all your sessions   |
| `GET /users`             | `ADM` authority | Paginated user search (`?page=&size=&sort=&search=`) |
| `GET /users/{username}`  | `ADM`, or your own | Find user by username                             |
| `GET /users/id/{id}`     | `ADM`, or your own | Find user by UUID                                 |
| `PUT /users/id/{id}/disable` | `ADM` authority | Disable a user and end their sessions            |
| `PUT /users/id/{id}/enable`  | `ADM` authority | Enable a user                                    |
| `PUT /users/id/{id}/ban`     | `ADM` authority | Ban a user and end their sessions; optional body `{"reason": "..."}`, 255 characters at most |
| `PUT /users/id/{id}/unban`   | `ADM` authority | Lift a ban, and the lock of the failed logins    |
| `PUT /users/id/{id}/reset-password` | `ADM` authority | Get a code for the user to set a new password; 400 if the account is disabled or banned |
| `GET /roles/code/{code}` | authenticated   | Find role by code                                    |
| `GET /watchdog/**`       | `WTC` authority | Watchdog-only endpoints                              |

Searches take `field<operator>value` conditions separated by `;`. `:` means "contains" on text and `=` is an exact match,
written `%3D` in a URL: `/users?search=banned:true;username%3Dkeit`. `sort` takes `username`,
`name`, `email`, `enabled`, `banned` or `roles`, with `,desc` for the opposite order; `roles`
places a user by the alphabetically first of their role codes. Breaking a unique constraint
answers 409.

### Language

Texts are in English or Spanish: `?language=es` or `?language=en` on any address, or else `Accept-Language`. Any other
language gets English. The choice isn't remembered between requests. The application's texts are in
`src/main/resources/i18n/` and those of the validations in `ValidationMessages*.properties`; the fixed titles that core
gives to some errors, such as `Unauthorized` or `Validation failed`, are always in English. To add a language, add its
files and add it to `localeResolver` in `WebMvcConfiguration`, which uses core's `RequestLocaleResolver`.

---

## OpenAPI / Swagger UI

Available at:

```
http://localhost:9891/{APP_NAME}/api/v1/public/swagger-ui
```

The JSON is in `/api/v1/public/api-docs`. To call an endpoint, open it and click **Try it out**: the header
`app-called-service` is already filled in. For those that need a session, first copy the `token` that
`POST /auth/login` answers, click **Authorize** and paste it.

---

## Build (packaged WAR)

```bash
mvn clean package -Pdev
# Output: dist/generic.war
```

A separate Tomcat has to be Tomcat 11. The WAR uses that server's Tomcat and not the one in the `pom.xml`: update the
server too.

Build metadata (`build`, `buildTime`) is generated by the custom `build-metadata-maven-plugin` and injected via
`build.properties` at resource-filtering time.

---

## Observability

- **Health**: `GET /actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness` — no token and no
  header needed. The first one answers 503 when the database is down; the details are only for requests with a token
- **Info**: `GET /actuator/info` — app name, version, build metadata; needs a token and the header, like the rest of `/actuator`
- **Logs**: `dist/logs/generic-{version}-b{build}.log` — rolling daily, 200 MB max
- **Method tracing**: in `dev` and `prod`, core's `LoggingAspect` logs the start and the end of the methods of
  repositories, services and controllers. The packages are in `ApplicationLoggingAspect`: change them there if the
  project uses others
- **Server status**: every 15 minutes the log says that the application is up and, every hour, the state of the
  database, the memory and the disk. It is core's `ServerStatusConfiguration`, imported in `ScheduledTasksConfiguration`
- **Correlation IDs**: every request receives an `X-Correlation-ID` header (generated if absent); included in all log
  lines and API response envelope

---

## Response envelope

All success responses follow:

```json
{
  "status": "OK",
  "timestamp": 1767225600.000000000,
  "message": null,
  "requestId": "550e8400-...",
  "meta": {
    "page": 0,
    "size": 20,
    "totalElements": 42,
    "totalPages": 3
  },
  "content": {
    ...
  }
}
```

Errors follow RFC 9457 `ProblemDetail`:

```json
{
  "type": "urn:error:not-found",
  "title": "Not Found",
  "status": 404,
  "detail": "Resource not found: username"
}
```

---

## Postman

Collections available in `src/main/resources/postman/`. Import `environment.variables.json` and `global.variables.json`
first, and select the environment `local`. Its values are those of `dev`, with the seed administrator.

Run `1. Environment SetUp` and then `2. Generic`, each from start to finish: the first one registers a new user, and the
second one logs the administrator in and works with that user, whose password it resets and changes. Logging in stores
the tokens for the other requests. The two together make seven requests with a rate limit, which allows five a minute:
the last three wait 13 seconds each. Wait a minute before running the collections again.

They also run with [newman](https://github.com/postmanlabs/newman), from that folder:

```bash
newman run "1. Environment SetUp.collection.json" -e environment.variables.json -g global.variables.json \
  --export-environment /tmp/env.json --export-globals /tmp/globals.json
newman run "2. Generic.collection.json" -e /tmp/env.json -g /tmp/globals.json
```
