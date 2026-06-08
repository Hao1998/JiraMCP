/*
 * ScriptRunner Custom REST Endpoint — getListenerScript (READ)
 * GET /rest/scriptrunner/latest/custom/getListenerScript?id=<listenerId>
 * Returns: {id, name, script}
 *
 * Reads the inline Groovy of a script listener (or its referenced file).
 * See version-risk note + DISCOVERY FALLBACK in listScheduledJobs.groovy.
 */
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
            def sr = Class.forName('com.onresolve.scriptrunner.runner.ScriptRunnerImpl')
            def c = sr.getMethod('getPluginComponent', Class).invoke(null, type)
            if (c) return c
        } catch (ignored) {}
        return null
    }
}
def prop = { obj, List<String> names -> names.findResult { n -> try { def v = obj."$n"; v != null ? v : null } catch (ignored) { null } } }
def readScript = { item ->
    def inline = prop(item, ['scriptString', 'inline', 'scriptText', 'source'])
    if (inline) return inline.toString()
    def filePath = prop(item, ['file', 'scriptPath', 'path'])
    if (filePath) {
        def f = new File(filePath.toString())
        if (f.exists()) return f.text
        return "// (file-based listener; could not read path: ${filePath})".toString()
    }
    return null
}

getListenerScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def id = queryParams.getFirst("id") as String
        if (!id) {
            return Response.status(400).entity(JsonOutput.toJson([error: "missing required query param: id"]))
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
        def out = [
                id    : id,
                name  : prop(listener, ['note', 'name', 'description'])?.toString(),
                script: readScript(listener),
        ]
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
