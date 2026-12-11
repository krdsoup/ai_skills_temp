# Protean i67_ci Sample

A **standalone** server that consumes Protean as a **published jar** (org.htcom:protean:0.0.2) and runs it with the
capabilities selected when this sample was generated. It is a separate Gradle project that depends on the
artifact by coordinate, exactly like a real downstream service — the jar is resolved from `mavenLocal()` (a
locally-published SNAPSHOT) or `mavenCentral()` (a released version).

> Modules are compiled at runtime with `javac`, so you must run on a **JDK 21** (not a JRE).

## Selected capabilities
- Isolation mode: worker (embed runtime)
- MCP: enabled (POST /platform/mcp), secured — an OAuth2 Resource Server in front of `/platform/**`
- Module store: jdbc — deployed modules are kept in MySQL database `i67_ci` (docker)
- Worker DB auto-provision: on — MySQL (docker, the same instance), seed scopes `[tenant_a]`, destroy not allowed
- Data access for modules: none
- Extension capabilities: none
- Deployment infra: full — Dockerfile, docker-compose, CI and deploy workflows, self-hosted runner kit

## 1. Publish the Protean jar to mavenLocal (SNAPSHOT / not-yet-on-Central only)

From the **protean repo**, once (and again whenever the library changes):

```bash
cd <protean repo>
./gradlew publishToMavenLocal
```

If the coordinate is a released version already on Maven Central, skip this step.

## 2. Start the database

```bash
docker compose -f docker-compose.db.yml up -d
```

Override the target with `DB_HOST` / `DB_PORT` / `DB_USER` / `DB_PASSWORD` (see `application.yml`).

The jdbc module-store keeps every deployed module in database `i67_ci` of this instance and connects at startup,
so start it before the server. `docker compose -f docker-compose.db.yml down -v` discards the modules with the data.

