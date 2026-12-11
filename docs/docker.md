# Docker

## Quick start

```bash
cp .env.example .env          # fill in the values marked required in the table below
docker compose up -d --build
docker compose ps             # wait for STATUS to read (healthy)
docker compose logs -f
```

**There is no local-database sidecar in this project.** It was generated against an already-running
database, so no `docker-compose.local-db.yml` and no `init/*.sql` were emitted, and the schema is applied
by a human (no tool runs DDL). To gain a throwaway local database, add a service to
`docker-compose.yml` and point `DB_HOST` at it.

Teardown: `docker compose down` stops the app; the `i67-y3-modules` volume is unused.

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
| `SERVER_PORT` | `server.port` | `18093` | No |
| `SERVER_HOST` | nothing in this sample reads it — no discovery document advertises a host | `localhost` | No |
| `DB_HOST` | `spring.datasource.url` host | none | **Yes** |
| `DB_PORT` | `spring.datasource.url` port | `3306` | No |
| `DB_USER` | `spring.datasource.username` | none | **Yes** |
| `DB_PASSWORD` | `spring.datasource.password` | none | **Yes** |
| `PROTEAN_MODULESTORE_DIR` | `protean.module-store.dir` (inert here — the jdbc module-store is in use) | `/var/lib/protean/modules` | No |
| `JAVA_OPTS` | JVM flags | `-XX:MaxRAMPercentage=75.0` | No |
| `IMAGE_TAG` | image tag compose builds/runs | `local` | No |

`PROTEAN_MODULESTORE_DIR` is spelled exactly like that. Relaxed binding maps it to `protean.modulestore.dir`,
whose uniform form equals `protean.module-store.dir`. `PROTEAN_MODULE_STORE_DIR` does **not** match.

### Both sides of `ports` are the same number

`SERVER_PORT` is the bind port inside the container; publish it under the same number, and to change the
external port change `SERVER_PORT` alone.

## Volumes

| Volume | Holds | Losing it means |
|---|---|---|
| `i67-y3-modules` | nothing — the jdbc module-store keeps modules in the database | nothing |

## Healthcheck

Probes `/` and accepts any HTTP status line — this sample has no protected-resource document to ask for,
so it is healthy as soon as it answers HTTP at all.

- It is defined in the Dockerfile, not in compose — compose's `CMD-SHELL` is `/bin/sh` (dash), where the
  bash-only `/dev/tcp` trick fails silently.

`restart: unless-stopped` only revives an **exited** container. One that keeps running while unhealthy is not
restarted — check `docker compose ps` yourself.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `bad interpreter: /bin/sh^M` during build | `gradlew` checked out CRLF. `.gitattributes` pins LF; the Dockerfile also strips CR |
| `./gradlew: Permission denied` | `gradlew` committed 100644. Run `git update-index --chmod=+x gradlew setup.sh` |
| App refuses to start: `Failed to obtain JDBC Connection` | the jdbc module-store connects at startup — the database is down or a `DB_*` value is wrong |
