# CI / CD

```
  push:main ─┐
             ├─► CI ──► build-test ──► image
  PR:main ───┘         (test gate)  (build + smoke)
  workflow_dispatch ──► CI
```

## Two kinds of runner

| Trigger | Runner | Why |
|---|---|---|
| `push: main`, `workflow_dispatch` | `[self-hosted, linux, docker]` | a private repo bills Actions minutes; self-hosted costs none |
| `pull_request` | `ubuntu-latest` | **PR code must never run on the self-hosted runner** — it holds `docker.sock`, which is equivalent to host root |

This project ships no runner kit and no deploy workflow. `push: main` and `workflow_dispatch` runs wait
for a self-hosted runner labelled `docker` — register one yourself (it must run with the Docker socket),
or change both `runs-on` expressions in `ci.yml` to `ubuntu-latest`. Pull requests always run hosted.

The selection is one expression, and **both branches must return an array**:

```yaml
runs-on: ${{ github.event_name == 'pull_request'
  && fromJSON('["ubuntu-latest"]')
  || fromJSON('["self-hosted","linux","docker"]') }}
```

A bare string on one side changes how `runs-on` is parsed, so the two paths would diverge.

## Because there are two paths, the workflow cannot depend on the runner's network model

A self-hosted runner normally runs as a container (`myoung34/github-runner` is the usual image) with
`docker.sock` mounted. Containers a
job creates are **siblings** of the runner, not children: their ports open on the Docker host, which is *not*
the runner container's `localhost`. Both `services:` port mapping and `--network host` assume
"runner localhost == Docker host" and break.

So the `image` job creates a **job-scoped network** and talks over **network aliases**, with a small
`curlimages/curl` container to run the probes (the job step's own shell cannot reach that network). This
behaves identically hosted and self-hosted.

## `build-test`

- `actions/setup-java@v4` with `temurin` / `21` — same vendor as the image base, same version as the Gradle
  toolchain, so foojay downloads no second JDK. Deliberately **not** `cache: gradle`.
- `gradle/actions/setup-gradle@v4` instead of `actions/cache`: Gradle-aware cache keys, automatic read-only off
  the default branch (a PR cannot poison main's cache), wrapper-distribution caching, and `validate-wrappers`
  to detect a tampered `gradle-wrapper.jar`.
- `--offline` is **not** usable: `settings.gradle`'s foojay-resolver reaches the network at configuration time.
- ⚠️ **`overwrite: true` on the `upload-artifact` step is required.** The name carries no `run_attempt` axis,
  and `upload-artifact@v4` hard-fails with 409 Conflict when an artifact of that name survives from a previous
  attempt — "Re-run all jobs" would die at the upload rather than in the build.
- `build` also builds the bootJar, which checks packaging, but the jar is **not uploaded** (see "Artifact
  retention" below). It is not a way to run the app anyway (see docs/docker.md, constraint 2).

## `image` — two smokes

This sample has no secured control plane, so two of the workflow's four smokes apply; `ci.yml` prints
that it skipped the other two (discovery, no-token 401).

| # | Check | Catches |
|---|---|---|
| 0 | `GET /` answers with any HTTP status | the app never came up |
| 3 | both AS metadata paths and `POST /oauth2/token` → 404 | someone adding an Authorization Server starter |

### Switching to a registry

The `image` job uses `load: true` (local daemon, no registry). To publish to GHCR instead:

1. change `load: true` → `push: true`;
2. add before it:
   ```yaml
   - uses: docker/login-action@v3
     with: { registry: ghcr.io, username: ${{ github.actor }}, password: ${{ secrets.GITHUB_TOKEN }} }
   ```
3. add `packages: write` to the job's `permissions`;
4. tag as `ghcr.io/<owner>/<repo>:${{ github.sha }}`.

## Housekeeping

A self-hosted runner is not a fresh VM. The `image` job removes its containers and network in an
`if: always()` step; if runs are interrupted, sweep leftovers periodically:

```bash
docker network prune -f --filter until=24h
```

Left unchecked, abandoned bridge networks exhaust Docker's default IPv4 address pool and new networks fail to
create.

Also note both stacks use fixed container names, so a locally-running `docker compose up` and a CI deployment
on the same machine will collide. Stop one before the other runs.

## The gradlew executable bit

`.gitattributes` fixes line endings but **cannot** fix the mode bit. git on Windows records new files as
100644, so a CI checkout would fail with `./gradlew: Permission denied`. On the first commit:

```bash
git update-index --chmod=+x gradlew setup.sh
git ls-files -s gradlew        # must read 100755
```

The workflow and the Dockerfile also `chmod +x` as a second line of defence.

## Artifact retention

| Artifact | Retention |
|---|---|
| `test-results-<run_id>` | 7 days |

The bootJar is deliberately **not** an artifact. Nothing downloads it (the image job builds its own), and at
~35 MB per commit, keeping it for 14 days filled the free-plan Actions storage quota (500 MB, shared by every
repo in the org and with GitHub Packages). Once the quota is hit, artifact uploads fail org-wide (`Artifact
storage quota has been hit`), and deleting artifacts frees the space only after GitHub recalculates usage,
6–12 hours later.

## Reproducing CI locally

```bash
./gradlew --no-daemon --console=plain build
docker compose up -d --build
```