This is also the **provisioning** database: protean creates one database and account per **scope** in it
(`protean.worker.db.auto-provision`). On the first boot of a fresh volume `init/00-provision-admin.sql` creates the
admin account `protean_admin` that `application.yml` names under `protean.worker.db`; set
`WORKER_DB_ADMIN_PASSWORD` to override the generated demo password. See
[Deploying under auto-provision](#deploying-under-auto-provision--every-module-names-a-scope).

## 3. Run the server

```bash
./gradlew run
```

Override the HTTP port with `SERVER_PORT` (it drives both `server.port` and the advertised MCP address, so the two
cannot drift). `./setup.sh` uses the same variable.

## 4. Deploy a module over MCP (when MCP is enabled)

> **MCP is an RCE surface** — it compiles and hot-loads submitted sources. Here an OAuth2 Resource Server stands
> in front of it: every call to `/platform/**` needs a Bearer token from the Authorization Server named by
> `OAUTH_ISSUER_URI` — see [§Security](#security).

List the tools:

```bash
curl -s localhost:18094/platform/mcp -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

Deploy a module (`deploy_module` carries sources in `files[]`; FQCN = package + filename). Over the raw JSON-RPC
endpoint the tool name uses a **dot** (`protean.deploy_module`), not the underscore of the MCP client tool.
Under auto-provision the deploy **must** carry a `scope` naming a known, ACTIVE scope.

```bash
curl -s localhost:18094/platform/mcp -H 'Content-Type: application/json' -d '{
  "jsonrpc":"2.0","id":2,"method":"tools/call","params":{
    "name":"protean.deploy_module",
    "arguments":{
      "id":"hello","version":"1","controller":"gen.HelloController","scope":"tenant_a",
      "files":[
        {"kind":"source","filename":"HelloController.java","content":"package gen;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class HelloController {\n  public static String up(String s){ return s.toUpperCase(); }\n  @GetMapping(\"/hello\")\n  public String hello(@RequestParam(defaultValue=\"world\") String name){ return \"hello \"+up(name); }\n}\n"},
        {"kind":"test","filename":"HelloTest.java","content":"package gen;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\nclass HelloTest {\n  @Test void up(){ assertEquals(\"HI\", HelloController.up(\"hi\")); }\n}\n"}
      ]
    }
  }}'
```

### Deploying under auto-provision — every module names a scope

`protean.worker.db.auto-provision: true` turns a deploy into "select a **scope**". A scope is a DB tenant: the unit
of database provisioning **and** of worker packing. On MySQL each scope gets one DATABASE + account. (These are DB tenants — unrelated to OAuth scopes.)

- **Every module deploy MUST pass a `scope`** — the `scope` deploy argument, or `scope:` in `module.yaml` — naming a
  seeded/ACTIVE scope. A module with no scope, with an unknown or closed scope, or a scoped module routed to
  `in-process` isolation is rejected at deploy/reconcile. The seed list is `protean.worker.db.scopes:
  [tenant_a]` in `application.yml`.
- **Scope admin surface** — operators create scopes, deployers only select them. MCP tools `protean.scope_list` /
  `scope_get` / `scope_create` / `scope_open` / `scope_close` / `scope_detach` / `scope_destroy`, and REST:

  ```bash
  curl -s localhost:18094/platform/scopes                                   # list
  curl -s -X POST localhost:18094/platform/scopes -H 'Content-Type: application/json' -d '{"name":"tenant_z"}'
  curl -s -X POST localhost:18094/platform/scopes/tenant_z/close            # reopen with /open
  curl -s -X POST localhost:18094/platform/scopes/tenant_z/detach           # data-safe: drops the login, keeps the data
  curl -s -X POST 'localhost:18094/platform/scopes/tenant_z/destroy?confirm=tenant_z'   # IRREVERSIBLE
  ```

  `destroy` drops the scope's data and needs `protean.worker.db.allow-destroy: true` **plus** `confirm=<name>`.
  `detach` is data-safe and always allowed. Undeploying a module never tears a scope down.
- **Creating a scope only registers it.** Its database and account appear at the **first deploy into it** — and
  protean opens the admin connection again **at every restart**, to bring the deployed modules back. So a wrong
  `protean.worker.db.admin-url`, a missing or wrong `WORKER_DB_ADMIN_PASSWORD`, or a missing grant never shows
  in a clean start: it shows as a failed first deploy, or after a restart as `reconcile: recovered 0/N modules`
  in the log with every module route answering 404.
- **Names a scope must never take.** protean lower-cases a scope name, turns every character outside `[a-z0-9_]`
  into `_`, and uses the result **unprefixed** as the database name **and** as the account name — then resets that
  account's password and grants it everything on that database. So never create a scope named `protean_admin`
  (the admin would reset its own password and lock provisioning out), `i67_ci` (the compose database — which
  also holds the jdbc module-store — and its healthcheck account), or a system schema of the server (`mysql`,
  `sys`, `information_schema`, `performance_schema`). The seed list was checked when this sample was
  generated; scopes created later through the scope admin API are **not** checked.
- **Keep this database server for protean alone.** The admin account can create and drop on any database name
  a scope could take. Do not point `admin-url` at a server that holds business data or an authorization server.
- **TLS.** protean builds each scope's JDBC URL from the admin URL's host and port **without parameters**, so the
  workers connect with Connector/J defaults. The stock `mysql:8.4` image generates its own certificate, so the
  docker database works as is; a MySQL server without TLS cannot serve auto-provision.
- **Packing** — same-scope modules share one provisioned database and pack into a shared worker, up to
  `protean.worker.modules-per-worker` (default 128). Set it to `1` for strict one-module-per-worker isolation.
- **The JDBC driver** is declared in `build.gradle` on purpose: protean marks its drivers `optional`, so without
  that line the admin connection has no driver.
- **DDL is executed by a human.** No tool runs DDL — a scope's database is created empty. Ship a module's schema
  as a `<mod>-ddl.sql` artifact and apply it to the scope's database yourself.

**Streaming and WebSocket.** A module may return an `SseEmitter` — nothing here restricts it to request/response,
and `protean.module.request-timeout-ms` does not cut an async stream short. Prefer `isolation.mode=in-process` for
it: under worker/container the reverse proxy relays the body without flushing, so small events can sit in the
buffer, and never declare a verify probe on a streaming path (the probe has no read timeout and would hang the
deploy). **WebSocket/STOMP cannot be a module route** — protean registers module endpoints as request mappings, and
WebSocket handlers have no runtime-registration path; put a WS endpoint in this host app instead.

### Module authoring rules

**Extend the base types this app provides.** In the MVC shape (Controller → Service → Mapper) the Service and the
Mapper inherit from `src/main/java/com/example/i67ci/support/`:

```java
public class OrdersService extends com.example.i67ci.support.BaseService { ... }

@Mapper
public interface OrdersMapper extends com.example.i67ci.support.BaseMapper { ... }
```

Both are empty. They exist so a cross-cutting concern can be added in one file later and reach every module,
instead of requiring an edit to each module that was already deployed. The Controller extends nothing — its seam
is `CommonInterceptor`, which already sees module routes.

The bundled test runs as a **deploy gate**; it must pass for the module to reach `ACTIVE`. Then:

```bash
curl 'localhost:18094/hello?name=protean'      # → hello PROTEAN
curl localhost:18094/platform/modules          # deployment state
```

## Security

The MCP control plane (`/platform/**`) is a **remote code execution surface**: it compiles and hot-loads submitted
sources. `SecurityConfig` puts an OAuth2 Resource Server in front of it, so every call needs a Bearer token.
No `ModuleActionAuthorizer` bean was generated, so protean's permissive default lets any valid token — whatever
its `mcp.*` scope — perform every MCP action, deploy included. Add a `ModuleActionAuthorizer` bean for a
per-action policy.

### Choosing the issuer value

`spring.security.oauth2.resourceserver.jwt.issuer-uri` is bound to `${OAUTH_ISSUER_URI}` **with no default** — the
app refuses to start without a usable value.

The rule: it must equal, character for character, the `iss` claim string in the tokens your Authorization Server
issues. **Not** the token endpoint, the JWKS URL, the login page, or the admin console. Don't guess — confirm it:

```bash
curl -s https://<candidate>/.well-known/openid-configuration | jq -r .issuer
```

The output must be identical to your candidate; if it differs, use **the output**. Cross-check against a real
token's payload (JWT's second segment, base64url):

```bash
echo "$TOKEN" | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null | jq -r .iss
```

Starting points per vendor (still confirm with the command above): Keycloak 17+ `https://<host>/realms/<realm>` ·
Auth0 `https://<tenant>.<region>.auth0.com/` (trailing slash included) · Okta
`https://<domain>/oauth2/<authServerId>` · Entra ID `https://login.microsoftonline.com/<tenantId>/v2.0` ·
Spring Authorization Server = whatever issuer that server was configured with (by default, **its own** base URL —
the Authorization Server's, never this app's; this app issues nothing).

### Symptoms of a wrong value

The first two rows **start the app successfully** — you find out after deployment, via 401s. That is why the
confirmation step above comes first.

| Value | Symptom |
|---|---|
| `iss` mismatch (trailing slash, etc.) | Starts fine, **every request 401** — signature verifies, `iss` check fails |
| Unreachable host | Starts fine, first token throws `JwtDecoderInitializationException` → 401 |
| No scheme / empty | **Refuses to start** (`SecurityConfig` constructor) |
| Unset | **Refuses to start** (Spring cannot resolve the placeholder) |

A well-formed but wrong or unreachable issuer is deliberately not rejected at startup: Boot's `issuer-uri` support
returns a `SupplierJwtDecoder` that defers the discovery fetch to the first token, so the AS need not be reachable
when the app boots.

### The audience check

The issuer is **shared**: one Authorization Server mints tokens for every resource server it fronts. So `iss` only
proves *that AS signed it* — never *this token was meant for us*. Without an audience check, a token legitimately
obtained for some other resource of the same issuer opens `/platform/**` here, and that endpoint compiles and
hot-loads submitted source.

`spring.security.oauth2.resourceserver.jwt.audiences` is therefore bound to `${protean.mcp.authorization.resource:}`
— **one expression, not a repeated literal.** The audience and the advertised resource identifier must be the same
string; written twice, editing one leaves the app booting happily while every request 401s, and that symptom does
not look like a config typo.

Configure your Authorization Server to mint that same string as `aud`. Check both ends:

```bash
curl -s http://<this-host>:<port>/.well-known/oauth-protected-resource | jq -r .resource
echo "$TOKEN" | cut -d. -f2 | tr '_-' '/+' | base64 -d 2>/dev/null | jq -r '.aud'
```

| Value | Symptom |
|---|---|
| `aud` mismatch | Starts fine, **every request 401** (`invalid_token`) |
| Blank (`protean.mcp.authorization.resource` unset) | **Refuses to start** (`SecurityConfig` constructor) |

The blank case is guarded in the constructor because Boot would *not* complain: an empty audience list means "check
nothing", so validation would disappear in silence. That silence is the whole risk.

### Reachable from both sides

`protean.mcp.authorization.resource` and `protean.mcp.authorization.authorization-servers` are **advertised** at
`/.well-known/oauth-protected-resource`, which is public. So they must be addresses reachable by the **MCP client**,
not just by this server — an internal-only hostname boots fine and validates tokens fine while leaving clients
unable to obtain one. Both are built from `SERVER_HOST`/`SERVER_PORT` for that reason.

> **Known limitation** — the advertised scheme is fixed to `http`. Behind TLS termination this advertises `http://`
> and a client that string-compares the resource identifier will reject it; a standard-port deployment also still
> gets an explicit `:443`/`:80` in the URL. Switch that line in `application.yml` to `https` when you get there.

### Connecting an MCP client

This app issues no tokens. A client reads `/.well-known/oauth-protected-resource`, signs in at the Authorization
Server named there, and sends the token as a Bearer. A client with native OAuth for remote servers can do that
itself; where it can't — a plain-`http` Authorization Server, or one without dynamic client registration — put the
`mcp-remote` stdio proxy in between. It runs the browser sign-in, keeps the token under `~/.mcp-auth/`, and
refreshes it silently. Claude Code reads this from `.mcp.json`:

```json
{
  "mcpServers": {
    "i67_ci": {
      "command": "npx",
      "args": [
        "-y", "mcp-remote@0.8.7",
        "http://<SERVER_HOST>:18094/platform/mcp", "3334",
        "--host", "127.0.0.1", "--allow-http", "--transport", "http-only",
        "--static-oauth-client-info", "{\"client_id\":\"<client id registered on the AS>\"}",
        "--static-oauth-client-metadata", "{\"scope\":\"mcp.read mcp.write mcp.admin\"}"
      ]
    }
  }
}
```

| Argument | Without it |
|---|---|
| `@0.8.7` (pinned) | 0.9.0+ refuses a plain-`http` token endpoint (`InsecureTokenEndpointError`): sign-in succeeds and the token exchange dies. Unpin once the AS is behind TLS |
| `3334` + `--host 127.0.0.1` | The redirect URI becomes `http://127.0.0.1:3334/oauth/callback` — register exactly that. Spring Authorization Server substitutes the port only for an IP-literal loopback; `localhost` is compared verbatim and gets a 400 |
| `--static-oauth-client-info` | It attempts dynamic client registration, which most Authorization Servers leave off |
| `--static-oauth-client-metadata` | The authorize request carries no `scope`, so the token has none |

**A strict client uses the path-appended document.** The 401 from `/platform/mcp` carries
`resource_metadata="http://<SERVER_HOST>:18094/.well-known/oauth-protected-resource/platform/mcp"`, and that
address serves the same document as the root one (RFC 9728 §3.1 · §5.1 — `SecurityConfig.McpResourceMetadata` and
`McpAuthenticationEntryPoint`). VS Code's built-in MCP client reads only that one: it rejects the root document,
whose `resource` is not the bare origin (§3.3), and without the path-appended one it treats this app as the
Authorization Server and never signs in. `mcp-remote` does not check §3.3, so it works either way. Check both:

```bash
curl -s -D - -o /dev/null -X POST http://<SERVER_HOST>:18094/platform/mcp | grep -i www-authenticate
curl -s http://<SERVER_HOST>:18094/.well-known/oauth-protected-resource/platform/mcp | jq -r .resource
```

**When the token expires, re-run nothing by hand.** Access tokens refresh silently. When the refresh token lapses
too, `mcp-remote` reopens the browser itself — at startup or in the middle of a tool call — and the call goes on
after sign-in.

**But give it time at startup.** Claude Code waits only **30 s** for an MCP server to start (its MCP log opens with
`Starting connection with timeout of 30000ms`), and `npx` resolution alone takes ~10 s. A sign-in slower than that is
killed together with the proxy, and the token is never saved — which is what sends people back to running `npx` by
hand. Raise the limit in `.claude/settings.json` next to `.mcp.json`:

```json
{ "env": { "MCP_TIMEOUT": "180000" } }
```

If the next log still says `30000ms`, set `MCP_TIMEOUT` as a user environment variable instead and restart the client.

## Layout

```
i67_ci/
├── build.gradle          # mavenCentral + mavenLocal, org.htcom:protean:0.0.2, spring web, security, MySQL driver
├── settings.gradle       # standalone build + the JDK 21 toolchain resolver
├── setup.sh              # preflight checks, then database + server
├── Dockerfile            # JDK 21 runtime image (modules compile with javac at runtime)
├── .dockerignore / .gitattributes / .gitignore
├── docker-compose.yml    # the APP
├── docker-compose.db.yml # the MySQL database: jdbc module-store + provisioning database
├── .env.example          # template for .env next to docker-compose.yml
├── init/                 # SQL run on the first boot of a fresh volume (the provisioning admin account)
├── docs/                 # ci-cd.md, docker.md, secrets.md
├── .github/workflows/    # ci.yml, deploy.yml
├── .github/runner/       # self-hosted runner kit (docker-compose.yml, .env.example)
├── gradlew / gradlew.bat # Gradle wrapper
└── src/
    ├── main/java/com/example/i67ci/Application.java   # plain @SpringBootApplication (no Protean code)
    ├── main/java/com/example/i67ci/SecurityConfig.java # OAuth2 Resource Server in front of /platform/**
    ├── main/java/com/example/i67ci/support/           # base types and hooks every sample gets
    ├── main/resources/application.yml            # selected protean.* config
    └── test/java/com/example/i67ci/                   # ConfigMatchesSelectionTest, ResourceServerOnlyTest, support/SupportWiringTest
```

<!-- PR path test: CI on ubuntu-latest, Deploy must skip -->
