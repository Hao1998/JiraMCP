/*
 * ScriptRunner Custom REST Endpoint — listScheduledJobs (READ)
 * GET /rest/scriptrunner/latest/custom/listScheduledJobs
 * Returns: [{id, name, cron, enabled, lastRun}, ...]
 *
 * Proxies SR's own /rest/scriptrunner/latest/scheduled-jobs REST API,
 * forwarding the incoming Bearer token and bypassing the self-signed cert.
 * No internal bean required — works across all SR 10.x builds.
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

// Extract the incoming Authorization header so we can forward it to the SR REST API.
def forwardAuth = {
    // Try Jira's own thread-local request tracker first (reliable in JAX-RS context)
    try {
        def req = Class.forName('com.atlassian.jira.web.ExecutingHttpRequest')
                       .getMethod('get').invoke(null)
        def h = req?.getHeader('Authorization')
        if (h) return h
    } catch (ignored) {}
    // Fallback: Spring MVC RequestContextHolder
    try {
        def attrs = Class.forName('org.springframework.web.context.request.RequestContextHolder')
                         .getMethod('getRequestAttributes').invoke(null)
        return attrs?.class?.getMethod('getRequest')?.invoke(attrs)?.getHeader('Authorization')
    } catch (ignored) {}
    return null
}

// GET the SR REST API, bypassing self-signed TLS cert.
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
    if (code >= 400) throw new RuntimeException("SR API HTTP ${code}: ${body}")
    new JsonSlurper().parseText(body)
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

listScheduledJobs(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def jobs = srGet('/rest/scriptrunner/latest/scheduled-jobs')

        // ?raw=true — return the first job's keys so we can find the real field names
        if (queryParams.getFirst('raw') == 'true') {
            def sample = (jobs ?: [])[0]
            return Response.ok(JsonOutput.toJson([
                _keys     : sample?.keySet()?.sort(),
                _firstJob : sample,
            ])).type(MediaType.APPLICATION_JSON).build()
        }

        def out  = (jobs ?: []).collect { j ->
            [
                id     : j.id,
                name   : j.FIELD_NOTES ?: j.name,          // FIELD_NOTES = user description; name = type
                type   : j.name,                            // e.g. "Escalation service", "Scripted job"
                cron   : j.FIELD_INTERVAL,                  // cron expression
                enabled: !(j.disabled as boolean),
                nextRun: j.nextRunTime,                     // epoch ms; null if not scheduled yet
            ]
        }
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
