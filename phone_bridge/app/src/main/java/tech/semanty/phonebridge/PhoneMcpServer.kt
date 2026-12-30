package tech.semanty.phonebridge

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit

class PhoneMcpServer(private val context: Context, port: Int = 8765) : NanoHTTPD("127.0.0.1", port) {
    private val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private val issuer = "https://mcp.semanty.tech"
    private val resource = "$issuer/mcp"
    private val random = SecureRandom()
    private val startedAtMillis = System.currentTimeMillis()
    private val requestSequence = AtomicLong(0)
    private class OAuthFailure(val oauthError: String, message: String) : RuntimeException(message)
    private data class AuthRequest(val clientId:String,val redirectUri:String,val state:String,val challenge:String,val scope:String,val resource:String)
    private data class AuthCode(val clientId:String,val redirectUri:String,val challenge:String,val scope:String,val resource:String,val expires:Long)
    private data class Access(val clientId:String,val scope:String,val resource:String,val expires:Long)
    private val clients = ConcurrentHashMap<String, Set<String>>()
    private val requests = ConcurrentHashMap<String, AuthRequest>()
    private val codes = ConcurrentHashMap<String, AuthCode>()
    private val tokens = ConcurrentHashMap<String, Access>()
    private val refreshTokens = ConcurrentHashMap<String, Access>()

    init { loadOAuthState() }

    private fun loadOAuthState() {
        try {
            val savedClients = JSONArray(prefs.getString("oauth_clients", "[]"))
            for (i in 0 until savedClients.length()) {
                val item = savedClients.getJSONObject(i)
                val uris = item.getJSONArray("redirect_uris")
                clients[item.getString("client_id")] = (0 until uris.length()).map { uris.getString(it) }.toSet()
            }
            fun loadTokens(key: String, target: ConcurrentHashMap<String, Access>) {
                val saved = JSONArray(prefs.getString(key, "[]"))
                for (i in 0 until saved.length()) {
                    val item = saved.getJSONObject(i)
                    val access = Access(item.getString("client_id"), item.getString("scope"), item.getString("resource"), item.getLong("expires"))
                    if (access.expires > System.currentTimeMillis() / 1000) target[item.getString("token")] = access
                }
            }
            loadTokens("oauth_access_tokens", tokens)
            loadTokens("oauth_refresh_tokens", refreshTokens)
        } catch (_: Exception) {
            prefs.edit().remove("oauth_clients").remove("oauth_access_tokens").remove("oauth_refresh_tokens").apply()
        }
    }

    private fun persistOAuthState() {
        val savedClients = JSONArray()
        clients.forEach { (id, uris) ->
            savedClients.put(JSONObject().put("client_id", id).put("redirect_uris", JSONArray(uris)))
        }
        fun saveTokens(source: ConcurrentHashMap<String, Access>): JSONArray {
            val saved = JSONArray()
            source.forEach { (token, access) ->
                saved.put(JSONObject().put("token", token).put("client_id", access.clientId).put("scope", access.scope).put("resource", access.resource).put("expires", access.expires))
            }
            return saved
        }
        prefs.edit().putString("oauth_clients", savedClients.toString())
            .putString("oauth_access_tokens", saveTokens(tokens).toString())
            .putString("oauth_refresh_tokens", saveTokens(refreshTokens).toString()).apply()
    }


