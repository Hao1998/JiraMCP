/*
 * ScriptRunner Custom REST Endpoint — getBehaviourScript (READ)
 * GET /rest/scriptrunner/latest/custom/getBehaviourScript?behaviourId=<id>&target=<initialiser|fieldId>
 * Returns: {behaviourId, target, label, script}
 *
 * target = "initialiser" → behaviour initialiser script
 * target = <fieldId>     → that field's server-side script
 *
 * Proxies SR's own /rest/scriptrunner/latest/behaviours REST API.
 * Add ?raw=true to dump the raw behaviour object for field name discovery.
 */
import com.onresolve.scriptrunner.runner.rest.common.CustomEndpointDelegate
import com.atlassian.jira.component.ComponentAccessor
import com.atlassian.jira.config.properties.APKeys
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.BaseScript
import javax.net.ssl.*
import javax.ws.rs.core.MediaType
import javax.ws.rs.core.MultivaluedMap
import javax.ws.rs.core.Response

@BaseScript CustomEndpointDelegate delegate

// ── Helpers ──────────────────────────────────────────────────────────────────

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

def srGet = { String path ->
    def baseUrl = ComponentAccessor.applicationProperties.getString(APKeys.JIRA_BASEURL)
    def auth    = forwardAuth()
    def conn    = new URL("${baseUrl}${path}").openConnection() as HttpURLConnection
    if (conn instanceof HttpsURLConnection) {
        def tm = [checkClientTrusted: {a,b->}, checkServerTrusted: {a,b->},
                  getAcceptedIssuers: {[] as java.security.cert.X509Certificate[]}] as X509TrustManager
        def sc = SSLContext.getInstance('TLS')
        sc.init(null, [tm] as TrustManager[], null)
        def https = conn as HttpsURLConnection
        https.setSSLSocketFactory(sc.socketFactory)
        https.setHostnameVerifier({h, s -> true} as HostnameVerifier)
    }
    conn.requestMethod = 'GET'
    if (auth) conn.setRequestProperty('Authorization', auth)
    conn.setRequestProperty('Accept', 'application/json')
    def code = conn.responseCode
    def body = (code < 400 ? conn.inputStream : conn.errorStream)?.text ?: ''
    conn.disconnect()
    [status: code, body: body]
}

// Extract script from a validatorScript block: {script: "...", scriptPath: "..."}
def extractValidatorScript = { vs ->
    if (!vs) return ''
    if (vs.script) return vs.script.toString()
    if (vs.scriptPath) {
        def f = new File(vs.scriptPath.toString())
        return f.exists() ? f.text : "// file-based; could not read: ${vs.scriptPath}"
    }
    return ''
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

getBehaviourScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def behaviourId = queryParams.getFirst('behaviourId') as String
        def target      = queryParams.getFirst('target') as String
        if (!behaviourId || !target) {
            return Response.status(400)
                    .entity(JsonOutput.toJson([error: "missing required query params: behaviourId, target"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        // Behaviours use /rest/scriptrunner/behaviours/ not /rest/scriptrunner/latest/
        // Try direct single-item URL first (faster), then fall back to list scan
        def behaviour = null
        def singleCandidates = [
            "/rest/scriptrunner/behaviours/1.0/admin/behaviour/${behaviourId}",
            "/rest/scriptrunner/behaviours/latest/admin/behaviour/${behaviourId}",
            "/rest/scriptrunner/behaviours/latest/config/${behaviourId}",
        ]
        def singleResult = singleCandidates.findResult { path ->
            def r = srGet(path)
            r.status == 200 ? r : null
        }
        if (singleResult) {
            behaviour = new JsonSlurper().parseText(singleResult.body)
        } else {
            // Fall back to listing all and filtering
            def listCandidates = [
                '/rest/scriptrunner/behaviours/1.0/admin/behaviour',
                '/rest/scriptrunner/behaviours/latest/admin/behaviour',
                '/rest/scriptrunner/behaviours/latest/config',
            ]
            def listResult = listCandidates.findResult { path ->
                def r = srGet(path)
                r.status == 200 ? r : null
            }
            if (!listResult) {
                return Response.status(404)
                        .entity(JsonOutput.toJson([error: "Could not reach behaviours REST API on any known path"]))
                        .type(MediaType.APPLICATION_JSON).build()
            }
            def all  = new JsonSlurper().parseText(listResult.body)
            def list = all instanceof List ? all : all?.values()?.flatten() ?: []
            behaviour = list.find { (it.id ?: it.fid)?.toString() == behaviourId }
        }

        if (behaviour == null) {
            return Response.status(404)
                    .entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        // ?raw=true — dump the raw object so we can identify field names
        if (queryParams.getFirst('raw') == 'true') {
            return Response.ok(JsonOutput.toJson([
                _keys    : behaviour?.keySet()?.sort(),
                _behaviour: behaviour,
            ])).type(MediaType.APPLICATION_JSON).build()
        }

        def label, script
        if (target == 'initialiser') {
            label  = 'Initialiser'
            script = extractValidatorScript(behaviour.init?.validatorScript)
        } else {
            def fields = behaviour.fields ?: []
            def field  = (fields as List).find { it.id?.toString() == target }
            if (field == null) {
                return Response.status(404)
                        .entity(JsonOutput.toJson([
                            error       : "no field with id=${target} in behaviour ${behaviourId}".toString(),
                            availableIds: (fields as List).collect { it.id }
                        ])).type(MediaType.APPLICATION_JSON).build()
            }
            label  = field.name ?: field.id
            script = extractValidatorScript(field.validatorScript)
        }

        def out = [behaviourId: behaviourId, target: target, label: label, script: script ?: '']
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
