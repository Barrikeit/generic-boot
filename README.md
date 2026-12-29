# generic-boot

A generic Spring Boot 4.2 / Java 21 starter template with JWT auth, role-based access control, Flyway migrations,
OpenAPI docs, and a reusable generic CRUD/filter architecture.

---

## Tech stack

| Area        | Technology                                |
|-------------|-------------------------------------------|
| Runtime     | Java 21, Spring Boot 4.2, WAR             |
| API         | Spring Web MVC, SpringDoc OpenAPI         |
| Security    | Spring Security, JWT (jjwt)               |
| Persistence | Spring Data JPA, Flyway, PostgreSQL 17    |
| Mapping     | MapStruct, Lombok                         |
| Logging     | SLF4J on `java.util.logging`              |

The exact versions are in the `pom.xml`. Those that it doesn't name are the ones of Spring Boot.

---

## Running locally (IDE — no Maven build required)

### Prerequisites

- Java 21
- PostgreSQL 17 (local or Docker — see below)

### Environment variables (IntelliJ Run/Debug Configuration)

```
SPRING_PROFILES_ACTIVE=dev
APP_NAME=generic-boot
APP_VERSION=0.1.0
JWT_SECRET=...          # optional in dev; at least 32 characters
```

Or as VM options:

```
-Dspring.profiles.active=dev -Dapp.name=generic-boot
```

When no profile is set, `spring.profiles.default=dev` activates `application-dev.yaml` automatically.

If the main class doesn't start from the IDE and says that `jakarta/servlet/Filter.class` doesn't exist, the Tomcat of
the `pom.xml` is missing: its scope is `provided`, so that a separate Tomcat can use its own. In IntelliJ, turn on **Add
dependencies with "provided" scope to classpath** in the run configuration.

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
- **Unverified accounts** — an account that nobody has verified doesn't keep its email for ever. Once its token has
  expired, a new registration with that email replaces it. And 7 days after its registration
  (`accounts.unverified-retention`) it is deleted, with its roles. See "Unverified accounts".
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

### Default administrator

The migration `V1_3` runs in every profile, `prod` too, and creates this administrator. Its password is public: change it
with `PUT /users/me/password` as soon as the application has started for the first time.

| Username | Password | Role |
|----------|----------|------|
| `keit`   | `1234`   | ADM  |

### Auth flow

```
POST /auth/register     → verification token, URL-encoded; the account is disabled and has the role USR
PUT  /auth/verify?t=... → enables the account; a token works once, for 24 hours, and any other text is a 404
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

The token lasts `accounts.verification-code-validity`. There is no request for another one: register again with the same
email, or an administrator can enable the account.

The bodies of the last requests are `{"currentPassword": "...", "newPassword": "..."}` and
`{"code": "...", "newPassword": "..."}`. Case, spaces and hyphens in the code are ignored.

### Unverified accounts

**The application deletes accounts by itself, and only a backup of the database brings them back.** They are the ones that
nobody has ever verified and no administrator has enabled, disabled or banned:

- Every hour, those registered more than 7 days ago. The first time is 5 minutes after the application starts.
- When somebody registers with the email of one whose token has expired. If the new registration fails, the old account
  stays. Its username is free for the new one, but that of any other unverified account is taken until it is deleted.

**The accounts from before `V1_7` are included.** So the first deletion comes 5 minutes after updating: make a copy of the
database before. This query, in the version before too, says how many there are:

```sql
SELECT count(*) FROM generic.user_security
WHERE NOT enabled AND NOT banned AND verification_token IS NOT NULL AND login_date IS NULL
  AND registration_date <= now() - interval '7 days';
```

Versions from before 2026-12-27 had a rare failure: a wrong password at the very moment of verifying could leave the
account as if it had not been verified. Those are deleted too.

An account that was verified, enabled, disabled or banned stays, whatever happens to it later. So does one that has logged
in, or that has no registration date. One that the lockout from before `V1_6` banned stays until its ban is lifted: if it
was never verified, enable it before, or it is deleted.

| Setting in `application.yaml` | Default | |
|---|---|---|
| `accounts.unverified-retention` | `7d` | From the registration to the deletion. No token works after it. It can't be shorter than `accounts.verification-code-validity`, or the application doesn't start |
| `accounts.delete-unverified` | `true` | `false` switches off the deletion every hour. An account whose token has expired is still replaced by a new registration |
| `accounts.verification-code-validity` | `24h` | How long a token works. The ones from before `V1_7` count from the registration too |

As environment variables they are `ACCOUNTS_UNVERIFIEDRETENTION`, `ACCOUNTS_DELETEUNVERIFIED` and
`ACCOUNTS_VERIFICATIONCODEVALIDITY`. A number without a unit is milliseconds.

When it starts, the application writes in the log whether it deletes accounts and, in every run, how many. What it writes
in a run has the same id, where the lines of a request have their correlation id. The address (`directions`) of a deleted
user stays. In a project whose own tables refer to `users`, an account in use there is not deleted: the log names its id.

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
mvn clean package
# Output: dist/generic.war
```

