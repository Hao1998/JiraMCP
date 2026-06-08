/*
 * ScriptRunner Custom REST Endpoint — listBehaviourFields (READ)
 * GET /rest/scriptrunner/latest/custom/listBehaviourFields?behaviourId=<id>
 * Returns: [{target, label, hasScript}, ...]   (always includes target="initialiser")
 *
 * Enumerates the addressable script targets within one behaviour so callers can
 * pick a "target" for getBehaviourScript / updateBehaviourScript.
 * "target" is either the literal "initialiser" or a field id (e.g. "summary").
 *
 * Proxies /rest/scriptrunner/behaviours/1.0/admin/behaviour REST API.
 * Real structure (confirmed from live API):
 *   behaviour.init.validatorScript.script  → initialiser script
 *   behaviour.fields[].id                  → fieldId (= target)
 *   behaviour.fields[].name                → display name
 *   behaviour.fields[].validatorScript.script → field script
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

def fetchBehaviour = { String behaviourId ->
    def singleCandidates = [
        "/rest/scriptrunner/behaviours/1.0/admin/behaviour/${behaviourId}",
        "/rest/scriptrunner/behaviours/latest/admin/behaviour/${behaviourId}",
        "/rest/scriptrunner/behaviours/latest/config/${behaviourId}",
    ]
    def r = singleCandidates.findResult { path ->
        def res = srGet(path)
        res.status == 200 ? res : null
    }
    if (r) return new JsonSlurper().parseText(r.body)

    // Fall back to list scan
    def listCandidates = [
        '/rest/scriptrunner/behaviours/1.0/admin/behaviour',
        '/rest/scriptrunner/behaviours/latest/admin/behaviour',
        '/rest/scriptrunner/behaviours/latest/config',
    ]
    def lr = listCandidates.findResult { path ->
        def res = srGet(path)
        res.status == 200 ? res : null
    }
    if (!lr) return null
    def all  = new JsonSlurper().parseText(lr.body)
    def list = all instanceof List ? all : all?.values()?.flatten() ?: []
    return list.find { it.id?.toString() == behaviourId }
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

listBehaviourFields(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def behaviourId = queryParams.getFirst('behaviourId') as String
        if (!behaviourId) {
            return Response.status(400)
                    .entity(JsonOutput.toJson([error: "missing required query param: behaviourId"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def behaviour = fetchBehaviour(behaviourId)
        if (behaviour == null) {
            return Response.status(404)
                    .entity(JsonOutput.toJson([error: "no behaviour with id=${behaviourId}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def targets = []

        // Initialiser
        def initScript = behaviour.init?.validatorScript?.script ?: ''
        targets << [target: 'initialiser', label: 'Initialiser', hasScript: initScript.trim().length() > 0]

        // Per-field scripts
        (behaviour.fields ?: []).each { f ->
            def fieldScript = f.validatorScript?.script ?: ''
            targets << [
                target   : f.id,
                label    : f.name ?: f.id,
                hasScript: fieldScript.trim().length() > 0,
            ]
        }

        Response.ok(JsonOutput.toJson(targets)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
