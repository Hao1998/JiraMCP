/*
 * ScriptRunner Custom REST Endpoint — listScriptListeners (READ)
 * GET /rest/scriptrunner/latest/custom/listScriptListeners
 * Returns: [{id, name, event, enabled}, ...]
 *
 * "event" is a comma-joined list of the event types the listener subscribes to.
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

listScriptListeners(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def manager = resolveBean([
                'com.onresolve.scriptrunner.listener.ScriptListenerManager',
                'com.onresolve.scriptrunner.listener.ListenerManager',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve ScriptRunner listener manager. See DISCOVERY FALLBACK."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def listeners = prop(manager, ['listeners', 'all', 'allListeners', 'scriptListeners']) ?:
                (manager.respondsTo('getListeners') ? manager.getListeners() : [])

        def out = (listeners ?: []).collect { l ->
            def events = prop(l, ['events', 'eventTypes', 'eventNames'])
            def eventStr = events instanceof Collection ?
                    events.collect { it?.class?.simpleName ?: it?.toString() }.join(", ") :
                    events?.toString()
            def disabled = prop(l, ['disabled'])
            [
                    id     : prop(l, ['id', 'fid'])?.toString(),
                    name   : prop(l, ['note', 'name', 'description'])?.toString(),
                    event  : eventStr,
                    enabled: disabled != null ? !(disabled as boolean) : (prop(l, ['enabled']) as Boolean),
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