The same file starts with `java -jar` and runs in a separate Tomcat. The profile is chosen when starting it, not in the
build.

In each build, the custom `build-metadata-maven-plugin` writes the name, the version, the build number and its time in
`src/main/resources/build.properties`, which `application.yaml` imports.

---

## Deployment

### Database

PostgreSQL 17, with a schema `generic` and the extension `unaccent`. The application creates its tables:

```sql
-- in psql, as an administrator of the server
CREATE ROLE <user> WITH LOGIN PASSWORD '<password>';
ALTER ROLE <user> SET search_path TO generic;
CREATE DATABASE <database>;
\c <database>
CREATE SCHEMA generic AUTHORIZATION <user>;
CREATE EXTENSION unaccent SCHEMA generic;
```

### Settings

As environment variables:

| Variable | Value |
|----------|-------|
| `SPRING_PROFILES_ACTIVE` | `prod`. Without it the application runs as `dev`, whose secret is public |
| `JWT_SECRET` | At least 32 random characters, or the application doesn't start |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://<server>:5432/<database>` |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | Those of the database |
| `SECURITY_CORS_ALLOWED_ORIGINS` | The addresses of the frontend, separated by commas. The default ones are of `localhost` |
| `TRUSTED_PROXIES` | Only behind a reverse proxy: its address, or several or CIDR ranges separated by commas. The proxy must send `X-Forwarded-For`. Without this, all the users share one rate limit |

Then change the password of the administrator that `V1_3` creates: it is public. See "Default administrator".

**Before updating a database that already has users, to `V1_7` or later, make a copy of it**: 5 minutes after starting, the
application deletes the accounts that nobody verified in 7 days. To prevent it, start with
`ACCOUNTS_DELETEUNVERIFIED=false`. See "Unverified accounts".

### With `java -jar`

It needs Java 21. With the variables set:

```bash
java -jar generic.war --server.port=9891
curl http://localhost:9891/actuator/health
```

9891 is the port by default. In `prod` there is no context path: the login is `/api/v1/auth/login`. For another one, add
`--server.servlet.context-path=/generic`. Any setting can be given like this, but don't do it with passwords, which
other users of the machine could see.

### In a separate Tomcat

It has to be Tomcat 11, with Java 21. The WAR uses that server's Tomcat and not the one in the `pom.xml`: update the
server too.

1. Put the variables in `bin/setenv.sh` of Tomcat, with `export NAME='value'`, or in `bin\setenv.bat`, with
   `set "NAME=value"`. All the applications of that Tomcat get them. To give one its own value, write it in
   `conf/Catalina/localhost/<name of the WAR>.xml`, with the name of the setting:

   ```xml
   <Context>
     <Parameter name="spring.datasource.url" value="jdbc:postgresql://..." override="false"/>
   </Context>
   ```

2. Copy `generic.war` to `webapps`. **The name of the file is the context path**: the login is
   `/generic/api/v1/auth/login`. With the name `ROOT.war` there is none.
   Tomcat ignores `SERVER_PORT` and `server.servlet.context-path`: the port is in its `conf/server.xml`.

### Log file

`logs/generic-boot-0.log`, inside the folder that the application, or Tomcat, was started from. That user must be able to
write there. In a service, set its working directory. See "Logging".

If two copies start from the same folder, the second one writes in `generic-boot-0.log.1`: give each a different folder, or
`logging.file.name` in `logger.yaml`.

### Going back to an older version

A version doesn't start on a database with later migrations: "Detected applied migration not resolved locally: 1.7". Set
`SPRING_FLYWAY_IGNORE_MIGRATION_PATTERNS` to `*:missing,*:future` and it does. Remove it when you update again. Make a copy
of the database before each update.

- The version before `V1_7` neither deletes nor replaces unverified accounts, and its verification tokens don't expire. The
  accounts already deleted don't come back.
- In the version before `V1_6`, the 30-minute locks of the failed logins have no effect either. It doesn't start with
  `java -jar`, only in a separate Tomcat.

---

## Observability

- **Health**: `GET /actuator/health`, `/actuator/health/liveness` and `/actuator/health/readiness` — no token and no
  header needed. The first one answers 503 when the database is down; the details are only for requests with a token
- **Info**: `GET /actuator/info` — app name, version, build metadata; needs a token and the header, like the rest of `/actuator`
- **Logs**: in the console and in `logs/generic-boot-0.log`; see "Logging" below
- **Method tracing**: in `dev` and `prod`, core's `LoggingAspect` logs the start and the end of the methods of
  repositories, services and controllers. The packages are in `ApplicationLoggingAspect`: change them there if the
  project uses others
- **Server status**: every 15 minutes the log says that the application is up and, every hour, the state of the
  database, the memory and the disk. It is core's `ServerStatusConfiguration`, imported in `ScheduledTasksConfiguration`
