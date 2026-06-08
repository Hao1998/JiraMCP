/*
 * ScriptRunner Custom REST Endpoint — updateScheduledJobScript (WRITE)
 * POST /rest/scriptrunner/latest/custom/updateScheduledJobScript
 * Body: {"id": "<jobId>", "script": "<new groovy>"}
 * Returns: {id, name, ok, oldHash, newHash}
 *
 * WRITE endpoint — stage-only, preview->apply gated by the MCP server.
 *
 * Strategy:
 *  1. GET the full job object from /rest/scriptrunner/latest/scheduled-jobs
 *  2. Replace FIELD_JOB_CODE.script with the new script
 *  3. POST the modified job back. The job `id` contains the canned-script class
 *     name as a prefix (e.g. "com.onresolve...JiraCustomScheduledJob:uuid"),
 *     which forms the POST path: /rest/scriptrunner/latest/scheduled-jobs/{type}
 *     Falls back to a plain POST to the base endpoint if type extraction fails.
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

def sslBypass = { HttpURLConnection conn ->
    if (!(conn instanceof HttpsURLConnection)) return
    def tm = [checkClientTrusted: {a,b->}, checkServerTrusted: {a,b->},
              getAcceptedIssuers: {[] as java.security.cert.X509Certificate[]}] as X509TrustManager
    def sc = SSLContext.getInstance('TLS')
    sc.init(null, [tm] as TrustManager[], null)
    def https = conn as HttpsURLConnection
    https.setSSLSocketFactory(sc.socketFactory)
    https.setHostnameVerifier({h, s -> true} as HostnameVerifier)
}

def srApiCall = { String method, String path, String bodyJson = null ->
    def baseUrl = ComponentAccessor.applicationProperties.getString(APKeys.JIRA_BASEURL)
    def auth    = forwardAuth()
    def conn    = new URL("${baseUrl}${path}").openConnection() as HttpURLConnection
    sslBypass(conn)
    conn.requestMethod = method
    if (auth) conn.setRequestProperty('Authorization', auth)
    conn.setRequestProperty('Accept', 'application/json')
    conn.setRequestProperty('Content-Type', 'application/json')
    conn.setRequestProperty('X-Atlassian-Token', 'no-check')
    if (bodyJson != null) {
        conn.doOutput = true
        conn.outputStream.withWriter { it.write(bodyJson) }
    }
    def code = conn.responseCode
    def body = (code < 400 ? conn.inputStream : conn.errorStream)?.text ?: ''
    conn.disconnect()
    [status: code, body: body]
}

def sha256 = { String s ->
    java.security.MessageDigest.getInstance('SHA-256')
                               .digest((s ?: '').getBytes('UTF-8'))
                               .encodeHex().toString()
}

def extractScript = { job ->
    def inline = job.FIELD_JOB_CODE?.script ?: job.script ?: job.scriptBody ?: job.scriptString
    inline?.toString() ?: ''
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

updateScheduledJobScript(httpMethod: "POST", groups: ["jira-administrators"]) { MultivaluedMap queryParams, String body ->
    try {
        def payload   = new JsonSlurper().parseText(body ?: '{}')
        def id        = payload.id as String
        def newScript = payload.script as String
        if (!id || newScript == null) {
            return Response.status(400)
                    .entity(JsonOutput.toJson([error: "body must contain {id, script}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        // 1 — fetch the current job object
        def listResult = srApiCall('GET', '/rest/scriptrunner/latest/scheduled-jobs')
        if (listResult.status != 200) {
            return Response.status(502)
                    .entity(JsonOutput.toJson([error: "could not fetch jobs from SR API: HTTP ${listResult.status}"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def jobs = new JsonSlurper().parseText(listResult.body)
        def job  = (jobs ?: []).find { it.id?.toString() == id }
        if (job == null) {
            return Response.status(404)
                    .entity(JsonOutput.toJson([error: "no scheduled job with id=${id}".toString()]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def oldScript = extractScript(job)
        def oldHash   = sha256(oldScript)

        // 2 — replace the script in the job payload
        if (job.FIELD_JOB_CODE instanceof Map) {
            job.FIELD_JOB_CODE.script = newScript
        } else {
            job.FIELD_JOB_CODE = [script: newScript]
        }
        // Clear file-path so SR uses the inline script
        if (job.FIELD_JOB_CODE instanceof Map) job.FIELD_JOB_CODE.scriptPath = null

        // 3 — POST back to SR.
        //   Job id format: "com.onresolve...ClassName:uuid" → POST to /scheduled-jobs/ClassName
        def colonIdx = id.lastIndexOf(':')
        def jobType  = colonIdx > 0 ? id.substring(0, colonIdx) : null
        def updatePath = jobType
                ? "/rest/scriptrunner/latest/scheduled-jobs/${jobType}"
                : '/rest/scriptrunner/latest/scheduled-jobs'
        def postResult = srApiCall('POST', updatePath, JsonOutput.toJson(job))

        // Some SR builds use PUT; try it if POST returns 405 or 404
        def result = postResult
        if (result.status in [404, 405]) {
            result = srApiCall('PUT', '/rest/scriptrunner/latest/scheduled-jobs', JsonOutput.toJson(job))
        }

        def ok = result.status in [200, 201, 204]
        def out = [
                id     : id,
                name   : job.description ?: job.note ?: job.name,
                ok     : ok,
                oldHash: oldHash,
                newHash: sha256(newScript),
                _http  : result.status,   // diagnostic: remove once confirmed working
        ]
        if (!ok) out.error = result.body

        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()
    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
