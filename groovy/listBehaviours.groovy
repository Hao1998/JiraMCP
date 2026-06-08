/*
 * ScriptRunner Custom REST Endpoint — listBehaviours (READ)
 * GET /rest/scriptrunner/latest/custom/listBehaviours
 * Returns: [{id, name, projects, enabled}, ...]
 *
 * Proxies SR's own /rest/scriptrunner/latest/behaviours REST API,
 * forwarding the incoming Bearer token and bypassing the self-signed cert.
 * Add ?raw=true to see the first behaviour's raw field names for diagnostics.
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

// ── Endpoint ─────────────────────────────────────────────────────────────────

listBehaviours(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        // Behaviours live under their own REST namespace, not /rest/scriptrunner/latest/
        // Try the known paths in order until one returns 200
        def candidatePaths = [
            '/rest/scriptrunner/behaviours/1.0/admin/behaviour',
            '/rest/scriptrunner/behaviours/latest/admin/behaviour',
            '/rest/scriptrunner/behaviours/1.0/behaviour',
            '/rest/scriptrunner/behaviours/latest/config',
        ]
        def result = candidatePaths.findResult { path ->
            def r = srGet(path)
            r.status == 200 ? r : null
        }
        if (!result) {
            def probeResults = candidatePaths.collect { path -> "${path} → HTTP ${srGet(path).status}" }
            return Response.status(404)
                    .entity(JsonOutput.toJson([
                        error : "Could not find behaviours REST API — all candidate paths returned non-200",
                        probed: probeResults,
                    ])).type(MediaType.APPLICATION_JSON).build()
        }

        def behaviours = new JsonSlurper().parseText(result.body)

        // ?raw=true — dump first item's keys for field name discovery
        if (queryParams.getFirst('raw') == 'true') {
            def sample = (behaviours instanceof List ? behaviours : behaviours?.values()?.flatten())[0]
            return Response.ok(JsonOutput.toJson([
                _keys       : sample?.keySet()?.sort(),
                _firstItem  : sample,
            ])).type(MediaType.APPLICATION_JSON).build()
        }

        // Behaviours may be returned as a list or as a map keyed by project
        def list = behaviours instanceof List ? behaviours : behaviours?.values()?.flatten() ?: []

        def out = list.collect { b ->
            [
                id      : b.id,
                name    : b.name,
                description: b.description,
                mappings: b.mappings,           // project/issue-type scope mappings
                enabled : !(b.disabled as boolean),
                fields  : (b.fields ?: []).collect { f -> [id: f.id, name: f.name ?: f.id] },
                hasInit : b.init?.validatorScript?.script != null,
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
