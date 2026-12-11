# Docker

## Quick start

```bash
cp .env.example .env          # fill in the values marked required in the table below
docker compose up -d --build
docker compose ps             # wait for STATUS to read (healthy)
docker compose logs -f
```

Start the provisioning database first — the app joins its network:
`docker compose -f docker-compose.db.yml up -d --wait`

Teardown: `docker compose down` stops the app; the `i67-ci-modules` volume is unused.

With `protean.module-store.backend: jdbc` the deployed modules live in the database rather than in that volume,
so `down -v` no longer loses them.

## Why the image looks like this

Two constraints force the shape. Neither is a matter of taste.

1. **The runtime image must be a JDK, not a JRE.** Protean compiles submitted module sources at runtime with
   `javac`. Without `getSystemJavaCompiler()` the first deploy dies.
2. **`java -jar` cannot be used.** Protean's `RuntimeCompiler` builds the module compile classpath from
   `System.getProperty("java.class.path")`. Under `java -jar`, a Spring Boot fat jar nests its libraries at
   `BOOT-INF/lib/*.jar`, so `java.class.path` contains only the fat jar and every type a module imports fails
   to resolve. The image therefore explodes the jar and runs a flat classpath — the same classpath
   `./gradlew run` produces.

```
  stage 1: build            eclipse-temurin:21-jdk
    gradle scripts → deps  (cached separately from src/)
    src/ → bootJar → jar -xf → /layout
    rm -rf $JAVA_HOME/jmods $JAVA_HOME/lib/src.zip

  stage 2: runtime          ubuntu:24.04 + the builder's JDK
    COPY /opt/java/openjdk
    COPY /layout/BOOT-INF/{lib,classes} + META-INF   (org/ deliberately omitted)
    USER app · flat-classpath ENTRYPOINT
```

### Removing jmods must happen in the BUILD stage

Deleting it after the `COPY` only stacks a whiteout layer while the originals remain in the lower layer,
reclaiming nothing. Done in the build stage, the final image really is ~83MB smaller. `jmods` is input for
`jlink`/`jpackage` only; `lib/modules` survives, so `javac` keeps working.

### The named-volume ownership trap

A named volume inherits the ownership of its mount point **as it exists in the image**. If the path is absent
from the image, Docker creates it root-owned and the non-root process cannot write to it. That is why the
Dockerfile does `mkdir -p /var/lib/protean/modules && chown` before declaring the volume.

## Environment variables

| Variable | Binds to | Default | Required |
|---|---|---|---|
| `OAUTH_ISSUER_URI` | `spring.security.oauth2.resourceserver.jwt.issuer-uri` **and** `protean.mcp.authorization.authorization-servers[0]` | none | **Yes** |
| `SERVER_PORT` | `server.port` + the port inside `protean.mcp.authorization.resource` | `18094` | No |
| `SERVER_HOST` | the host inside `protean.mcp.authorization.resource` (advertised, **not** a bind address) | `localhost` | No |
| `DB_HOST` | `spring.datasource.url` host | none | **Yes** |
| `DB_PORT` | `spring.datasource.url` port | `3306` | No |
| `DB_USER` | `spring.datasource.username` | none | **Yes** |
| `DB_PASSWORD` | `spring.datasource.password` | none | **Yes** |
| `WORKER_DB_ADMIN_URL` | `protean.worker.db.admin-url` — the provisioning admin JDBC URL | a `localhost` URL, wrong in a container | **Yes** |
| `WORKER_DB_ADMIN_PASSWORD` | `protean.worker.db.admin-password` | none in a container | **Yes** |
| `PROTEAN_MODULESTORE_DIR` | `protean.module-store.dir` — unused with the jdbc module-store (modules are kept in the database) | `/var/lib/protean/modules` | No |
| `JAVA_OPTS` | JVM flags | `-XX:MaxRAMPercentage=75.0` | No |
| `IMAGE_TAG` | image tag compose builds/runs | `local` | No |

`PROTEAN_MODULESTORE_DIR` is spelled exactly like that. Relaxed binding maps it to `protean.modulestore.dir`,
whose uniform form equals `protean.module-store.dir`. `PROTEAN_MODULE_STORE_DIR` does **not** match.

### Scope provisioning in a container

`protean.worker.db.auto-provision` needs an **admin** connection to the database server: with it protean creates
one database (PostgreSQL: one schema) and one account per scope, and hands each worker a URL built from the
admin URL's host and port. Two things follow in a container:

- **`WORKER_DB_ADMIN_URL` must name a host the container can reach.** `application.yml`'s fallback says
  `localhost`, which here is the container itself. The workers inherit the same host, so one value covers both.
