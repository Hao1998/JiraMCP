# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A local MCP server (stdio, `FastMCP`) that bridges Claude Desktop to ScriptRunner for Jira Data Center. It exposes read-only introspection of scheduled jobs, script listeners, and behaviours, plus guarded stage-only editing behind a two-step preview→apply gate.

```
Claude Desktop ──stdio──▶ server.py ──HTTPS+PAT──▶ /rest/scriptrunner/latest/custom/<endpoint>
                                                    (Groovy custom REST endpoints in ./groovy/)
```

All logic lives in `server.py` (~270 lines). The `groovy/` directory contains the ScriptRunner-side custom REST endpoint scripts that must be installed manually in the Jira instance.

## Commands

```bash
# Install dependencies
uv sync

# Run with MCP Inspector (interactive testing of all tools)
uv run mcp dev server.py

# Run directly (used by Claude Desktop via stdio)
uv run server.py
```

No test suite, no linter configured. Python 3.12 (see `.python-version`).

## Environment / configuration

Copy `.env.example` to `.env` for local runs. In Claude Desktop, env vars are supplied via `claude_desktop_config.json` instead.

| Var | Purpose |
|---|---|
| `JIRA_URL` | Base URL of the Jira instance (trailing slash stripped) |
| `JIRA_PAT` | Personal Access Token (Bearer auth) |
| `SSL_VERIFY` | `false` for self-signed stage cert |
| `ALLOW_WRITE` | Must be `true` to enable any edit tool |

## Architecture

### Safety model (two independent layers)

1. **`ALLOW_WRITE` env flag** — edit tools raise immediately if not set to `true`.
2. **`STAGE_HOSTS` hardcoded allowlist** (`server.py:33`) — even with `ALLOW_WRITE=true`, writes are blocked unless `JIRA_URL`'s hostname is in this set. Production is intentionally absent.

### Preview→apply gate (`_pending` dict)

Edit tools are split into `preview_*` / `apply_*` pairs:
- `preview_*` fetches the current script, builds a unified diff, generates a single-use `confirm_token`, stores a pending edit in `_pending` (in-memory), and returns the diff — **writes nothing**.
- `apply_*` takes the token, re-validates it, POSTs the update, then verifies the SHA-256 returned by ScriptRunner matches the previewed content. Tokens are single-use and expire after 10 minutes (`TOKEN_TTL_SECONDS = 600`).

The `_pending` dict is ephemeral (process lifetime). Restarting the server invalidates all tokens.

### Groovy endpoints (`./groovy/`)

Each `.groovy` file is a ScriptRunner custom REST endpoint. The filename/method name matches the URL path segment (e.g. `listScheduledJobs.groovy` → `GET /rest/scriptrunner/latest/custom/listScheduledJobs`). All endpoints require `jira-administrators` group membership. These scripts must be installed manually in ScriptRunner — they are not deployed by this Python server.

**Version sensitivity:** SR internal Java class names, bean registration, and REST paths vary across 10.x builds. See the sections below for what was discovered on `taskbox-stage.karcher.com` (SR 10.x).

### Behaviour addressing

A behaviour has an initialiser plus one server-side script per field. Address scripts with `(behaviour_id, target)` where `target` is `"initialiser"` or a `fieldId`. Use `list_behaviour_fields` to discover valid targets for a behaviour.

---

## SR 10.x findings — taskbox-stage.karcher.com

Documented during initial bring-up. Apply these when writing or debugging any `.groovy` endpoint.

### ✅ Correct import for CustomEndpointDelegate

```groovy
// WRONG (causes NoClassDefFoundError on this build):
import com.onresolve.scriptrunner.rest.common.CustomEndpointDelegate

// CORRECT:
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
```

### ✅ SSL bypass pattern (self-signed cert on stage)

Property-setter syntax (`conn.sslSocketFactory = ...`) fails on `sun.net.www.protocol.https.HttpsURLConnectionImpl`. Always cast first:

```groovy
if (conn instanceof HttpsURLConnection) {
    def tm = [checkClientTrusted: {a,b->}, checkServerTrusted: {a,b->},
              getAcceptedIssuers: {[] as java.security.cert.X509Certificate[]}] as X509TrustManager
    def sc = SSLContext.getInstance('TLS')
    sc.init(null, [tm] as TrustManager[], null)
    def https = conn as HttpsURLConnection   // ← cast required
    https.setSSLSocketFactory(sc.socketFactory)
    https.setHostnameVerifier({h, s -> true} as HostnameVerifier)
}
```

### ✅ Forwarding the incoming Bearer token (forwardAuth pattern)

Custom endpoints run in JAX-RS context, not Spring MVC. Use `ExecutingHttpRequest` first, fall back to `RequestContextHolder`:

```groovy
def forwardAuth = {
    try {
        def req = Class.forName('com.atlassian.jira.web.ExecutingHttpRequest')
                       .getMethod('get').invoke(null)
        def h = req?.getHeader('Authorization')
        if (h) return h
    } catch (ignored) {}
    try {
        def attrs = Class.forName('org.springframework.web.context.request.RequestContextHolder')
                         .getMethod('getRequestAttributes').invoke(null)
        return attrs?.class?.getMethod('getRequest')?.invoke(attrs)?.getHeader('Authorization')
    } catch (ignored) {}
    return null
}
```

