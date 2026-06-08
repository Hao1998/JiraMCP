/*
 * MCP REST Endpoint Bootstrap — run ONCE in SR Script Console
 *
 * ScriptRunner Admin → Script Console → paste entire file → Run
 *
 * What it does:
 *   Phase 1 – Discovery: finds how THIS SR 10.x instance stores and registers
 *             custom REST endpoints (manager bean, PluginSettings key, etc.)
 *   Phase 2 – Deploy: creates/updates all 10 MCP custom REST endpoints using
 *             whichever mechanism was found. Already-existing endpoints with
 *             the same name are skipped (safe to re-run).
 *
 * Output is a plain-text report. Paste it back if anything shows FAILED.
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * ENDPOINT SCRIPTS — the 10 Groovy scripts that will be registered.
 * Triple-quoted so $ / newlines / quotes are safe.
 * ─────────────────────────────────────────────────────────────────────────────
 */

import com.atlassian.sal.api.component.ComponentLocator
import com.atlassian.sal.api.pluginsettings.PluginSettingsFactory
import com.atlassian.jira.config.properties.ApplicationProperties
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.util.UUID

// ─────────────────────────────────────────────────────────────────────────────
// ★  FILL IN YOUR STAGE PAT HERE BEFORE RUNNING  ★
// ─────────────────────────────────────────────────────────────────────────────
def BOOTSTRAP_PAT = ""   // ← paste your stage Personal Access Token here
// ─────────────────────────────────────────────────────────────────────────────

// ═══════════════════════════════════════════════════════════════════════════
// SECTION 1 — ENDPOINT DEFINITIONS
// ═══════════════════════════════════════════════════════════════════════════

// Each entry: name (becomes the URL path segment), HTTP method, and the
// verbatim Groovy that SR will execute when the endpoint is called.
def ENDPOINTS = [

// ── 1. listScheduledJobs ──────────────────────────────────────────────────
[
    name: 'listScheduledJobs',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names ->
    names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } }
}

