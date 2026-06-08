"""ScriptRunner MCP server.

Exposes read-only introspection of ScriptRunner for Jira Data Center internals
(scheduled jobs, script listeners, behaviours) plus guarded, stage-only editing of
script bodies behind a human-in-the-loop preview->apply gate.

Transport: stdio (FastMCP). Auth: Jira Personal Access Token (Bearer).
Backed by the Groovy custom REST endpoints in ./groovy/.
"""
from __future__ import annotations

import difflib
import hashlib
import os
import secrets
import time
from urllib.parse import urlparse

import httpx
from dotenv import load_dotenv
from mcp.server.fastmcp import FastMCP

load_dotenv()

# --- config ------------------------------------------------------------------
JIRA_URL = (os.environ.get("JIRA_URL") or "").rstrip("/")
JIRA_PAT = os.environ.get("JIRA_PAT") or ""
SSL_VERIFY = (os.environ.get("SSL_VERIFY", "true").lower() not in ("false", "0", "no"))
ALLOW_WRITE = (os.environ.get("ALLOW_WRITE", "false").lower() in ("true", "1", "yes"))

# Hosts where edits are permitted. Prod is intentionally absent so writes can never
# reach it even if ALLOW_WRITE is mistakenly enabled.
STAGE_HOSTS = {"taskbox-stage.karcher.com"}

CUSTOM_BASE = f"{JIRA_URL}/rest/scriptrunner/latest/custom/"
TOKEN_TTL_SECONDS = 600  # preview tokens expire after 10 minutes

mcp = FastMCP("scriptrunner")

# token -> pending edit: {endpoint, payload, base_hash, content_hash, expires, label}
_pending: dict[str, dict] = {}


# --- http helpers ------------------------------------------------------------
def _client() -> httpx.Client:
    if not JIRA_URL or not JIRA_PAT:
        raise RuntimeError("JIRA_URL and JIRA_PAT must be set (env or .env).")
    return httpx.Client(
        base_url=CUSTOM_BASE,
        headers={"Authorization": f"Bearer {JIRA_PAT}", "Accept": "application/json"},
        verify=SSL_VERIFY,
        timeout=30.0,
    )


def _unwrap(resp: httpx.Response):
    """Return parsed JSON or raise a clean error the model can reason about."""
    try:
        data = resp.json()
    except ValueError:
        raise RuntimeError(f"HTTP {resp.status_code}: non-JSON response: {resp.text[:300]}")
    if resp.status_code >= 400 or (isinstance(data, dict) and "error" in data):
        msg = data.get("error") if isinstance(data, dict) else resp.text[:300]
        raise RuntimeError(f"ScriptRunner endpoint error (HTTP {resp.status_code}): {msg}")
    return data


def _get(endpoint: str, params: dict | None = None):
    with _client() as c:
        return _unwrap(c.get(endpoint, params=params or {}))


def _post(endpoint: str, json: dict):
    with _client() as c:
        return _unwrap(c.post(endpoint, json=json))


def _sha256(text: str | None) -> str:
    return hashlib.sha256((text or "").encode("utf-8")).hexdigest()


def _assert_writable() -> None:
    """Refuse edits unless explicitly enabled AND pointed at an allowlisted stage host."""
    if not ALLOW_WRITE:
        raise RuntimeError("Editing is disabled (set ALLOW_WRITE=true to enable on stage).")
    host = urlparse(JIRA_URL).hostname
    if host not in STAGE_HOSTS:
        raise RuntimeError(
            f"Editing refused: host '{host}' is not in the stage allowlist {sorted(STAGE_HOSTS)}."
        )


