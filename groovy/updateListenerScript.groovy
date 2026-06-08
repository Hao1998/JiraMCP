/*
 * ScriptRunner Custom REST Endpoint — updateListenerScript (WRITE)
 * POST /rest/scriptrunner/latest/custom/updateListenerScript
 * Body: {"id": "<listenerId>", "script": "<new groovy>"}
 * Returns: {id, name, ok, oldHash, newHash}
 *
 * WRITE endpoint — stage-only, preview->apply gated by the MCP server.
 */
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
            def sr = Class.forName('com.onresolve.scriptrunner.runner.ScriptRunnerImpl')
            def c = sr.getMethod('getPluginComponent', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def setProp = { obj, List<String> names, value -> names.any { n -> try { obj."$n" = value; true } catch (ignored) { false } } }
def persist = { manager, item -> ['update', 'save', 'persist', 'store', 'createOrUpdate', 'updateListener'].any { m -> try { manager."$m"(item); true } catch (ignored) { false } } }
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
                'com.onresolve.scriptrunner.listener.ScriptListenerManager',
                'com.onresolve.scriptrunner.listener.ListenerManager',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve listener manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def listeners = prop(manager, ['listeners', 'all', 'allListeners', 'scriptListeners']) ?: (manager.respondsTo('getListeners') ? manager.getListeners() : [])
        def listener = (listeners ?: []).find { prop(it, ['id', 'fid'])?.toString() == id }
        if (listener == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no listener with id=${id}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def oldScript = prop(listener, ['scriptString', 'inline', 'scriptText', 'source'])?.toString()
        def oldHash = sha256(oldScript)
        if (!setProp(listener, ['scriptString', 'inline', 'scriptText', 'source'], newScript)) {
            return Response.status(500).entity(JsonOutput.toJson([error: "could not set inline script property on listener ${id}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def saved = persist(manager, listener)
        def out = [
                id     : id,
                name   : prop(listener, ['note', 'name', 'description'])?.toString(),
                ok     : saved,
                oldHash: oldHash,
                newHash: sha256(newScript),
        ]
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