- **With the docker provisioning database** (`docker-compose.db.yml`) that host is the database's container
  name, reached over its compose network — `docker-compose.yml` joins `i67-ci-db_default` as an external
  network. Start the database first, or compose stops with "network … declared as external, but could not be
  found". Its port is published on the host's loopback only, which a container cannot use.

⚠ Neither value is checked at startup. protean opens the admin connection at the first deploy into a scope, and
again **at every restart** to bring the deployed modules back. So a wrong URL or password starts cleanly; the
first deploy then fails, or after a restart the log says `reconcile: recovered 0/N modules` and every module
route answers 404 while `/platform/modules` still lists them as `ACTIVE`.

This works for `protean.isolation.mode: worker` — the workers are JVMs inside this container. It does **not**
work for `container` isolation: that mode starts one Docker container per worker with the `docker` CLI, and this
image has neither the CLI nor the daemon socket (mounting the socket would make the app equivalent to host root).
Run `container` isolation on the host path (`./setup.sh`).

### OAUTH_ISSUER_URI is not this app's address

This app **verifies** tokens; it never issues them. The value is the external Authorization Server's issuer
identifier — the exact `iss` string its tokens carry, not a token endpoint, JWKS URL, or login page. Confirm
it with:

```bash
curl -s <candidate>/.well-known/openid-configuration | jq -r .issuer
```

The same string has to appear in three places, byte for byte:

| # | Where | Meaning |
|---|---|---|
| ① | the Authorization Server's own issuer setting | what it stamps as `iss` |
| ② | this app's `jwt.issuer-uri` | what we verify |
| ③ | `protean.mcp.authorization.authorization-servers[0]` | what we ADVERTISE to MCP clients |

Get one wrong and **the app starts perfectly while every request 401s**. ② and ③ are both filled from this one
variable, so only ① can drift.

⚠ Do not use `localhost` — inside a container that is the container itself.

### Both sides of `ports` are the same number

`protean.mcp.authorization.resource` is assembled from `SERVER_HOST`/`SERVER_PORT`, and inside the container
`SERVER_PORT` is the **bind** port. Publishing `"9300:18094"` would advertise port `18094` to MCP clients
while the host listens on `9300`, where nothing answers. To change the external port, change `SERVER_PORT`
alone.

## Volumes

| Volume | Holds | Losing it means |
|---|---|---|
| `i67-ci-modules` | nothing — the jdbc module-store keeps modules in the database | nothing |

## Healthcheck

Probes `/.well-known/oauth-protected-resource`, expecting an unauthenticated 200.

- `/platform/modules` cannot be used: `SecurityConfig` chain `@Order(1)` locks `GET /platform/**` behind
  `SCOPE_mcp.read|write`, so an unauthenticated probe is 401.
- `/.well-known/oauth-authorization-server` **must not** be used: that endpoint exists only on an
  Authorization Server, so it answers 404 here and the container would sit permanently `unhealthy`.
- It is defined in the Dockerfile, not in compose — compose's `CMD-SHELL` is `/bin/sh` (dash), where the
  bash-only `/dev/tcp` trick fails silently.

`restart: unless-stopped` only revives an **exited** container. One that keeps running while unhealthy is not
restarted — check `docker compose ps` yourself.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `bad interpreter: /bin/sh^M` during build | `gradlew` checked out CRLF. `.gitattributes` pins LF; the Dockerfile also strips CR |
| `./gradlew: Permission denied` | `gradlew` committed 100644. Run `git update-index --chmod=+x gradlew setup.sh` |
| App refuses to start, complains about the issuer | `OAUTH_ISSUER_URI` unset, empty, or missing a scheme |
| Starts fine, **every** request 401s | `OAUTH_ISSUER_URI` does not match the AS's `iss` byte for byte (a trailing slash is enough) |
| Container permanently `unhealthy` | healthcheck path points at an Authorization Server endpoint (404) |
| App refuses to start: `Failed to obtain JDBC Connection` | the jdbc module-store connects at startup — the database is down or a `DB_*` value is wrong |
| First deploy into a scope fails on the admin connection | `WORKER_DB_ADMIN_URL` / `WORKER_DB_ADMIN_PASSWORD` wrong — nothing checks them at startup |
| After a restart modules are `ACTIVE` but answer 404 | the log says `reconcile: recovered 0/N modules`: the admin connection failed during recovery |
| `network … declared as external, but could not be found` | the docker provisioning database is not up: `docker compose -f docker-compose.db.yml up -d --wait` |
| MCP client cannot find the Authorization Server | `authorization-servers` unset, or `scopes-supported` left empty |