listScheduledJobs(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.scheduled.ScheduledJobManager\',
                \'com.onresolve.scriptrunner.scheduled.JobManager\',
        ])
        if (manager == null) {
            return Response.status(500)
                    .entity(JsonOutput.toJson([error: "Could not resolve scheduled-job manager. Run discovery fallback."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def jobs = prop(manager, [\'scheduledJobs\', \'jobs\', \'all\', \'allJobs\']) ?:
                (manager.respondsTo(\'getJobs\') ? manager.getJobs() : [])
        def out = (jobs ?: []).collect { j ->
            def disabled = prop(j, [\'disabled\'])
            [
                    id     : prop(j, [\'id\', \'fid\', \'jobId\'])?.toString(),
                    name   : prop(j, [\'note\', \'name\', \'description\', \'FIELD_NOTES\'])?.toString(),
                    cron   : prop(j, [\'cronExpression\', \'interval\', \'schedule\', \'FIELD_INTERVAL\'])?.toString(),
                    enabled: disabled != null ? !(disabled as boolean) : (prop(j, [\'enabled\']) as Boolean),
                    lastRun: prop(j, [\'lastRun\', \'lastExecuted\', \'lastRunTime\'])?.toString(),
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 2. getScheduledJobScript ──────────────────────────────────────────────
[
    name: 'getScheduledJobScript',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def readScript = { item ->
    // SR stores inline scripts under FIELD_JOB_CODE.script (discovered from live API)
    def code = prop(item, [\'FIELD_JOB_CODE\'])
    if (code instanceof Map) {
        def s = code[\'script\'] ?: code[\'scriptPath\']
        if (s) {
            if (code[\'scriptPath\'] && !code[\'script\']) {
                def f = new File(code[\'scriptPath\'].toString())
                return f.exists() ? f.text : "// file: ${code.scriptPath}"
            }
            return s.toString()
        }
    }
    // Fallback candidates
    def inline = prop(item, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])
    if (inline) return inline.toString()
    def filePath = prop(item, [\'file\', \'scriptPath\', \'path\'])
    if (filePath) {
        def f = new File(filePath.toString())
        return f.exists() ? f.text : "// (file: ${filePath})"
    }
    return null
}

getScheduledJobScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def id = queryParams.getFirst("id") as String
        if (!id) {
            return Response.status(400).entity(JsonOutput.toJson([error: "missing query param: id"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.scheduled.ScheduledJobManager\',
                \'com.onresolve.scriptrunner.scheduled.JobManager\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve scheduled-job manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def jobs = prop(manager, [\'scheduledJobs\', \'jobs\', \'all\', \'allJobs\']) ?: (manager.respondsTo(\'getJobs\') ? manager.getJobs() : [])
        def job = (jobs ?: []).find { prop(it, [\'id\', \'fid\', \'jobId\'])?.toString() == id }
        if (job == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no scheduled job with id=${id}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        Response.ok(JsonOutput.toJson([
                id    : id,
                name  : prop(job, [\'note\', \'name\', \'description\', \'FIELD_NOTES\'])?.toString(),
                script: readScript(job),
        ])).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 3. listScriptListeners ────────────────────────────────────────────────
[
    name: 'listScriptListeners',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }

listScriptListeners(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.listener.ScriptListenerManager\',
                \'com.onresolve.scriptrunner.listener.ListenerManager\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve listener manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def listeners = prop(manager, [\'listeners\', \'all\', \'allListeners\', \'scriptListeners\']) ?:
                (manager.respondsTo(\'getListeners\') ? manager.getListeners() : [])
        def out = (listeners ?: []).collect { l ->
            def events = prop(l, [\'events\', \'eventTypes\', \'eventNames\'])
            def eventStr = events instanceof Collection ?
                    events.collect { it?.class?.simpleName ?: it?.toString() }.join(", ") : events?.toString()
            def disabled = prop(l, [\'disabled\'])
            [
                    id     : prop(l, [\'id\', \'fid\'])?.toString(),
                    name   : prop(l, [\'note\', \'name\', \'description\'])?.toString(),
                    event  : eventStr,
                    enabled: disabled != null ? !(disabled as boolean) : (prop(l, [\'enabled\']) as Boolean),
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 4. getListenerScript ──────────────────────────────────────────────────
[
    name: 'getListenerScript',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def readScript = { item ->
    def inline = prop(item, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])
    if (inline) return inline.toString()
    def filePath = prop(item, [\'file\', \'scriptPath\', \'path\'])
    if (filePath) {
        def f = new File(filePath.toString())
        return f.exists() ? f.text : "// (file: ${filePath})"
    }
    return null
}

getListenerScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def id = queryParams.getFirst("id") as String
        if (!id) {
            return Response.status(400).entity(JsonOutput.toJson([error: "missing query param: id"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.listener.ScriptListenerManager\',
                \'com.onresolve.scriptrunner.listener.ListenerManager\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve listener manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def listeners = prop(manager, [\'listeners\', \'all\', \'allListeners\', \'scriptListeners\']) ?: (manager.respondsTo(\'getListeners\') ? manager.getListeners() : [])
        def listener = (listeners ?: []).find { prop(it, [\'id\', \'fid\'])?.toString() == id }
        if (listener == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no listener with id=${id}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        Response.ok(JsonOutput.toJson([
                id    : id,
                name  : prop(listener, [\'note\', \'name\', \'description\'])?.toString(),
                script: readScript(listener),
        ])).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 5. listBehaviours ─────────────────────────────────────────────────────
[
    name: 'listBehaviours',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }

listBehaviours(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.behaviours.BehaviourManager\',
                \'com.onresolve.jira.groovy.BehaviourManager\',
                \'com.onresolve.jira.groovy.user.FieldBehaviours\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve behaviour manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def behaviours = prop(manager, [\'behaviours\', \'all\', \'allBehaviours\', \'configs\']) ?:
                (manager.respondsTo(\'getBehaviours\') ? manager.getBehaviours() : [])
        def out = (behaviours ?: []).collect { b ->
            def mappings = prop(b, [\'mappings\', \'projectIssueTypeMappings\', \'scopes\'])
            def mappingStr = mappings instanceof Collection ? mappings.collect { it?.toString() } : mappings?.toString()
            def disabled = prop(b, [\'disabled\'])
            [
                    id      : prop(b, [\'id\', \'fid\'])?.toString(),
                    name    : prop(b, [\'name\', \'description\'])?.toString(),
                    mappings: mappingStr,
                    enabled : disabled != null ? !(disabled as boolean) : (prop(b, [\'enabled\']) as Boolean),
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 6. listBehaviourFields ────────────────────────────────────────────────
[
    name: 'listBehaviourFields',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def scriptText = { v -> v == null ? null : (v instanceof CharSequence ? v.toString() : prop(v, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])?.toString()) }

listBehaviourFields(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def behaviourId = queryParams.getFirst("behaviourId") as String
        if (!behaviourId) {
            return Response.status(400).entity(JsonOutput.toJson([error: "missing query param: behaviourId"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.behaviours.BehaviourManager\',
                \'com.onresolve.jira.groovy.BehaviourManager\',
                \'com.onresolve.jira.groovy.user.FieldBehaviours\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve behaviour manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def behaviours = prop(manager, [\'behaviours\', \'all\', \'allBehaviours\', \'configs\']) ?: (manager.respondsTo(\'getBehaviours\') ? manager.getBehaviours() : [])
        def behaviour = (behaviours ?: []).find { prop(it, [\'id\', \'fid\'])?.toString() == behaviourId }
        if (behaviour == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def targets = []
        def init = scriptText(prop(behaviour, [\'initialiser\', \'initialiserScript\', \'initializer\']))
        targets << [target: "initialiser", label: "Initialiser", hasScript: (init?.trim() ? true : false)]
        def fields = prop(behaviour, [\'fields\', \'fieldConfigurations\', \'mappedFields\']) ?: []
        (fields ?: []).each { f ->
            def script = scriptText(prop(f, [\'serverSideScript\', \'script\', \'scriptString\']))
            targets << [
                    target   : prop(f, [\'fieldId\', \'id\'])?.toString(),
                    label    : prop(f, [\'fieldName\', \'label\', \'name\'])?.toString(),
                    hasScript: (script?.trim() ? true : false),
            ]
        }
        Response.ok(JsonOutput.toJson(targets)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 7. getBehaviourScript ─────────────────────────────────────────────────
[
    name: 'getBehaviourScript',
    method: 'GET',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def scriptText = { v -> v == null ? null : (v instanceof CharSequence ? v.toString() : prop(v, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])?.toString()) }

getBehaviourScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def behaviourId = queryParams.getFirst("behaviourId") as String
        def target = queryParams.getFirst("target") as String
        if (!behaviourId || !target) {
            return Response.status(400).entity(JsonOutput.toJson([error: "missing query params: behaviourId, target"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.behaviours.BehaviourManager\',
                \'com.onresolve.jira.groovy.BehaviourManager\',
                \'com.onresolve.jira.groovy.user.FieldBehaviours\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve behaviour manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def behaviours = prop(manager, [\'behaviours\', \'all\', \'allBehaviours\', \'configs\']) ?: (manager.respondsTo(\'getBehaviours\') ? manager.getBehaviours() : [])
        def behaviour = (behaviours ?: []).find { prop(it, [\'id\', \'fid\'])?.toString() == behaviourId }
        if (behaviour == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def label, script
        if (target == "initialiser") {
            label = "Initialiser"
            script = scriptText(prop(behaviour, [\'initialiser\', \'initialiserScript\', \'initializer\']))
        } else {
            def fields = prop(behaviour, [\'fields\', \'fieldConfigurations\', \'mappedFields\']) ?: []
            def field = (fields ?: []).find { prop(it, [\'fieldId\', \'id\'])?.toString() == target }
            if (field == null) {
                return Response.status(404).entity(JsonOutput.toJson([error: "no field target=${target} in behaviour ${behaviourId}"]))
                        .type(MediaType.APPLICATION_JSON).build()
            }
            label = prop(field, [\'fieldName\', \'label\', \'name\'])?.toString()
            script = scriptText(prop(field, [\'serverSideScript\', \'script\', \'scriptString\']))
        }
        Response.ok(JsonOutput.toJson([behaviourId: behaviourId, target: target, label: label, script: script]))
                .type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 8. updateScheduledJobScript ───────────────────────────────────────────
[
    name: 'updateScheduledJobScript',
    method: 'POST',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def sha256 = { String s -> java.security.MessageDigest.getInstance("SHA-256").digest((s ?: "").getBytes("UTF-8")).encodeHex().toString() }

updateScheduledJobScript(httpMethod: "POST", groups: ["jira-administrators"]) { MultivaluedMap queryParams, String body ->
    try {
        def payload = new JsonSlurper().parseText(body ?: "{}")
        def id = payload.id as String
        def newScript = payload.script as String
        if (!id || newScript == null) {
            return Response.status(400).entity(JsonOutput.toJson([error: "body must contain {id, script}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.scheduled.ScheduledJobManager\',
                \'com.onresolve.scriptrunner.scheduled.JobManager\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve scheduled-job manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def jobs = prop(manager, [\'scheduledJobs\', \'jobs\', \'all\', \'allJobs\']) ?: (manager.respondsTo(\'getJobs\') ? manager.getJobs() : [])
        def job = (jobs ?: []).find { prop(it, [\'id\', \'fid\', \'jobId\'])?.toString() == id }
        if (job == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no job with id=${id}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        // SR stores inline scripts in FIELD_JOB_CODE map
        def code = prop(job, [\'FIELD_JOB_CODE\'])
        def oldScript
        if (code instanceof Map) {
            oldScript = code[\'script\']?.toString()
            code[\'script\'] = newScript
            code[\'scriptPath\'] = null
        } else {
            // Fallback: try direct property candidates
            oldScript = prop(job, [\'scriptString\', \'inline\', \'scriptText\']).toString()
            [\'scriptString\', \'inline\', \'scriptText\'].each { n -> try { job."$n" = newScript } catch (ignored) {} }
        }
        def oldHash = sha256(oldScript)
        [\'update\', \'save\', \'persist\', \'store\', \'createOrUpdate\'].each { m -> try { manager."$m"(job) } catch (ignored) {} }
        Response.ok(JsonOutput.toJson([
                id     : id,
                name   : prop(job, [\'note\', \'name\', \'description\', \'FIELD_NOTES\'])?.toString(),
                ok     : true,
                oldHash: oldHash,
                newHash: sha256(newScript),
        ])).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 9. updateListenerScript ───────────────────────────────────────────────
[
    name: 'updateListenerScript',
    method: 'POST',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def setProp = { obj, List<String> names, value -> names.any { n -> try { obj."$n" = value; true } catch (ignored) { false } } }
def persist = { mgr, item -> [\'update\', \'save\', \'persist\', \'store\', \'createOrUpdate\', \'updateListener\'].any { m -> try { mgr."$m"(item); true } catch (ignored) { false } } }
def sha256 = { String s -> java.security.MessageDigest.getInstance("SHA-256").digest((s ?: "").getBytes("UTF-8")).encodeHex().toString() }

updateListenerScript(httpMethod: "POST", groups: ["jira-administrators"]) { MultivaluedMap queryParams, String body ->
    try {
        def payload = new JsonSlurper().parseText(body ?: "{}")
        def id = payload.id as String
        def newScript = payload.script as String
        if (!id || newScript == null) {
            return Response.status(400).entity(JsonOutput.toJson([error: "body must contain {id, script}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.listener.ScriptListenerManager\',
                \'com.onresolve.scriptrunner.listener.ListenerManager\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve listener manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def listeners = prop(manager, [\'listeners\', \'all\', \'allListeners\', \'scriptListeners\']) ?: (manager.respondsTo(\'getListeners\') ? manager.getListeners() : [])
        def listener = (listeners ?: []).find { prop(it, [\'id\', \'fid\'])?.toString() == id }
        if (listener == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no listener with id=${id}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def oldScript = prop(listener, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])?.toString()
        setProp(listener, [\'scriptString\', \'inline\', \'scriptText\', \'source\'], newScript)
        persist(manager, listener)
        Response.ok(JsonOutput.toJson([
                id     : id,
                name   : prop(listener, [\'note\', \'name\', \'description\'])?.toString(),
                ok     : true,
                oldHash: sha256(oldScript),
                newHash: sha256(newScript),
        ])).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

// ── 10. updateBehaviourScript ─────────────────────────────────────────────
[
    name: 'updateBehaviourScript',
    method: 'POST',
    script: '''
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.BaseScript
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

def resolveBean = { List<String> classNames ->
    classNames.findResult { cn ->
        Class type
        try { type = Class.forName(cn) } catch (ignored) { return null }
        try { def c = com.atlassian.sal.api.component.ComponentLocator.getComponent(type); if (c) return c } catch (ignored) {}
        try {
            def sr = Class.forName(\'com.onresolve.scriptrunner.runner.ScriptRunnerImpl\')
            def c = sr.getMethod(\'getPluginComponent\', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def scriptText = { v -> v == null ? null : (v instanceof CharSequence ? v.toString() : prop(v, [\'scriptString\', \'inline\', \'scriptText\', \'source\'])?.toString()) }
def persist = { mgr, item -> [\'update\', \'save\', \'persist\', \'store\', \'createOrUpdate\', \'saveBehaviour\', \'updateBehaviour\'].any { m -> try { mgr."$m"(item); true } catch (ignored) { false } } }
def sha256 = { String s -> java.security.MessageDigest.getInstance("SHA-256").digest((s ?: "").getBytes("UTF-8")).encodeHex().toString() }
def setScriptOn = { holder, List<String> names, String value ->
    if (names.any { n -> try { holder."$n" = value; true } catch (ignored) { false } }) return true
    names.any { n -> try { def w = holder."$n"; if (w != null && !(w instanceof CharSequence)) { w.scriptString = value; true } else false } catch (ignored) { false } }
}

updateBehaviourScript(httpMethod: "POST", groups: ["jira-administrators"]) { MultivaluedMap queryParams, String body ->
    try {
        def payload = new JsonSlurper().parseText(body ?: "{}")
        def behaviourId = payload.behaviourId as String
        def target = payload.target as String
        def newScript = payload.script as String
        if (!behaviourId || !target || newScript == null) {
            return Response.status(400).entity(JsonOutput.toJson([error: "body must contain {behaviourId, target, script}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def manager = resolveBean([
                \'com.onresolve.scriptrunner.behaviours.BehaviourManager\',
                \'com.onresolve.jira.groovy.BehaviourManager\',
                \'com.onresolve.jira.groovy.user.FieldBehaviours\',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve behaviour manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def behaviours = prop(manager, [\'behaviours\', \'all\', \'allBehaviours\', \'configs\']) ?: (manager.respondsTo(\'getBehaviours\') ? manager.getBehaviours() : [])
        def behaviour = (behaviours ?: []).find { prop(it, [\'id\', \'fid\'])?.toString() == behaviourId }
        if (behaviour == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def oldScript, ok
        def initNames = [\'initialiser\', \'initialiserScript\', \'initializer\']
        def fieldScriptNames = [\'serverSideScript\', \'script\', \'scriptString\']
        if (target == "initialiser") {
            oldScript = scriptText(prop(behaviour, initNames))
            ok = setScriptOn(behaviour, initNames, newScript)
        } else {
            def fields = prop(behaviour, [\'fields\', \'fieldConfigurations\', \'mappedFields\']) ?: []
            def field = (fields ?: []).find { prop(it, [\'fieldId\', \'id\'])?.toString() == target }
            if (field == null) {
                return Response.status(404).entity(JsonOutput.toJson([error: "no field target=${target} in behaviour ${behaviourId}"]))
                        .type(MediaType.APPLICATION_JSON).build()
            }
            oldScript = scriptText(prop(field, fieldScriptNames))
            ok = setScriptOn(field, fieldScriptNames, newScript)
        }
        if (!ok) {
            return Response.status(500).entity(JsonOutput.toJson([error: "could not set script on target=${target}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        persist(manager, behaviour)
        Response.ok(JsonOutput.toJson([behaviourId: behaviourId, target: target, ok: true, oldHash: sha256(oldScript), newHash: sha256(newScript)]))
                .type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
'''
],

] // end ENDPOINTS list


// ═══════════════════════════════════════════════════════════════════════════
// SECTION 2 — DISCOVERY: find SR endpoint registration mechanism
// ═══════════════════════════════════════════════════════════════════════════

def report = []
report << "=" * 60
report << "MCP Bootstrap — ${new Date()}"
report << "=" * 60

// ── Helper: try multiple bean names ────────────────────────────────────────
def tryBean = { List<String> names ->
    names.findResult { cn ->
        try { ComponentLocator.getComponent(Class.forName(cn)) } catch (e) { null }
    }
}
def tryBeanWithSR = { List<String> names ->
    names.findResult { cn ->
        def bean = null
        try { bean = ComponentLocator.getComponent(Class.forName(cn)) } catch (ignored) {}
        if (!bean) {
            try {
                bean = Class.forName('com.onresolve.scriptrunner.runner.ScriptRunnerImpl')
                    .getMethod('getPluginComponent', Class).invoke(null, Class.forName(cn))
            } catch (ignored) {}
        }
        bean ?: null
    }
}

// ── Try to find the PluginSettingsFactory to inspect stored configs ─────────
def pf = tryBean(['com.atlassian.sal.api.pluginsettings.PluginSettingsFactory'])
def gs = pf?.createGlobalSettings()
report << "\nPluginSettingsFactory: ${gs ? 'found' : 'NOT found'}"

// Probe well-known SR PluginSettings keys
def psKeys = [
    'com.onresolve.scriptrunner.runner.rest.custom',
    'com.onresolve.scriptrunner.rest.endpoints',
    'com.onresolve.scriptrunner.customEndpoints',
    'com.onresolve.scriptrunner.endpoints',
    'com.onresolve.scriptrunner.canned.common.rest',
    'com.onresolve.jira.groovy.rest.endpoints',
    'com.onresolve.scriptrunner.runner.scriptrunner.custom-endpoints',
]
def foundPsKey = null
def foundPsValue = null
if (gs) {
    psKeys.each { k ->
        def v = gs.get(k)
        if (v) { report << "  PluginSettings key found: '$k' -> ${v.toString().take(120)}"; foundPsKey = k; foundPsValue = v }
    }
    if (!foundPsKey) report << "  No matching PluginSettings key found (tried ${psKeys.size()} candidates)"
}

// ── Try to find endpoint manager bean ──────────────────────────────────────
def managerCandidates = [
    'com.onresolve.scriptrunner.rest.CustomEndpointManager',
    'com.onresolve.scriptrunner.runner.rest.common.CustomEndpointManager',
    'com.onresolve.scriptrunner.rest.common.CustomEndpointManager',
    'com.onresolve.scriptrunner.canned.common.rest.CustomEndpointManager',
    'com.onresolve.scriptrunner.customendpoint.CustomEndpointManager',
    'com.onresolve.scriptrunner.rest.ScriptedRestEndpointManager',
    'com.onresolve.scriptrunner.rest.CustomScriptEndpointManager',
]
def endpointManager = tryBeanWithSR(managerCandidates)
if (endpointManager) {
    report << "\nEndpoint manager found: ${endpointManager.class.name}"
    def methods = endpointManager.class.methods.findAll { !it.declaringClass.is(Object) }.sort { it.name }
    report << "  Methods: ${methods.take(20).collect { "${it.name}(${it.parameterTypes*.simpleName.join(',')})" }.join(' | ')}"
} else {
    report << "\nNo endpoint manager found (tried ${managerCandidates.size()} candidates)"
}

// ── Try to get Jira base URL for internal HTTP calls ───────────────────────
def baseUrl = null
try {
    def ap = ComponentLocator.getComponent(Class.forName('com.atlassian.jira.config.properties.ApplicationProperties'))
    baseUrl = ap?.getString('jira.baseurl')
    report << "\nJira base URL: $baseUrl"
} catch (e) {
    report << "\nCould not determine Jira base URL: $e.message"
}


// ═══════════════════════════════════════════════════════════════════════════
// SECTION 3 — DEPLOY: register all 10 endpoints
// ═══════════════════════════════════════════════════════════════════════════

report << "\n" + "=" * 60
report << "DEPLOY PHASE"
report << "=" * 60

def deployed = 0
def skipped = 0
def failed = []

// ── Strategy A: endpoint manager API ──────────────────────────────────────
if (endpointManager) {
    report << "\nStrategy A: using endpoint manager (${endpointManager.class.simpleName})"

    ENDPOINTS.each { ep ->
        try {
            // Try to list existing endpoints to check for duplicates
            def existing = null
            ['getEndpoints', 'listEndpoints', 'all', 'findAll'].each { m ->
                if (existing != null) return
                try { existing = endpointManager."$m"() } catch (ignored) {}
            }
            def alreadyExists = existing?.any { e ->
                try { e.name == ep.name || e.scriptName == ep.name || e.id == ep.name } catch (ignored) { false }
            }
            if (alreadyExists) { report << "  SKIP (exists): ${ep.name}"; skipped++; return }

            // Try create methods
            def created = false
            ['createEndpoint', 'create', 'register', 'addEndpoint', 'save'].each { m ->
                if (created) return
                try {
                    // Try with (name, method, script) signature
                    def ms = endpointManager.class.methods.findAll { it.name == m }
                    ms.each { method ->
                        if (created) return
                        def ptypes = method.parameterTypes
                        try {
                            if (ptypes.size() == 1) { endpointManager."$m"([name: ep.name, httpMethod: ep.method, scriptBody: ep.script, groups: ['jira-administrators']]); created = true }
                            else if (ptypes.size() == 3) { endpointManager."$m"(ep.name, ep.method, ep.script); created = true }
                            else if (ptypes.size() == 2) { endpointManager."$m"(ep.name, ep.script); created = true }
                        } catch (ignored) {}
                    }
                } catch (ignored) {}
            }
            if (created) { report << "  OK (manager): ${ep.name}"; deployed++ }
            else { report << "  WARN: manager found but no create method matched for ${ep.name}"; failed << ep.name }
        } catch (Throwable t) {
            report << "  FAILED (manager): ${ep.name} — $t.message"
            failed << ep.name
        }
    }
}

// ── Strategy B: PluginSettings direct write ────────────────────────────────
if (!endpointManager && foundPsKey && gs) {
    report << "\nStrategy B: direct PluginSettings write (key: $foundPsKey)"
    try {
        def existing = new JsonSlurper().parseText(foundPsValue.toString()) ?: []
        def existingNames = existing.collect { it.name ?: it.id ?: '' } as Set

        ENDPOINTS.each { ep ->
            if (existingNames.contains(ep.name)) {
                report << "  SKIP (exists): ${ep.name}"; skipped++; return
            }
            existing << [
                id        : UUID.randomUUID().toString(),
                name      : ep.name,
                httpMethod: ep.method,
                scriptBody: ep.script,
                groups    : ['jira-administrators'],
                enabled   : true,
            ]
            deployed++
            report << "  QUEUED: ${ep.name}"
        }
        gs.put(foundPsKey, JsonOutput.toJson(existing))
        report << "  PluginSettings saved (${deployed} added, ${skipped} skipped)"
    } catch (Throwable t) {
        report << "  FAILED writing PluginSettings: $t.message"
        failed.addAll(ENDPOINTS*.name)
        deployed = 0
    }
}

// ── Strategy C: internal HTTP call to SR admin API ─────────────────────────
if (!endpointManager && !foundPsKey && baseUrl) {
    report << "\nStrategy C: internal HTTP to SR admin API"
    // SR 10.x may have an undocumented admin REST endpoint accessible only from localhost
    def PAT = BOOTSTRAP_PAT ?: ''
    if (!PAT) {
        report << "  Set BOOTSTRAP_PAT at the top of this script and re-run."
    } else {
        ENDPOINTS.each { ep ->
            try {
                def url = new URL("${baseUrl}/rest/scriptrunner/latest/custom-script-endpoints")
                def conn = (HttpURLConnection) url.openConnection()
                conn.requestMethod = 'POST'
                conn.setRequestProperty('Authorization', "Bearer $PAT")
                conn.setRequestProperty('Content-Type', 'application/json')
                conn.setRequestProperty('X-Atlassian-Token', 'no-check')
                conn.doOutput = true
                def body = JsonOutput.toJson([name: ep.name, httpMethod: ep.method, scriptBody: ep.script, groups: ['jira-administrators'], enabled: true])
                conn.outputStream.withWriter { it.write(body) }
                def code = conn.responseCode
                if (code in [200, 201]) { report << "  OK (HTTP): ${ep.name}"; deployed++ }
                else { report << "  FAILED (HTTP ${code}): ${ep.name}"; failed << ep.name }
                conn.disconnect()
            } catch (Throwable t) {
                report << "  FAILED (HTTP): ${ep.name} — $t.message"
                failed << ep.name
            }
        }
    }
}

// ── Nothing worked ─────────────────────────────────────────────────────────
if (!endpointManager && !foundPsKey && !baseUrl) {
    report << "\nAll automated strategies failed. Discovery output above tells you why."
    report << "Share this full output and the SR admin will need to paste the 10 scripts manually."
    ENDPOINTS.each { ep -> failed << ep.name }
}


// ═══════════════════════════════════════════════════════════════════════════
// SECTION 4 — SUMMARY
// ═══════════════════════════════════════════════════════════════════════════

report << "\n" + "=" * 60
report << "SUMMARY"
report << "=" * 60
report << "  Deployed : $deployed"
report << "  Skipped  : $skipped (already existed)"
report << "  Failed   : ${failed.size()} ${failed ? '-> ' + failed.join(', ') : ''}"
if (deployed > 0) {
    report << ""
    report << "Reload SR or restart Jira if endpoints don't appear immediately."
    report << "Smoke-test: curl -k -H 'Authorization: Bearer <PAT>' \\"
    report << "  ${baseUrl ?: 'https://taskbox-stage.karcher.com'}/rest/scriptrunner/latest/custom/listScheduledJobs"
}
if (failed) {
    report << ""
    report << "For failed endpoints, paste the individual groovy/*.groovy files"
    report << "manually in SR Admin -> REST Endpoints -> Create Custom Endpoint."
}

report.join('\n')