def _make_preview(endpoint: str, payload: dict, label: str, old_script: str, new_script: str) -> dict:
    """Build a unified diff + single-use token for an edit, without writing anything."""
    diff = "".join(
        difflib.unified_diff(
            (old_script or "").splitlines(keepends=True),
            (new_script or "").splitlines(keepends=True),
            fromfile=f"{label} (current)",
            tofile=f"{label} (proposed)",
        )
    ) or "(no changes — current and proposed scripts are identical)"
    token = secrets.token_hex(16)
    _pending[token] = {
        "endpoint": endpoint,
        "payload": payload,
        "base_hash": _sha256(old_script),
        "content_hash": _sha256(new_script),
        "expires": time.time() + TOKEN_TTL_SECONDS,
        "label": label,
    }
    return {
        "label": label,
        "diff": diff,
        "confirm_token": token,
        "expires_in_seconds": TOKEN_TTL_SECONDS,
        "next_step": "Review the diff, then call the matching apply_* tool with this confirm_token.",
    }


def _apply(token: str, expected_endpoint: str) -> dict:
    _assert_writable()
    pending = _pending.get(token)
    if pending is None:
        raise RuntimeError("Unknown or already-used confirm_token. Run the preview again.")
    if pending["endpoint"] != expected_endpoint:
        raise RuntimeError("confirm_token does not belong to this apply tool.")
    if time.time() > pending["expires"]:
        _pending.pop(token, None)
        raise RuntimeError("confirm_token expired. Run the preview again.")

    result = _post(pending["endpoint"], pending["payload"])
    _pending.pop(token, None)  # single-use, consume regardless of outcome below

    if not result.get("ok"):
        raise RuntimeError(f"ScriptRunner reported the save did not persist: {result}")
    if result.get("newHash") != pending["content_hash"]:
        raise RuntimeError(
            "Applied content hash does not match the previewed script — aborting trust. "
            f"expected={pending['content_hash']} got={result.get('newHash')}"
        )
    result["base_unchanged"] = (result.get("oldHash") == pending["base_hash"])
    return result


# --- read tools --------------------------------------------------------------
@mcp.tool()
def list_scheduled_jobs() -> list:
    """List all ScriptRunner scheduled jobs.

    Returns [{id, name, type, cron, enabled, nextRun}].
    - name: the user-defined description (FIELD_NOTES)
    - type: the canned-script type (e.g. "Escalation service", "Scripted job")
    - cron: cron expression (FIELD_INTERVAL); null for one-off jobs
    - nextRun: epoch-ms timestamp of next scheduled run
    """
    return _get("listScheduledJobs")


@mcp.tool()
def get_scheduled_job_script(job_id: str) -> dict:
    """Get the Groovy script body of a scheduled job by id.

    Returns {id, name, type, script}.
    For canned jobs (e.g. Escalation service) with no free-form Groovy,
    'script' contains a comment block summarising the job's configuration.
    For custom scripted jobs, 'script' contains the actual Groovy source.
    """
    return _get("getScheduledJobScript", {"id": job_id})


@mcp.tool()
def list_script_listeners() -> list:
    """List all ScriptRunner script listeners: id, name, event, enabled."""
    return _get("listScriptListeners")


@mcp.tool()
def get_listener_script(listener_id: str) -> dict:
    """Get the Groovy script of a script listener by id. Returns {id, name, script}."""
    return _get("getListenerScript", {"id": listener_id})


@mcp.tool()
def list_behaviours() -> list:
    """List all ScriptRunner behaviours.

    Returns [{id, name, description, mappings, enabled, fields, hasInit}].
    - fields: [{id, name}] — field targets with server-side scripts
    - hasInit: true if the behaviour has an initialiser script
    Use list_behaviour_fields(behaviour_id) to get the full target list.
    """
    return _get("listBehaviours")


@mcp.tool()
def list_behaviour_fields(behaviour_id: str) -> list:
    """List a behaviour's editable script targets: [{target, label, hasScript}].

    'target' is either the literal "initialiser" or a fieldId. Use it with
    get_behaviour_script / preview_behaviour_script_edit.
    """
    return _get("listBehaviourFields", {"behaviourId": behaviour_id})


