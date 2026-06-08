# ScriptRunner MCP Server

A local [MCP](https://modelcontextprotocol.io) server (stdio, `FastMCP`) that gives Claude
Desktop **read access** to ScriptRunner for Jira Data Center internals — scheduled jobs, script
listeners, and behaviours — plus **guarded, stage-only editing** of their Groovy script bodies
behind a human-in-the-loop preview→apply gate.

```
Claude Desktop ──stdio──▶ server.py ──HTTPS+PAT──▶ /rest/scriptrunner/latest/custom/<endpoint>
                                                    (Groovy custom REST endpoints, ./groovy/)
```

Two layers: Groovy custom REST endpoints inside ScriptRunner expose internals as JSON; this
Python server wraps each as an MCP tool.

## Tools

| Tool | Kind | Notes |
|---|---|---|
| `list_scheduled_jobs` | read | id, name, cron, enabled, lastRun |
| `get_scheduled_job_script(job_id)` | read | inline Groovy (or referenced file) |
| `list_script_listeners` | read | id, name, event, enabled |
| `get_listener_script(listener_id)` | read | |
| `list_behaviours` | read | id, name, mappings, enabled |
| `list_behaviour_fields(behaviour_id)` | read | addressable targets (`initialiser` + fieldIds) |
| `get_behaviour_script(behaviour_id, target)` | read | `target` = `initialiser` or a fieldId |
| `preview_job_script_edit(job_id, new_script)` | write¹ | returns diff + `confirm_token` |
| `preview_listener_script_edit(listener_id, new_script)` | write¹ | |
| `preview_behaviour_script_edit(behaviour_id, target, new_script)` | write¹ | |
| `apply_job_script_edit(confirm_token)` | write | persists; verifies hash |
| `apply_listener_script_edit(confirm_token)` | write | |
| `apply_behaviour_script_edit(confirm_token)` | write | |

¹ Preview reads only; it writes nothing. The actual write happens in the matching `apply_*`.

## Prerequisites

- Python 3.11+ and [`uv`](https://docs.astral.sh/uv/) (no Docker).
- A Jira **Personal Access Token** (Profile → Personal Access Tokens) with admin rights.
- ScriptRunner admin access to install the custom REST endpoints.

## Setup

### 1. Install the Groovy endpoints in ScriptRunner

For each file in [`groovy/`](groovy/): **ScriptRunner → REST Endpoints → Create Custom Endpoint**,
paste the file contents, save. The method name in the script (e.g. `listScheduledJobs`) becomes
the path: `/rest/scriptrunner/latest/custom/listScheduledJobs`. All endpoints are restricted to
the `jira-administrators` group.

> **Version note (please read).** ScriptRunner's internal class and property names differ across
> 10.x builds, so each script resolves managers/fields defensively (tries several candidate names,
> degrades to `null` instead of throwing). If a `list*` endpoint returns an `error` about an
> unresolved manager, or fields come back `null`, use the **DISCOVERY FALLBACK** block at the
> bottom of the relevant file (`listScheduledJobs.groovy`, `listBehaviours.groovy`) to inspect the
> real classes/properties on your instance and adjust the candidate-name lists. Behaviours
> (especially the write path) are the most likely to need this.

Smoke-test from a shell (self-signed cert → `-k`):

```bash
PAT=your-token
curl -k -H "Authorization: Bearer $PAT" \
  https://taskbox-stage.karcher.com/rest/scriptrunner/latest/custom/listScheduledJobs
```

### 2. Install the Python server

```bash
cd /Users/admin/PycharmProjects/ScriptRunnerMCP
uv sync
cp .env.example .env   # then edit .env
```

### 3. Test standalone with MCP Inspector

```bash
uv run mcp dev server.py
```

Exercise the 7 read tools, then a `preview_*` → inspect the diff/token → matching `apply_*`.

### 4. Register in Claude Desktop

Add `scriptrunner-stage` alongside the existing servers in
`~/Library/Application Support/Claude/claude_desktop_config.json`:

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

Restart Claude Desktop. The `scriptrunner-stage` tools should appear. Example prompts:

- "List the scheduled jobs in scriptrunner-stage and show the script for job X."
- "Preview an edit to behaviour X's initialiser that adds a comment line; show me the diff."
  then "Apply it."

## Safety model

- **Read by default.** Editing requires `ALLOW_WRITE=true`.
- **Stage-only, defense in depth.** Every edit tool also requires the `JIRA_URL` host to be in the
  hardcoded `STAGE_HOSTS` allowlist in [`server.py`](server.py). Prod is absent, so writes can
  never reach it even if `ALLOW_WRITE` is set by mistake. A prod registration simply omits
  `ALLOW_WRITE`.
- **Human-in-the-loop two-step.** Edits are split into `preview_*` (returns a unified diff + a
  single-use `confirm_token`, writes nothing) and `apply_*` (requires that token). Tokens are
  single-use and expire after 10 minutes. On top of this, Claude Desktop shows its own per-tool
  approval prompt. (Note: Claude Code-style `PreToolUse` hooks do **not** apply to Claude Desktop —
  this in-server gate is what enforces the loop here.)
- **Apply verification.** After writing, the server checks the SHA-256 returned by ScriptRunner
  matches the previewed content; a mismatch aborts. It also reports `base_unchanged` so you know if
  the script changed underneath you between preview and apply.

## Behaviour addressing

A behaviour is not a single script: it has an **initialiser** plus a **server-side script per
field**. Address a specific script with `(behaviour_id, target)` where `target` is `"initialiser"`
or a `fieldId`. Use `list_behaviour_fields` to discover valid targets.
