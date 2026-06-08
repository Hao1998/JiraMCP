/*
 * ScriptRunner Custom REST Endpoint — updateBehaviourScript (WRITE)
 * POST /rest/scriptrunner/latest/custom/updateBehaviourScript
 * Body: {"behaviourId": "<id>", "target": "<initialiser|fieldId>", "script": "<new groovy>"}
 * Returns: {behaviourId, target, ok, oldHash, newHash}
 *
 * WRITE endpoint — stage-only, preview->apply gated by the MCP server.
 * Highest version risk (nested behaviour model). The script value on a behaviour
 * may be a plain String or an object wrapping .scriptString; both are handled.
 * Verify with the DISCOVERY FALLBACK in listBehaviours.groovy before relying on it.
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
def scriptText = { v -> v == null ? null : (v instanceof CharSequence ? v.toString() : (prop(v, ['scriptString', 'inline', 'scriptText', 'source'])?.toString())) }
def persist = { manager, item -> ['update', 'save', 'persist', 'store', 'createOrUpdate', 'saveBehaviour', 'updateBehaviour'].any { m -> try { manager."$m"(item); true } catch (ignored) { false } } }
def sha256 = { String s -> java.security.MessageDigest.getInstance("SHA-256").digest((s ?: "").getBytes("UTF-8")).encodeHex().toString() }
// Set a script on a holder: try direct String property, else nested wrapper.scriptString.
def setScriptOn = { holder, List<String> names, String value ->
    if (names.any { n -> try { holder."$n" = value; true } catch (ignored) { false } }) return true
    return names.any { n ->
        try { def w = holder."$n"; if (w != null && !(w instanceof CharSequence)) { w.scriptString = value; true } else false }
        catch (ignored) { false }
    }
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
                'com.onresolve.scriptrunner.behaviours.BehaviourManager',
                'com.onresolve.jira.groovy.BehaviourManager',
                'com.onresolve.jira.groovy.user.FieldBehaviours',
        ])
        if (manager == null) {
            return Response.status(500).entity(JsonOutput.toJson([error: "Could not resolve behaviour manager."]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def behaviours = prop(manager, ['behaviours', 'all', 'allBehaviours', 'configs']) ?: (manager.respondsTo('getBehaviours') ? manager.getBehaviours() : [])
        def behaviour = (behaviours ?: []).find { prop(it, ['id', 'fid'])?.toString() == behaviourId }
        if (behaviour == null) {
            return Response.status(404).entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def oldScript, ok
        def initNames = ['initialiser', 'initialiserScript', 'initializer']
        def fieldScriptNames = ['serverSideScript', 'script', 'scriptString']
        if (target == "initialiser") {
            oldScript = scriptText(prop(behaviour, initNames))
            ok = setScriptOn(behaviour, initNames, newScript)
        } else {
            def fields = prop(behaviour, ['fields', 'fieldConfigurations', 'mappedFields']) ?: []
            def field = (fields ?: []).find { prop(it, ['fieldId', 'id'])?.toString() == target }
            if (field == null) {
                return Response.status(404).entity(JsonOutput.toJson([error: "no field target=${target} in behaviour ${behaviourId}".toString()]))
                        .type(MediaType.APPLICATION_JSON).build()
            }
            oldScript = scriptText(prop(field, fieldScriptNames))
            ok = setScriptOn(field, fieldScriptNames, newScript)
        }
        if (!ok) {
            return Response.status(500).entity(JsonOutput.toJson([error: "could not set script on target=${target}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def saved = persist(manager, behaviour)
        def out = [
                behaviourId: behaviourId,
                target     : target,
                ok         : saved,
                oldHash    : sha256(oldScript),
                newHash    : sha256(newScript),
        ]
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500).entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