@mcp.tool()
def get_behaviour_script(behaviour_id: str, target: str) -> dict:
    """Get a behaviour script. target = "initialiser" or a fieldId.

    Returns {behaviourId, target, label, script}.
    """
    return _get("getBehaviourScript", {"behaviourId": behaviour_id, "target": target})


@mcp.tool()
def search_behaviour_scripts(keyword: str, case_sensitive: bool = False) -> dict:
    """Search all behaviour scripts (initialisers + field scripts) for a keyword.

    Scans every behaviour's initialiser and all field scripts server-side —
    one call instead of fetching each script individually.

    Returns {keyword, caseSensitive, totalResults, results} where each result is
    {behaviourId, behaviourName, target, label, lineNumber, totalMatches, snippet}.
    - target: "initialiser" or a fieldId (pass to get_behaviour_script / preview_behaviour_script_edit)
    - lineNumber: 1-based line of the first match in that script
    - totalMatches: how many lines in that script contain the keyword
    - snippet: up to 2 lines of context before + matching line + up to 2 lines after
    """
    return _get("searchBehaviourScripts", {
        "keyword": keyword,
        "caseSensitive": "true" if case_sensitive else "false",
    })


# --- write tools: preview (no write) -----------------------------------------
@mcp.tool()
def preview_job_script_edit(job_id: str, new_script: str) -> dict:
    """STAGE-ONLY. Preview editing a scheduled job's script. Returns a unified diff
    and a single-use confirm_token. Nothing is written until apply_job_script_edit."""
    _assert_writable()
    current = _get("getScheduledJobScript", {"id": job_id})
    return _make_preview(
        "updateScheduledJobScript",
        {"id": job_id, "script": new_script},
        f"job:{current.get('name') or job_id}",
        current.get("script") or "",
        new_script,
    )


@mcp.tool()
def preview_listener_script_edit(listener_id: str, new_script: str) -> dict:
    """STAGE-ONLY. Preview editing a listener's script. Returns a unified diff and a
    single-use confirm_token. Nothing is written until apply_listener_script_edit."""
    _assert_writable()
    current = _get("getListenerScript", {"id": listener_id})
    return _make_preview(
        "updateListenerScript",
        {"id": listener_id, "script": new_script},
        f"listener:{current.get('name') or listener_id}",
        current.get("script") or "",
        new_script,
    )


@mcp.tool()
def preview_behaviour_script_edit(behaviour_id: str, target: str, new_script: str) -> dict:
    """STAGE-ONLY. Preview editing a behaviour script (target = "initialiser" or a
    fieldId). Returns a unified diff and a single-use confirm_token. Nothing is
    written until apply_behaviour_script_edit."""
    _assert_writable()
    current = _get("getBehaviourScript", {"behaviourId": behaviour_id, "target": target})
    return _make_preview(
        "updateBehaviourScript",
        {"behaviourId": behaviour_id, "target": target, "script": new_script},
        f"behaviour:{current.get('label') or behaviour_id}/{target}",
        current.get("script") or "",
        new_script,
    )


# --- write tools: apply (writes, requires token) -----------------------------
@mcp.tool()
def apply_job_script_edit(confirm_token: str) -> dict:
    """STAGE-ONLY. Apply a previously previewed scheduled-job edit using its
    confirm_token. Verifies the written content matches the preview."""
    return _apply(confirm_token, "updateScheduledJobScript")


@mcp.tool()
def apply_listener_script_edit(confirm_token: str) -> dict:
    """STAGE-ONLY. Apply a previously previewed listener edit using its confirm_token.
    Verifies the written content matches the preview."""
    return _apply(confirm_token, "updateListenerScript")


@mcp.tool()
def apply_behaviour_script_edit(confirm_token: str) -> dict:
    """STAGE-ONLY. Apply a previously previewed behaviour edit using its confirm_token.
    Verifies the written content matches the preview."""
    return _apply(confirm_token, "updateBehaviourScript")


if __name__ == "__main__":
    mcp.run()
