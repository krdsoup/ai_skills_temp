# Secrets and configuration

## What must be supplied

Six values must be supplied. `docker-compose.yml` refuses to start without them, and on the host path
`./setup.sh --check` reports the ones `application.yml` has no usable default for.

| Variable | What it is |
|---|---|
| `OAUTH_ISSUER_URI` | the external Authorization Server's issuer identifier |
| `DB_HOST` | database host |
| `DB_USER` | database account |
| `DB_PASSWORD` | that account's password |
| `WORKER_DB_ADMIN_URL` | the provisioning admin JDBC URL (required in a container: the fallback is a `localhost` URL) |
| `WORKER_DB_ADMIN_PASSWORD` | the provisioning admin's password |

## ★ This app has no user accounts

It is an OAuth2 **Resource Server**: it verifies tokens and issues none. There is no username, no password, no
signing key, and no login form anywhere in this project. Accounts, clients, token lifetimes and the signing key
all live in the Authorization Server named by `OAUTH_ISSUER_URI`.

The only client-facing contract this app declares is the scope list it advertises
(`mcp.read` / `mcp.write` / `mcp.admin`) — the Authorization Server must spell those scope names identically
for a token to be accepted.

## ★ A missing value does NOT fail loudly

This is the trap worth understanding before deploying.

- **`OAUTH_ISSUER_URI` unset** → the app **refuses to start**. Boot's `jwtDecoderByIssuerUri` resolves the
  property through the Environment during condition evaluation and rejects the unresolvable placeholder.
  Empty or malformed values get past Spring, so `SecurityConfig`'s constructor rejects those explicitly.
- **`DB_*` unset or wrong** → the app **refuses to start**. The jdbc module-store opens its pool at
  startup and fails with `Failed to obtain JDBC Connection`. On the host path `application.yml` falls
  back to `localhost` and to the database name as the account — safe to publish, rarely right — so the
  error can read like a network or login problem rather than a missing variable.

- **`WORKER_DB_ADMIN_*` wrong or unset** → the app **starts normally** too. protean opens the admin connection at
  the first deploy into a scope and again at every restart, so the symptom is a failed first deploy — or, after a
  restart, `reconcile: recovered 0/N modules` in the log and 404 on every module route.

### Two guards, both deliberate

1. `docker-compose.yml`'s `${VAR:?message}` — stops compose **before the container is created**.
2. `./setup.sh --check` — the same check on the host path.

They are the only early warnings. Do not remove them.

## Where to put the values

| Path | Mechanism |
|---|---|
| Local host run | `export` in the shell before `./setup.sh` (it does not read `.env`) |
| Local container | `.env` next to `docker-compose.yml` (gitignored; `.env.example` is the template) |
| CI | job `env:` with dummy values — see below |
| Deployment | GitHub Actions Secrets/Variables, materialised into `.env` by `deploy.yml` |
| Production | a secret manager (Vault / KMS / cloud secret store), injected as environment variables |

`.env` is never committed. `.env.example` is, and it ships `OAUTH_ISSUER_URI` **deliberately empty** — a
plausible-looking placeholder would let a copied file start the app successfully and then 401 every request,
which is the hardest failure here to diagnose.

## GitHub Actions

**Secrets** (Settings ▸ Secrets and variables ▸ Actions ▸ Secrets):

| Name | Notes |
|---|---|
| `DB_PASSWORD` | consider scoping it to the `production` environment so CI jobs cannot read it |
| `WORKER_DB_ADMIN_PASSWORD` | the provisioning admin — it can create and drop databases; scope it the same way |

**Variables** (same page, Variables tab):

| Name | Example |
|---|---|
| `OAUTH_ISSUER_URI` | `http://auth.example.internal:9300` |
| `SERVER_HOST` | the hostname clients actually reach |
| `SERVER_PORT` | `18094` |
| `DB_HOST` · `DB_PORT` · `DB_USER` | database connection |
| `WORKER_DB_ADMIN_URL` | e.g. `jdbc:mysql://db.example.internal:3306/?sslMode=REQUIRED` |
| `DEPLOY_RUNNER_NAME` | **required** — the runner name allowed to deploy (see docs/ci-cd.md) |

The `deploy.yml` job writes the ones this configuration reads into `.env` with `umask 077`, checks that the
six required keys are non-empty, and deletes the file afterwards. It never echoes a value — only which key was empty.

CI uses dummy credentials on an isolated network and a deliberately unreachable issuer
(`.invalid`, reserved by RFC 2606), which keeps the job hermetic at the cost of not verifying that a real token
passes.