- **Unverified accounts**: every hour the log says how many were deleted. `UnverifiedAccountsTask` does it in its own thread
- **Correlation IDs**: every answer has an `X-Correlation-ID` header, with the value of the request's or a new one. It is
  also the `requestId` of the response envelope and the `correlationId` of the errors, and it is in every line that the
  log has of that request: search for it to see what happened. The one of the request must be letters, digits, `-` and
  `_`, 64 at most, or it gets a new one. An error that no controller sees, such as the 500 of a database that fails or
  the 400 of a refused address (`//x`), has it only in the header, not in the body

### Logging

Everything goes through `java.util.logging`: SLF4J with `slf4j-jdk14`, and Log4j's API with `log4j-to-slf4j`. Neither
Logback nor Log4j2 writes the log, so their configuration files do nothing, and each starter in the `pom.xml` excludes
`spring-boot-starter-logging`.

`LoggerConfig`, in core's `logger` module, sets it up from `src/main/resources/logger.yaml`. `Main` extends core's
`LoggedApplication`, which calls it before starting Spring, both with `java -jar` and in a separate Tomcat. There, the
application has its own file and levels, and Tomcat's logs stay as they were. It also means that:

- The file is the same for all the profiles, and it doesn't take environment variables or `${...}`.
- Spring Boot's own `logging.*` settings, in `application.yaml` or anywhere else, change nothing.

To set the level of a package, add it under `levels`. It includes its subpackages, and the rest use `level`:

```yaml
logging:
  level: INFO
  levels:
    dev.barrikeit: DEBUG        # the application and core
    org.springframework: ERROR
    com.example.client: WARN
```

The levels are `OFF`, `ERROR`, `WARN`, `INFO`, `DEBUG`, `TRACE` and `ALL`. Any other text is `INFO`.

The files are in `logs/`, inside the folder that the application, or its Tomcat, is started from. `generic-boot-0.log` is the current one.
When it reaches 200 MB it becomes `generic-boot-1.log`, and so on, up to 30 files. They change by size, not by date. The
console has the same lines, with colors. Those of a request have its correlation id after the thread:

```
2026-12-28 10:11:12.345 INFO  --- [main] dev.barrikeit.Main                       - message
2026-12-28 10:11:13.456 DEBUG --- [http-nio-9891-exec-1] [client-42] dev.barrikeit.rest.UserCrudController    - message
```

Don't put `@Slf4j` on `Main`: the last lines before the application stops would be lost.

The folder, the name, the size, the number of files, the date format and the width of the logger's name are in
`logger.yaml` too. Core's README has all the settings and their defaults.

---

## Response envelope

All success responses follow:

```json
{
  "status": "OK",
  "content": {
    ...
  },
  "meta": {
    "page": 0,
    "size": 20,
    "totalElements": 42,
    "totalPages": 3
  },
  "timestamp": 1767225600.005000000,
  "requestId": "550e8400-..."
}
```

In the envelope, what has no value is left out: `meta` is only in the searches, and `message`, which goes after
`status`, only in the answers that have a text. Inside `content` it is sent as `null`: a user without a name has
`"name":null`. The exception is `lockedUntil`, in the `security` of a user. It is left out when the account is not
locked, or when the one who asks is not an administrator.

Dates are numbers: `timestamp` is in seconds, with decimals, and the `expireAt` and `expireRefreshAt` of a login are in
milliseconds. The exception is the dates of a user's `security`, such as `loginDate`, which are texts like
`31/01/2026 10:00:00`.

Errors follow RFC 9457 `ProblemDetail`:

```json
{
  "type": "urn:error:not-found",
  "title": "Entity not found, nobody",
  "status": 404,
  "instance": "/generic-boot/api/v1/users/nobody",
  "correlationId": "550e8400-..."
}
```

`instance` starts with the context path, here the one of `dev` with `APP_NAME=generic-boot`. In this error, `title` is
the text, in the language of the request, and there is no `detail`.

---

## Postman

Collections available in `src/main/resources/postman/`. Import `environment.variables.json` and `global.variables.json`
first, and select the environment `local`. Its values are those of `dev`, with the seed administrator.

Run `1. Environment SetUp` and then `2. Generic`, each from start to finish: the first one registers a new user, and the
second one logs the administrator in and works with that user, whose password it resets and changes. Logging in stores
the tokens for the other requests. The two together make eight requests with a rate limit, which allows five a minute:
the last three wait 13 seconds each. Wait a minute before running the collections again.

They also run with [newman](https://github.com/postmanlabs/newman), from that folder:

```bash
newman run "1. Environment SetUp.collection.json" -e environment.variables.json -g global.variables.json \
  --export-environment /tmp/env.json --export-globals /tmp/globals.json
newman run "2. Generic.collection.json" -e /tmp/env.json -g /tmp/globals.json
```
