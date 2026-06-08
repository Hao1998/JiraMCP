/*
 * ScriptRunner Custom REST Endpoint — getScheduledJobScript (READ)
 * GET /rest/scriptrunner/latest/custom/getScheduledJobScript?id=<jobId>
 * Returns: {id, name, script}
 *
 * Proxies SR's own /rest/scriptrunner/latest/scheduled-jobs REST API.
 * SR stores inline script at FIELD_JOB_CODE.script; file-based jobs are
 * read from disk. Forwarded Bearer token + self-signed TLS bypass.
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
    if (code >= 400) throw new RuntimeException("SR API HTTP ${code}: ${body}")
    new JsonSlurper().parseText(body)
}

// Extract the inline script from the SR job payload.
// Custom scripted jobs (JiraCustomScheduledJobCommand): FIELD_JOB_CODE.script
// Canned jobs (EscalationService, etc.): no free-form script — return config as comment block
def extractScript = { job ->
    // Custom scripted job
    if (job.FIELD_JOB_CODE instanceof Map) {
        def code = job.FIELD_JOB_CODE as Map
        if (code.script) return code.script.toString()
        if (code.scriptPath) {
            def f = new File(code.scriptPath.toString())
            return f.exists() ? f.text : "// file-based; could not read: ${code.scriptPath}"
        }
    }
    // Canned / configured job — build a readable config summary
    def lines = ["// [${job.name}] — configured job (no free-form Groovy script)"]
    ['FIELD_NOTES', 'FIELD_JQL_QUERY', 'FIELD_ACTION', 'FIELD_INTERVAL',
     'FIELD_USER_ID', 'FIELD_RUN_ONCE_DATE', 'FIELD_ADDITIONAL_SCRIPT'].each { k ->
        def v = job[k]
        if (v != null) lines << "// ${k}: ${v instanceof List ? v.join(', ') : v}"
    }
    if (job.FIELD_ADDITIONAL_SCRIPT) {
        lines << ''
        lines << '// Additional Groovy script:'
        lines << job.FIELD_ADDITIONAL_SCRIPT.toString()
    }
    lines.join('\n')
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

getScheduledJobScript(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def id = queryParams.getFirst("id") as String
        if (!id) {
            return Response.status(400)
                    .entity(JsonOutput.toJson([error: "missing required query param: id"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def jobs = srGet('/rest/scriptrunner/latest/scheduled-jobs')
        def job  = (jobs ?: []).find { it.id?.toString() == id }
        if (job == null) {
            return Response.status(404)
                    .entity(JsonOutput.toJson([error: "no scheduled job with id=${id}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def out = [
                id    : job.id,
                name  : job.FIELD_NOTES ?: job.name,
                type  : job.name,
                script: extractScript(job),
        ]
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
