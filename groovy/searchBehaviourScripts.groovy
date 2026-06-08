/*
 * ScriptRunner Custom REST Endpoint — searchBehaviourScripts (READ)
 * GET /rest/scriptrunner/latest/custom/searchBehaviourScripts?keyword=<term>
 * Optional: &caseSensitive=true  (default: false — case-insensitive)
 *
 * Returns: {keyword, caseSensitive, totalResults, results: [{behaviourId, behaviourName, target, label, lineNumber, totalMatches, snippet}]}
 *
 * Searches all behaviour scripts (initialiser + every field script) for the keyword.
 * SR's /rest/scriptrunner/behaviours/1.0/admin/behaviour has no server-side search param,
 * so this endpoint fetches all behaviours internally and filters on the SR server —
 * one round-trip from the MCP instead of N calls.
 *
 * snippet = up to 2 lines of context before + matching line + up to 2 lines after.
 * totalMatches = how many lines in that script contain the keyword.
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

// ── Helpers (same pattern as all other behaviour endpoints) ──────────────────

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

// Extract script text from a validatorScript block: {script: "...", scriptPath: "..."}
def extractScript = { vs ->
    if (!vs) return ''
    if (vs.script) return vs.script.toString()
    if (vs.scriptPath) {
        def f = new File(vs.scriptPath.toString())
        return f.exists() ? f.text : ''
    }
    return ''
}

// Return snippet info for the first match in a script, or null if no match.
// snippet = 2 lines before the first matching line + match + 2 lines after.
def buildSnippet = { String script, String keyword, boolean caseSensitive ->
    if (!script) return null
    def lines    = script.split('\n') as List<String>
    def needle   = caseSensitive ? keyword : keyword.toLowerCase()
    def matchIdx = lines.findIndexOf { caseSensitive ? it.contains(needle) : it.toLowerCase().contains(needle) }
    if (matchIdx < 0) return null
    def from  = Math.max(0, matchIdx - 2)
    def to    = Math.min(lines.size() - 1, matchIdx + 2)
    def total = lines.count { caseSensitive ? it.contains(needle) : it.toLowerCase().contains(needle) }
    [
        lineNumber  : matchIdx + 1,          // 1-based
        totalMatches: total as int,
        snippet     : lines[from..to].join('\n'),
    ]
}

// ── Endpoint ─────────────────────────────────────────────────────────────────

searchBehaviourScripts(httpMethod: "GET", groups: ["jira-administrators"]) { MultivaluedMap queryParams ->
    try {
        def keyword = queryParams.getFirst('keyword') as String
        if (!keyword || keyword.trim().isEmpty()) {
            return Response.status(400)
                    .entity(JsonOutput.toJson([error: "missing required query param: keyword"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }
        def caseSensitive = (queryParams.getFirst('caseSensitive') == 'true')

        // Fetch all behaviours — try known paths in order
        def listPaths = [
            '/rest/scriptrunner/behaviours/1.0/admin/behaviour',
            '/rest/scriptrunner/behaviours/latest/admin/behaviour',
        ]
        def listResult = listPaths.findResult { path ->
            def r = srGet(path)
            r.status == 200 ? r : null
        }
        if (!listResult) {
            return Response.status(502)
                    .entity(JsonOutput.toJson([error: "Could not reach SR behaviours REST API on any known path"]))
                    .type(MediaType.APPLICATION_JSON).build()
        }

        def parsed     = new JsonSlurper().parseText(listResult.body)
        def behaviours = parsed instanceof List ? parsed : parsed?.values()?.flatten() ?: []

        def results = []

        behaviours.each { b ->
            def bId   = b.id?.toString()
            def bName = b.name?.toString() ?: bId

            // ── Initialiser ──────────────────────────────────────────────────
            def initScript = extractScript(b.init?.validatorScript)
            if (initScript) {
                def hit = buildSnippet(initScript, keyword, caseSensitive)
                if (hit) {
                    results << [
                        behaviourId  : bId,
                        behaviourName: bName,
                        target       : 'initialiser',
                        label        : 'Initialiser',
                        lineNumber   : hit.lineNumber,
                        totalMatches : hit.totalMatches,
                        snippet      : hit.snippet,
                    ]
                }
            }

            // ── Per-field scripts ────────────────────────────────────────────
            (b.fields ?: []).each { f ->
                def fieldScript = extractScript(f.validatorScript)
                if (fieldScript) {
                    def hit = buildSnippet(fieldScript, keyword, caseSensitive)
                    if (hit) {
                        results << [
                            behaviourId  : bId,
                            behaviourName: bName,
                            target       : f.id?.toString(),
                            label        : f.name?.toString() ?: f.id?.toString(),
                            lineNumber   : hit.lineNumber,
                            totalMatches : hit.totalMatches,
                            snippet      : hit.snippet,
                        ]
                    }
                }
            }
        }

        def out = [
            keyword      : keyword,
            caseSensitive: caseSensitive,
            totalResults : results.size(),
            results      : results,
        ]
        Response.ok(JsonOutput.toJson(out)).type(MediaType.APPLICATION_JSON).build()

    } catch (Throwable t) {
        Response.status(500)
                .entity(JsonOutput.toJson([error: t.message, type: t.class.name]))
                .type(MediaType.APPLICATION_JSON).build()
    }
}