### ❌ OSGi / ComponentLocator bean approach — does NOT work

All of the following return null on this SR build. Do NOT use them:

- `ComponentLocator.getComponent(ScheduledJobManager)` — class not found
- `ScriptRunnerImpl.getPluginComponent(...)` — `instance` field does not exist on this version
- `ComponentAccessor.getOSGiComponentInstanceOfType(PluginSettingsFactory)` — not found
- Candidate class names tried (all failed):
  - `com.onresolve.scriptrunner.scheduled.ScheduledJobManager`
  - `com.onresolve.scriptrunner.scheduled.JobManager`
  - `com.onresolve.scriptrunner.behaviours.BehaviourManager`
  - `com.onresolve.jira.groovy.BehaviourManager`
  - `com.onresolve.jira.groovy.user.FieldBehaviours`
  - `com.onresolve.scriptrunner.listener.ScriptListenerManager`

**Use SR's own REST APIs instead** (see below).

### ✅ Scheduled jobs — REST API

SR exposes a full CRUD REST API for scheduled jobs:

```
GET  /rest/scriptrunner/latest/scheduled-jobs      → list all jobs
```

**Real data model** (confirmed from live API, `@class = EscalationServiceCommand`):

| Field | Meaning |
|---|---|
| `id` | UUID (plain, no class prefix) |
| `name` | Canned script type (e.g. "Escalation service", "Custom scheduled job") |
| `FIELD_NOTES` | User-written description — use this as the human name |
| `FIELD_INTERVAL` | Cron expression |
| `disabled` | boolean (invert for `enabled`) |
| `nextRunTime` | epoch-ms |
| `FIELD_JOB_CODE.script` | Inline Groovy (custom jobs only) |
| `FIELD_JOB_CODE.scriptPath` | File path (file-based custom jobs) |
| `FIELD_ADDITIONAL_SCRIPT` | Optional extra Groovy on escalation-service jobs |

Canned jobs (Escalation service etc.) have **no free-form script** — their config is in `FIELD_JQL_QUERY`, `FIELD_ACTION`, `FIELD_USER_ID`, etc. `getScheduledJobScript` returns a comment block for these.

### ✅ Behaviours — REST API

Behaviours use a **different namespace** from other SR APIs:

```
GET  /rest/scriptrunner/behaviours/1.0/admin/behaviour          → list all
GET  /rest/scriptrunner/behaviours/1.0/admin/behaviour/{id}     → single (may 404)
```

`/rest/scriptrunner/latest/behaviours` → **404** on this build. Do not use it.

**Real data model** (confirmed from live API):

| Field | Meaning |
|---|---|
| `id` | UUID |
| `name` | Behaviour name |
| `description` | Optional description |
| `mappings` | Project/issue-type scope array |
| `disabled` | boolean |
| `fields[]` | Array of field configs |
| `fields[].id` | fieldId (use as `target` in getBehaviourScript) |
| `fields[].name` | Field display name |
| `fields[].validatorScript.script` | The field's server-side Groovy |
| `fields[].validatorScript.scriptPath` | File path (if file-based) |
| `init.validatorScript.script` | Initialiser Groovy |

### ❌ Script listeners — REST API not found yet

`/rest/scriptrunner/latest/listeners` → 404.
Bean approach (ComponentLocator) → null.
**Status: not working.** `list_script_listeners` and `get_listener_script` tools will fail until this is resolved. Next step: probe `/rest/scriptrunner/listeners/` or run OSGi bundle scan in Script Console.

### Behaviours — no server-side search param

`/rest/scriptrunner/behaviours/1.0/admin/behaviour` has no `?search=` or `?name=` filter.
`searchBehaviourScripts.groovy` works around this by fetching all behaviours server-side and
filtering in Groovy — one round-trip from the MCP instead of N calls.

### Tool status

| MCP Tool | Status |
|---|---|
| `list_scheduled_jobs` | ✅ working |
| `get_scheduled_job_script` | ✅ working |
| `list_behaviours` | ✅ working |
| `list_behaviour_fields` | ✅ working |
| `get_behaviour_script` | ✅ working |
| `search_behaviour_scripts` | ✅ working |
| `list_script_listeners` | ❌ needs listener REST API discovery |
| `get_listener_script` | ❌ needs listener REST API discovery |
| `preview_job_script_edit` | ⚠ untested (needs a custom job with Groovy) |
| `apply_job_script_edit` | ⚠ untested |
| `preview_behaviour_script_edit` | ⚠ untested |
| `apply_behaviour_script_edit` | ⚠ untested (updateBehaviourScript.groovy uses old bean approach) |
| `preview_listener_script_edit` | ❌ blocked by listener discovery |
| `apply_listener_script_edit` | ❌ blocked by listener discovery |

## Registering in Claude Desktop

Add to `~/Library/Application Support/Claude/claude_desktop_config.json`:

```json
"scriptrunner-stage": {
  "command": "uv",
  "args": ["--directory", "/Users/admin/PycharmProjects/ScriptRunnerMCP", "run", "server.py"],
  "env": {
    "JIRA_URL": "https://taskbox-stage.karcher.com",
    "JIRA_PAT": "<your stage PAT>",
    "SSL_VERIFY": "false",
    "ALLOW_WRITE": "true"
  }
}
```

Omit `ALLOW_WRITE` for a read-only prod registration.