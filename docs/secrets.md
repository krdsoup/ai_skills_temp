# Secrets and configuration

## What must be supplied

Three values must be supplied. `docker-compose.yml` refuses to start without them, and on the host path
`./setup.sh --check` reports the ones `application.yml` has no usable default for.

| Variable | What it is |
|---|---|
| `DB_HOST` | database host |
| `DB_USER` | database account |
| `DB_PASSWORD` | that account's password |

## ★ A missing value does NOT name itself

This is the trap worth understanding before deploying.

- **`DB_*` unset** → nothing reports a missing variable. `application.yml` falls back to `localhost` and to the
  database name as the account — safe to publish, rarely right. A `DB_PASSWORD` without a fallback is not
  rejected either: the `@ConfigurationProperties` Binder leaves the unresolved `${DB_PASSWORD}` as a literal
  string (`ignoreUnresolvablePlaceholders=true`) and that text is sent as the password. Either way it reads
  like a network or login problem, not a missing variable.

With the jdbc module-store this is not late: the store opens its pool at startup, so a wrong or missing
`DB_*` value stops the app with `Failed to obtain JDBC Connection` before it serves anything.

### Two guards, both deliberate

1. `docker-compose.yml`'s `${VAR:?message}` — stops compose **before the container is created**.
2. `./setup.sh --check` — the same check on the host path.

They are the only checks that name the missing variable. Do not remove them.

## Where to put the values

| Path | Mechanism |
|---|---|
| Local host run | `export` in the shell before `./setup.sh` (it does not read `.env`) |
| Local container | `.env` next to `docker-compose.yml` (gitignored; `.env.example` is the template) |
| CI | job `env:` with dummy values — see below |
| Production | a secret manager (Vault / KMS / cloud secret store), injected as environment variables |

`.env` is never committed. `.env.example` is, and it ships `DB_HOST`, `DB_USER` and `DB_PASSWORD` **empty** —
the operator's values belong in no committed file, and an empty value makes `docker-compose.yml`'s `:?` guard
stop before the container is created.

CI uses dummy credentials on an isolated network.