    override fun serve(session: IHTTPSession): Response {
        val started = System.currentTimeMillis()
        val requestId = requestSequence.incrementAndGet()
        val path = session.uri.trimEnd('/').ifEmpty { "/" }
        val method = session.method.name
        val contentType = session.headers["content-type"] ?: "absent"
        val contentLength = session.headers["content-length"] ?: "unknown"
        val hasAuthorization = !session.headers["authorization"].isNullOrBlank()
        appendLog("REQ#$requestId START $method $path contentType=$contentType contentLength=$contentLength queryKeys=${session.parameters.keys.sorted().joinToString(",")} auth=${if (hasAuthorization) "present" else "absent"}")
        return try {
            val result = when {
                session.method == Method.OPTIONS -> response(Response.Status.NO_CONTENT, "")
                path == "/health" && session.method == Method.GET -> json(Response.Status.OK, healthStatus())
                path == "/" && session.method == Method.GET -> json(Response.Status.OK, serviceInfo())
                (path == "/.well-known/oauth-protected-resource" || path == "/.well-known/oauth-protected-resource/mcp") && session.method == Method.GET -> json(Response.Status.OK, protectedMetadata())
                path == "/.well-known/oauth-authorization-server" && session.method == Method.GET -> json(Response.Status.OK, authorizationMetadata())
                path == "/oauth/register" && session.method == Method.POST -> registerClient(session)
                path == "/oauth/authorize" && session.method == Method.GET -> beginAuthorization(session)
                path == "/oauth/authorize/approve" && session.method == Method.POST -> approveAuthorization(session)
                path == "/oauth/token" && session.method == Method.POST -> exchangeToken(session)
                path == "/oauth/revoke" && session.method == Method.POST -> revokeToken(session)
                path == "/mcp" -> handleMcp(session)
                else -> response(Response.Status.NOT_FOUND, "Not found")
            }
            result.apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Accept, MCP-Protocol-Version, Mcp-Session-Id, Last-Event-ID")
                addHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                addHeader("Access-Control-Expose-Headers", "MCP-Protocol-Version, Mcp-Session-Id")
            }
            appendLog("REQ#$requestId END $method $path status=${result.status.requestStatus} durationMs=${System.currentTimeMillis() - started}")
            result
        } catch (e: Exception) {
            val oauth = e as? OAuthFailure
            val description = e.message ?: "Unexpected request failure"
            val payload = if (oauth != null) JSONObject().put("error", oauth.oauthError).put("error_description", description)
                else JSONObject().put("error", "invalid_request").put("error_description", description)
            appendLog("REQ#$requestId ERROR $method $path status=400 type=${e.javaClass.name} message=${safeForLog(description)} stack=${e.stackTrace.take(8).joinToString(" <- ") { it.className + "." + it.methodName + ":" + it.lineNumber }}")
            json(Response.Status.BAD_REQUEST, payload).apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Cache-Control", "no-store")
                addHeader("Pragma", "no-cache")
            }
        }
    }

    private fun safeForLog(value: String): String = value
        .replace(Regex("(?i)(access_token|refresh_token|client_secret|code_verifier|authorization_code|code)=([^&\\s]+)"), "\$1=[redacted]")
        .replace(Regex("(?i)Bearer\\s+[^\\s]+"), "Bearer [redacted]")
        .take(500)

    private fun healthStatus() = JSONObject()
        .put("status", "ok")
        .put("service", "samsung-phone-bridge")
        .put("uptime_seconds", (System.currentTimeMillis() - startedAtMillis) / 1000)
        .put("mcp_endpoint", resource)

    private fun serviceInfo() = JSONObject()
        .put("service", "samsung-phone-bridge")
        .put("status", "ok")
        .put("health", "$issuer/health")
        .put("mcp_endpoint", resource)
        .put("protected_resource_metadata", "$issuer/.well-known/oauth-protected-resource/mcp")
        .put("authorization_server_metadata", "$issuer/.well-known/oauth-authorization-server")

    private fun appendLog(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        synchronized(prefs) {
            val old = prefs.getString("logs", "") ?: ""
            prefs.edit().putString("logs", (old + "[$stamp] [MCP] $message\n").takeLast(150000)).apply()
        }
    }

    // Accept equivalent origin-root and MCP endpoint URLs, including a trailing slash.
    // Tokens are still always bound to the canonical MCP resource URI.
    private fun isThisMcpResource(value: String): Boolean {
        return try {
            val uri = Uri.parse(value)
            val path = uri.path.orEmpty().trimEnd('/')
            uri.scheme == "https" &&
                uri.host.equals("mcp.semanty.tech", ignoreCase = true) &&
                (uri.port == -1 || uri.port == 443) &&
                (path.isEmpty() || path == "/mcp") &&
                uri.query == null && uri.fragment == null
        } catch (_: Exception) {
            false
        }
    }

    private fun protectedMetadata() = JSONObject()
        .put("resource", resource)
        .put("authorization_servers", JSONArray().put(issuer))
        .put("bearer_methods_supported", JSONArray().put("header"))
        .put("scopes_supported", JSONArray().put("mcp"))
        .put("resource_documentation", "$issuer")

    private fun authorizationMetadata() = JSONObject()
        .put("issuer", issuer)
        .put("authorization_endpoint", "$issuer/oauth/authorize")
        .put("token_endpoint", "$issuer/oauth/token")
        .put("registration_endpoint", "$issuer/oauth/register")
        .put("response_types_supported", JSONArray().put("code"))
        .put("response_modes_supported", JSONArray().put("query"))
        .put("grant_types_supported", JSONArray().put("authorization_code").put("refresh_token"))
        .put("code_challenge_methods_supported", JSONArray().put("S256"))
        .put("token_endpoint_auth_methods_supported", JSONArray().put("none"))
        .put("scopes_supported", JSONArray().put("mcp"))
        .put("client_id_metadata_document_supported", false)
        .put("revocation_endpoint", "$issuer/oauth/revoke")
        .put("revocation_endpoint_auth_methods_supported", JSONArray().put("none"))

    private fun registerClient(session: IHTTPSession): Response {
        val body = body(session)
        val id = randomToken(24)
        val redirects = body.optJSONArray("redirect_uris") ?: throw IllegalArgumentException("redirect_uris is required")
        require(redirects.length() in 1..10) { "Provide 1–10 redirect URIs" }
        val uris = (0 until redirects.length()).map { redirects.getString(it) }.toSet()
        require(uris.all { it.startsWith("https://") || it.startsWith("http://127.0.0.1") || it.startsWith("http://localhost") }) { "Redirect URI must use HTTPS or localhost" }
        clients[id] = uris
        persistOAuthState()
        return json(Response.Status.CREATED, JSONObject().put("client_id", id).put("client_name", body.optString("client_name", "MCP client")).put("redirect_uris", JSONArray(uris)).put("grant_types", JSONArray().put("authorization_code").put("refresh_token")).put("response_types", JSONArray().put("code")).put("token_endpoint_auth_method", "none"))
    }

    private fun beginAuthorization(session: IHTTPSession): Response {
        val p = session.parameters
        val clientId = one(p, "client_id")
        val redirect = one(p, "redirect_uri")
        require(clients[clientId]?.contains(redirect) == true) { "Unknown client or redirect URI" }
        require(one(p, "response_type") == "code") { "Only response_type=code is supported" }
        val challenge = one(p, "code_challenge")
        require(one(p, "code_challenge_method") == "S256") { "PKCE S256 is required" }
        val state = one(p, "state")
        val requestedResource = p["resource"]?.firstOrNull() ?: resource
        require(isThisMcpResource(requestedResource)) { "Resource does not match this MCP server" }
        val scope = p["scope"]?.firstOrNull()?.split(" ")?.filter { it == "mcp" }?.joinToString(" ") ?: "mcp"
        val requestId = randomToken(24)
        requests[requestId] = AuthRequest(clientId, redirect, state, challenge, scope.ifBlank { "mcp" }, requestedResource)
        appendLog("OAuth AUTHORIZE accepted: registered client, exact redirect match, response_type=code, PKCE=S256, resource match; consent request created")
        val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>Authorize Phone MCP</title><style>body{font:16px system-ui;background:#f4f6f8;margin:0;padding:24px;color:#18212b}.card{max-width:440px;margin:8vh auto;background:white;padding:28px;border-radius:18px;box-shadow:0 8px 35px #0001}button{width:100%;padding:15px;border:0;border-radius:10px;background:#1769e0;color:white;font-size:16px;font-weight:600}p{line-height:1.5;color:#52606d}.sub{background:#eef3f9;color:#34445a;padding:12px;border-radius:10px}</style></head><body><div class="card"><h2>Connect your phone to ChatGPT?</h2><p>A client is requesting permission to access the tools exposed by your Samsung phone.</p><div class="sub"><b>Access requested</b><br>Read shared-folder file names and contents, and view basic phone status.</div><p>Only approve if you started this connection in ChatGPT. You can revoke access by clearing app data or using the app's future access controls.</p><form method="post" action="/oauth/authorize/approve?request_id=$requestId"><input type="hidden" name="request_id" value="$requestId"><button name="decision" value="approve">Approve connection</button><p style="text-align:center"><button style="background:#e9edf2;color:#34445a" name="decision" value="deny">Cancel</button></p></form></div></body></html>"""
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun approveAuthorization(session: IHTTPSession): Response {
        val p = form(session)
        // Some embedded browser/form handlers omit POST body fields. Keep the
        // opaque request ID in the action URL too, then accept either source.
        val requestId = p["request_id"]
            ?: session.parameters["request_id"]?.firstOrNull()
            ?: throw IllegalArgumentException("Missing authorization request")
        val req = requests.remove(requestId) ?: throw OAuthFailure("invalid_request", "Authorization request expired or was already processed")
        val decision = p["decision"] ?: session.parameters["decision"]?.firstOrNull()
        if (decision != "approve") {
            appendLog("OAuth CONSENT denied")
            return redirect(appendQuery(req.redirectUri, "error" to "access_denied", "state" to req.state))
        }
        val code = randomToken(32)
        codes[code] = AuthCode(req.clientId, req.redirectUri, req.challenge, req.scope, req.resource, System.currentTimeMillis() / 1000 + 300)
        appendLog("OAuth CONSENT approved; short-lived single-use authorization code created (value redacted)")
        return redirect(appendQuery(req.redirectUri, "code" to code, "state" to req.state))
    }

    private fun exchangeToken(session: IHTTPSession): Response {
        appendLog("OAuth TOKEN exchange entered")
        val p = form(session)
        val grant = p["grant_type"] ?: ""
        appendLog("OAuth TOKEN parsed grantType=${grant.ifBlank { "missing" }} fields=${p.keys.sorted().joinToString(",")} (secret values redacted)")
        if (grant == "refresh_token") {
            val clientId = p["client_id"]?.takeIf { it.isNotBlank() } ?: throw OAuthFailure("invalid_request", "Missing client_id")
            val refresh = p["refresh_token"]?.takeIf { it.isNotBlank() } ?: throw OAuthFailure("invalid_request", "Missing refresh_token")
            val old = refreshTokens[refresh] ?: throw OAuthFailure("invalid_grant", "Refresh token is unknown, expired, or already used")
            if (old.clientId != clientId) throw OAuthFailure("invalid_grant", "Client mismatch")
            if (!refreshTokens.remove(refresh, old)) throw OAuthFailure("invalid_grant", "Refresh token was already used")
            appendLog("OAuth TOKEN refresh grant validated; issuing rotated token pair")
            return issueTokenPair(clientId, old.scope, old.resource)
        }
        if (grant != "authorization_code") throw OAuthFailure("unsupported_grant_type", "grant_type must be authorization_code or refresh_token")
        val clientId = p["client_id"]?.takeIf { it.isNotBlank() } ?: throw OAuthFailure("invalid_request", "Missing client_id")
        val code = p["code"]?.takeIf { it.isNotBlank() } ?: throw OAuthFailure("invalid_request", "Missing code")
        val saved = codes[code] ?: throw OAuthFailure("invalid_grant", "Authorization code is unknown, expired, or already used")
        if (saved.expires < System.currentTimeMillis() / 1000) {
            codes.remove(code, saved)
            throw OAuthFailure("invalid_grant", "Authorization code expired")
        }
        if (saved.clientId != clientId) throw OAuthFailure("invalid_grant", "Client mismatch")
        if (saved.redirectUri != p["redirect_uri"]) throw OAuthFailure("invalid_grant", "Redirect URI mismatch")
        val verifier = p["code_verifier"]?.takeIf { it.isNotBlank() } ?: throw OAuthFailure("invalid_request", "Missing code_verifier")
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        if (!MessageDigest.isEqual(computed.toByteArray(Charsets.US_ASCII), saved.challenge.toByteArray(Charsets.US_ASCII))) {
            throw OAuthFailure("invalid_grant", "PKCE verification failed")
        }
        if (!codes.remove(code, saved)) throw OAuthFailure("invalid_grant", "Authorization code was already used")
        appendLog("OAuth TOKEN authorization_code validated: client, redirect URI, expiry and PKCE passed")
        return issueTokenPair(clientId, saved.scope, saved.resource)
    }

    private fun issueTokenPair(clientId: String, scope: String, tokenResource: String): Response {
        val expires = System.currentTimeMillis() / 1000 + 3600
        val accessToken = randomToken(48)
        val refreshToken = randomToken(56)
        val grant = Access(clientId, scope, tokenResource, expires)
        tokens[accessToken] = grant
        refreshTokens[refreshToken] = grant
        persistOAuthState()
        appendLog("OAuth TOKEN success: access token issued, refresh token rotated, expiresIn=3600 scope=$scope")
        return json(Response.Status.OK, JSONObject().put("access_token", accessToken).put("token_type", "Bearer").put("expires_in", 3600).put("refresh_token", refreshToken).put("scope", scope)).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("Pragma", "no-cache")
        }
    }

    private fun revokeToken(session: IHTTPSession): Response {
        val p = form(session)
        val token = p["token"] ?: ""
        tokens.remove(token)
        refreshTokens.remove(token)
        persistOAuthState()
        return response(Response.Status.OK, "")
    }

    private fun handleMcp(session: IHTTPSession): Response {
        if (session.method != Method.POST) return response(Response.Status.METHOD_NOT_ALLOWED, "Use POST")
        val auth = session.headers["authorization"]?.trim().orEmpty()
        val token = auth.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(' ')?.trim()?.takeIf { it.isNotEmpty() && !it.contains(' ') }
        val access = token?.let { tokens[it] }
        val authFailure = when {
            token == null -> "missing_or_malformed_bearer_header"
            access == null -> "unknown_or_revoked_access_token"
            access.expires < System.currentTimeMillis() / 1000 -> "access_token_expired"
            access.resource != resource -> "resource_binding_mismatch"
            else -> null
        }
        if (authFailure != null) {
            appendLog("MCP AUTH REJECTED reason=$authFailure")
            return json(Response.Status.UNAUTHORIZED, JSONObject().put("error", "unauthorized")).apply {
                addHeader("WWW-Authenticate", """Bearer resource_metadata="$issuer/.well-known/oauth-protected-resource/mcp", scope="mcp"""")
            }
        }
        val req = body(session)
        val id = req.opt("id")
        val method = req.optString("method")
        val p = req.optJSONObject("params") ?: JSONObject()
        appendLog("MCP JSON-RPC request method=$method id=$id protocolHeader=${session.headers["mcp-protocol-version"] ?: "absent"}" + if (method == "tools/call") " tool=${p.optString("name", "unknown")}" else "")
        val result = when (method) {
            "initialize" -> JSONObject().put("protocolVersion", "2025-03-26").put("capabilities", JSONObject().put("tools", JSONObject())).put("serverInfo", JSONObject().put("name", "samsung-phone-bridge").put("version", "2.2.0"))
            "notifications/initialized" -> return newFixedLengthResponse(Response.Status.ACCEPTED, "application/json", "")
            "ping" -> JSONObject()
            "tools/list" -> toolsList()
            "tools/call" -> callTool(p.optString("name"), p.optJSONObject("arguments") ?: JSONObject())
            else -> return rpcError(id, -32601, "Method not found: $method")
        }
        val resultSummary = if (method == "tools/list") " toolCount=${result.optJSONArray("tools")?.length() ?: 0}" else ""
        appendLog("MCP JSON-RPC success method=$method id=$id$resultSummary")
        return json(Response.Status.OK, JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)).apply {
            addHeader("MCP-Protocol-Version", "2025-03-26")
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun body(session: IHTTPSession): JSONObject {
        val map = HashMap<String, String>()
        session.parseBody(map)
        val raw = map["postData"] ?: "{}"
        val parsed = JSONObject(raw)
        appendLog("JSON body parsed contentType=${session.headers["content-type"] ?: "absent"} chars=${raw.length} topLevelKeys=${parsed.keys().asSequence().toList().sorted().joinToString(",")} (values withheld)")
        return parsed
    }
    private fun form(session: IHTTPSession): Map<String, String> {
        // NanoHTTPD parses application/x-www-form-urlencoded fields directly into
        // session.parameters on some request paths instead of exposing postData.
        // Read both representations so OAuth token exchanges work consistently.
        val bodyFiles = HashMap<String, String>()
        session.parseBody(bodyFiles)
        val raw = bodyFiles["postData"].orEmpty()
        val result = linkedMapOf<String, String>()
        raw.split("&").filter { it.isNotEmpty() }.forEach { item ->
            val pair = item.split("=", limit = 2)
            val key = URLDecoder.decode(pair[0], "UTF-8")
            val value = URLDecoder.decode(pair.getOrElse(1) { "" }, "UTF-8")
            if (result.containsKey(key)) throw OAuthFailure("invalid_request", "Duplicate form field: $key")
            result[key] = value
        }
        session.parameters.forEach { (key, values) ->
            // NanoHTTPD combines URL query parameters and POST form fields.
            // The consent form intentionally carries request_id in both places;
            // accept repeated identical values but reject genuinely conflicting ones.
            val distinctValues = values.distinct()
            if (distinctValues.size != 1) {
                throw OAuthFailure("invalid_request", "Conflicting form field: $key")
            }
            val value = distinctValues.first()
            val existing = result[key]
            if (existing != null && existing != value) {
                throw OAuthFailure("invalid_request", "Conflicting form field: $key")
            }
            if (existing == null) result[key] = value
        }
        appendLog("FORM parsed contentType=${session.headers["content-type"] ?: "absent"} rawChars=${raw.length} parameterKeys=${session.parameters.keys.sorted().joinToString(",")} fields=${result.keys.sorted().joinToString(",")} (values withheld)")
        return result
    }
    private fun one(p: Map<String, List<String>>, key: String) = p[key]?.firstOrNull() ?: throw IllegalArgumentException("Missing $key")
    private fun appendQuery(uri: String, vararg pairs: Pair<String, String>): String = uri + (if (uri.contains("?")) "&" else "?") + pairs.joinToString("&") { java.net.URLEncoder.encode(it.first, "UTF-8") + "=" + java.net.URLEncoder.encode(it.second, "UTF-8") }
    private fun redirect(url: String) = newFixedLengthResponse(Response.Status.REDIRECT_SEE_OTHER, "text/plain", "Redirecting").apply {
        addHeader("Location", url)
        addHeader("Cache-Control", "no-store")
    }
    private fun randomToken(bytes: Int): String { val data = ByteArray(bytes); random.nextBytes(data); return Base64.getUrlEncoder().withoutPadding().encodeToString(data) }
    private fun json(status: Response.Status, value: JSONObject) = newFixedLengthResponse(status, "application/json; charset=utf-8", value.toString())
    private fun response(status: Response.Status, message: String) = newFixedLengthResponse(status, "text/plain; charset=utf-8", message)
    private fun rpcError(id: Any?, code: Int, message: String) = json(Response.Status.OK, JSONObject().put("jsonrpc", "2.0").put("id", id).put("error", JSONObject().put("code", code).put("message", message)))
    private fun schema(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun tool(name: String, description: String, props: JSONObject) = JSONObject().put("name", name).put("description", description).put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray()))
    private fun toolsList() = JSONObject().put("tools", JSONArray()
        .put(tool("phone_status", "Get phone model and Android version", JSONObject()))
        .put(tool("phone_list_files", "List files in selected shared folder", JSONObject().put("path", schema("Relative folder path; empty for root"))))
        .put(tool("phone_read_text_file", "Read a UTF-8 text file (up to 200 KB)", JSONObject().put("path", schema("Relative file path"))))
        .put(tool("phone_read_file_base64", "Read a file as base64 (up to 5 MB)", JSONObject().put("path", schema("Relative file path"))))
        .put(tool("phone_screenshot", "Capture the current phone screen as PNG. Requires remote root tools enabled in the app.", JSONObject()))
        .put(tool("phone_root_exec", "Run a limited set of read-only device diagnostics through Magisk su. Requires remote root tools enabled in the app.", JSONObject().put("command", schema("Allowed examples: id, getprop ro.product.model, df -h /data, ip addr, ip route, dumpsys battery, wm size, wm density, uptime, free -h")))))
    private fun callTool(name: String, args: JSONObject): JSONObject {
        val data = when (name) {
            "phone_status" -> JSONObject().put("model", Build.MODEL).put("manufacturer", Build.MANUFACTURER).put("android", Build.VERSION.RELEASE).put("server", "running")
            "phone_list_files" -> listFiles(args.optString("path", ""))
            "phone_read_text_file" -> JSONObject().put("text", readBytes(args.getString("path"), 200000).toString(Charsets.UTF_8).take(20000))
            "phone_read_file_base64" -> JSONObject().put("base64", Base64.getEncoder().encodeToString(readBytes(args.getString("path"), 5000000)))
            "phone_screenshot" -> return screenshotResult()
            "phone_root_exec" -> rootDiagnostic(args.optString("command"))
            else -> throw IllegalArgumentException("Unknown tool: $name")
        }
        return JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", data.toString())))
    }
    private fun requireRemoteRootEnabled() {
        check(prefs.getBoolean("remote_root_tools_enabled", false)) {
            "Remote root tools are disabled. Enable them in the app's ROOT ACCESS section first."
        }
    }

    private fun rootDiagnostic(command: String): JSONObject {
        requireRemoteRootEnabled()
        val allowed = command == "id" || command == "ip addr" || command == "ip route" ||
            command == "dumpsys battery" || command == "wm size" || command == "wm density" ||
            command == "uptime" || command == "free -h" || command == "df -h /data" ||
            command.matches(Regex("getprop [A-Za-z0-9._]+"))
        require(allowed) { "Command is not in the read-only diagnostic allowlist." }
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText().take(12000) }
        val finished = process.waitFor(8, TimeUnit.SECONDS)
        if (!finished) { process.destroyForcibly(); error("Root diagnostic timed out after 8 seconds.") }
        val exit = process.exitValue()
        appendLog("REMOTE ROOT diagnostic command=" + command + " exit=" + exit + " outputChars=" + output.length)
        return JSONObject().put("command", command).put("exit_code", exit).put("output", output)
    }

    private fun screenshotResult(): JSONObject {
        requireRemoteRootEnabled()
        val process = ProcessBuilder("su", "-c", "screencap -p").start()
        val bytes = process.inputStream.use { input ->
            val out = ByteArrayOutputStream(); val buffer = ByteArray(8192); var total = 0
            while (true) { val count = input.read(buffer); if (count < 0) break; total += count; require(total <= 8000000) { "Screenshot exceeds 8 MB limit." }; out.write(buffer, 0, count) }
            out.toByteArray()
        }
        val finished = process.waitFor(8, TimeUnit.SECONDS)
        if (!finished) { process.destroyForcibly(); error("Screenshot capture timed out.") }
        require(process.exitValue() == 0 && bytes.isNotEmpty()) { "Magisk screenshot capture failed (exit " + process.exitValue() + ")." }
        appendLog("REMOTE ROOT screenshot captured bytes=" + bytes.size)
        val imageBlock = JSONObject().put("type", "image").put("data", Base64.getEncoder().encodeToString(bytes)).put("mimeType", "image/png")
        return JSONObject().put("content", JSONArray().put(imageBlock))
    }

    private fun root() = Uri.parse(prefs.getString("folder_uri", null) ?: error("Select a shared folder in the app."))
    private fun resolve(path: String): Uri {
        require(!path.startsWith("/") && !path.split("/").contains("..")) { "Invalid relative path" }
        val tree = root()
        var current = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (part in path.split("/").filter { it.isNotBlank() }) {
            val child = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(current))
            var found: String? = null
            context.contentResolver.query(child, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { while (it.moveToNext()) if (it.getString(1) == part) found = it.getString(0) }
            current = found?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) } ?: error("Not found: $part")
        }
        return current
    }
    private fun listFiles(path: String): JSONObject {
        val tree = root()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(resolve(path)))
        val items = JSONArray()
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use {
            while (it.moveToNext()) items.put(JSONObject().put("name", it.getString(0)).put("mime_type", it.getString(1)).put("size", if (it.isNull(2)) JSONObject.NULL else it.getLong(2)))
        }
        return JSONObject().put("path", path).put("items", items)
    }
    private fun readBytes(path: String, limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        context.contentResolver.openInputStream(resolve(path)).use { input ->
            requireNotNull(input) { "Cannot open file" }
            val b = ByteArray(8192); var total = 0L
            while (true) { val n = input.read(b); if (n < 0) break; total += n; require(total <= limit) { "File exceeds limit" }; out.write(b, 0, n) }
        }
        return out.toByteArray()
    }
}
