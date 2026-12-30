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
    private data class AuthRequest(val clientId:String,val redirectUri:String,val state:String,val challenge:String,val scope:String,val resource:String,val expiresAtMillis:Long)
    private data class AuthCode(val clientId:String,val redirectUri:String,val challenge:String,val scope:String,val resource:String,val expires:Long)
    private data class Access(val clientId:String,val scope:String,val resource:String,val expires:Long)
    private val clients = ConcurrentHashMap<String, Set<String>>()
    private val requests = ConcurrentHashMap<String, AuthRequest>()
    private val codes = ConcurrentHashMap<String, AuthCode>()
    private val tokens = ConcurrentHashMap<String, Access>()
    private val refreshTokens = ConcurrentHashMap<String, Access>()
    private val approvalTickets = ApprovalTicketRegistry()
    private val ownerPasswordGate by lazy { OwnerPasswordGate(SharedPreferencesOwnerPasswordStore(prefs)) }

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
                path == "/oauth/authorize/authenticate" && session.method == Method.POST -> authenticateAuthorization(session)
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
            prefs.edit().putString("logs", (old + "[$stamp] [MCP] $message\n").takeLast(30000)).apply()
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
        requests[requestId] = AuthRequest(
            clientId, redirect, state, challenge, scope.ifBlank { "mcp" }, requestedResource,
            System.currentTimeMillis() + 10L * 60L * 1000L
        )
        appendLog("OAuth AUTHORIZE request created; owner password required before consent")
        val message = if (ownerPasswordGate.isConfigured()) null
            else "Owner password is not configured. Open Phone MCP on the phone and set one before approving new connections."
        return passwordPage(requestId, message)
    }

    private fun authenticateAuthorization(session: IHTTPSession): Response {
        val p = form(session)
        val requestId = p["request_id"] ?: session.parameters["request_id"]?.firstOrNull()
            ?: throw OAuthFailure("invalid_request", "Missing authorization request")
        val request = requests[requestId]
            ?: throw OAuthFailure("invalid_request", "Authorization request expired or was already processed")
        if (request.expiresAtMillis <= System.currentTimeMillis()) {
            requests.remove(requestId, request)
            throw OAuthFailure("invalid_request", "Authorization request expired. Start the connection again.")
        }

        val password = p["owner_password"] ?: ""
        val sourceIdentity = requestSourceIdentity(session)
        val source = ownerPasswordGate.sourceFingerprint(sourceIdentity)
        val result = ownerPasswordGate.verify(sourceIdentity, password)
        return when (result.status) {
            OwnerPasswordGate.Status.SUCCESS -> {
                val ticket = randomToken(32)
                approvalTickets.issue(ticket, requestId, source)
                appendLog("OAuth owner authentication succeeded; one-time approval ticket issued")
                approvalPage(requestId, ticket)
            }
            OwnerPasswordGate.Status.INCORRECT ->
                passwordPage(requestId, "Incorrect password. " + result.attemptsRemaining + " attempt(s) remain before a one-hour lockout.")
            OwnerPasswordGate.Status.LOCKED -> {
                val remaining = (result.lockedUntilMillis - System.currentTimeMillis()).coerceAtLeast(0L)
                val minutes = ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
                passwordPage(requestId, "This source is locked after three incorrect attempts. Start a new connection after about " + minutes + " minute(s).")
            }
            OwnerPasswordGate.Status.NOT_CONFIGURED ->
                passwordPage(requestId, "Owner password is not configured. Open Phone MCP on the phone and set one before approving new connections.")
        }
    }

    private fun approveAuthorization(session: IHTTPSession): Response {
        val p = form(session)
        val requestId = p["request_id"] ?: session.parameters["request_id"]?.firstOrNull()
            ?: throw OAuthFailure("invalid_request", "Missing authorization request")
        val ticket = p["approval_token"] ?: throw OAuthFailure("access_denied", "Owner password authentication is required")
        val decision = p["decision"] ?: throw OAuthFailure("invalid_request", "Missing consent decision")
        if (decision != "approve" && decision != "deny") {
            throw OAuthFailure("invalid_request", "Invalid consent decision")
        }

        val source = ownerPasswordGate.sourceFingerprint(requestSourceIdentity(session))
        if (!approvalTickets.consume(ticket, requestId, source)) {
            throw OAuthFailure("access_denied", "Owner password authentication is required for this request and source")
        }

        val request = requests.remove(requestId)
            ?: throw OAuthFailure("invalid_request", "Authorization request expired or was already processed")
        if (request.expiresAtMillis <= System.currentTimeMillis()) {
            throw OAuthFailure("invalid_request", "Authorization request expired. Start the connection again.")
        }
        if (clients[request.clientId]?.contains(request.redirectUri) != true) {
            throw OAuthFailure("invalid_request", "OAuth client registration is no longer valid")
        }

        if (decision == "deny") {
            appendLog("OAuth CONSENT denied after owner authentication")
            return redirect(appendQuery(request.redirectUri, "error" to "access_denied", "state" to request.state))
        }

        val code = randomToken(32)
        codes[code] = AuthCode(
            request.clientId, request.redirectUri, request.challenge, request.scope,
            request.resource, System.currentTimeMillis() / 1000 + 300
        )
        appendLog("OAuth CONSENT approved after owner password verification; short-lived single-use PKCE authorization code created")
        return redirect(appendQuery(request.redirectUri, "code" to code, "state" to request.state))
    }

    private fun requestSourceIdentity(session: IHTTPSession): String {
        // Cloudflare overwrites CF-Connecting-IP at its edge. Avoid arbitrary
        // X-Forwarded-For values; when absent, use NanoHTTPD's socket peer.
        val cloudflareAddress = session.headers["cf-connecting-ip"]?.trim()
        if (!cloudflareAddress.isNullOrBlank() &&
            cloudflareAddress.matches(Regex("[0-9a-fA-F:.]{2,64}"))
        ) return cloudflareAddress
        return session.remoteIpAddress?.takeIf { it.isNotBlank() } ?: "unknown-source"
    }

    private fun passwordPage(requestId: String, message: String?): Response {
        val messageHtml = message?.let {
            "<p class='notice'>" + htmlEscape(it) + "</p>"
        } ?: ""
        val html = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer"><title>Phone MCP owner authentication</title><style>
            *{box-sizing:border-box}body{font:16px system-ui,-apple-system,sans-serif;background:#07152f;margin:0;padding:24px;color:#e8f2ff;min-height:100vh;display:grid;place-items:center}
            .card{width:min(100%,440px);background:#102344;border:1px solid #25466f;padding:28px;border-radius:20px;box-shadow:0 18px 55px #0006}
            .brand{color:#35d9f0;font-size:13px;font-weight:700;letter-spacing:.14em}.lock{font-size:28px;margin:12px 0}h1{font-size:24px;margin:8px 0}p{line-height:1.55;color:#c3d4e9}
            label{display:block;margin:22px 0 8px;font-weight:600}input{width:100%;padding:15px;border:1px solid #47668d;border-radius:10px;background:#07152f;color:#fff;font-size:17px}
            button{width:100%;margin-top:18px;padding:15px;border:0;border-radius:10px;background:#14bfd8;color:#052039;font-size:16px;font-weight:800}
            .notice{padding:12px;background:#392c20;border:1px solid #b87b38;border-radius:10px;color:#ffe0ae}.hint{font-size:13px;color:#9eb5d1}
            </style></head><body><main class="card"><div class="brand">PHONE MCP BRIDGE</div><div class="lock">🔐</div>
            <h1>Owner authentication</h1><p>A new connection is requesting access to this phone. Enter the password configured by the phone owner to continue.</p>
            %%MESSAGE%%
            <form method="post" action="/oauth/authorize/authenticate">
              <input type="hidden" name="request_id" value="%%REQUEST_ID%%">
              <label for="owner_password">Phone owner's password</label>
              <input id="owner_password" name="owner_password" type="password" autocomplete="current-password" maxlength="128" required autofocus>
              <button type="submit">Authenticate</button>
            </form><p class="hint">Three incorrect attempts lock this source for one hour. Approval buttons appear only after authentication.</p></main></body></html>"""
            .replace("%%REQUEST_ID%%", htmlEscape(requestId))
            .replace("%%MESSAGE%%", messageHtml)
        return secureHtmlResponse(html)
    }

    private fun approvalPage(requestId: String, approvalToken: String): Response {
        val html = """<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer"><title>Approve Phone MCP connection</title><style>
            *{box-sizing:border-box}body{font:16px system-ui,-apple-system,sans-serif;background:#07152f;margin:0;padding:24px;color:#e8f2ff;min-height:100vh;display:grid;place-items:center}
            .card{width:min(100%,440px);background:#102344;border:1px solid #25466f;padding:28px;border-radius:20px;box-shadow:0 18px 55px #0006}
            .brand{color:#35d9f0;font-size:13px;font-weight:700;letter-spacing:.14em}h1{font-size:24px;margin:16px 0 8px}p{line-height:1.55;color:#c3d4e9}
            .scope{background:#07152f;border:1px solid #25466f;padding:14px;border-radius:12px;margin:18px 0}
            button{width:100%;padding:15px;border:0;border-radius:10px;background:#14bfd8;color:#052039;font-size:16px;font-weight:800}
            .deny{margin-top:10px;background:#293d5a;color:#e8f2ff}
            </style></head><body><main class="card"><div class="brand">PHONE MCP BRIDGE</div><h1>Approve this connection?</h1>
            <p>Owner password verified. A client is requesting permission to access the MCP tools exposed by this Samsung phone.</p>
            <div class="scope"><b>Requested access</b><br>Read phone status and files in your selected shared folder. Any additional phone capabilities remain controlled by their separate on-device permission switches.</div>
            <p>Approve only if you initiated this connection. This approval is specific to this request and expires automatically.</p>
            <form method="post" action="/oauth/authorize/approve">
              <input type="hidden" name="request_id" value="%%REQUEST_ID%%">
              <input type="hidden" name="approval_token" value="%%APPROVAL_TOKEN%%">
              <button type="submit" name="decision" value="approve">Approve connection</button>
              <button class="deny" type="submit" name="decision" value="deny">Deny</button>
            </form></main></body></html>"""
            .replace("%%REQUEST_ID%%", htmlEscape(requestId))
            .replace("%%APPROVAL_TOKEN%%", htmlEscape(approvalToken))
        return secureHtmlResponse(html)
    }

    private fun secureHtmlResponse(html: String): Response =
        newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
            addHeader("Pragma", "no-cache")
            addHeader("X-Content-Type-Options", "nosniff")
            addHeader("X-Frame-Options", "DENY")
            addHeader("Referrer-Policy", "no-referrer")
            addHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
        }

    private fun htmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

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
        val access = tokens.remove(token)
        val refresh = refreshTokens.remove(token)
        // Revoke the complete client grant so an access token cannot leave its
        // paired refresh capability alive (and vice versa).
        val clientId = access?.clientId ?: refresh?.clientId
        if (clientId != null) {
            tokens.entries.removeIf { it.value.clientId == clientId }
            refreshTokens.entries.removeIf { it.value.clientId == clientId }
        }
        persistOAuthState()
        appendLog("OAuth TOKEN revocation processed; associated client grant invalidated")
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
            "tools/call" -> try {
                callTool(p.optString("name"), p.optJSONObject("arguments") ?: JSONObject())
            } catch (e: Exception) {
                val message = safeForLog(e.message ?: e.javaClass.simpleName)
                appendLog("MCP TOOL ERROR name=${p.optString("name")} type=${e.javaClass.simpleName} message=$message")
                JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message))).put("isError", true)
            }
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
    private fun numSchema(description: String) = JSONObject().put("type", "number").put("description", description)
    private fun tool(name: String, description: String, props: JSONObject) : JSONObject {
        val required = when (name) {
            "phone_read_text_file", "phone_read_file_base64" -> JSONArray().put("path")
            "phone_push_file" -> JSONArray().put("path").put("base64")
            "phone_shell_exec", "phone_root_exec" -> JSONArray().put("command")
            "phone_tap" -> JSONArray().put("x").put("y")
            "phone_swipe" -> JSONArray().put("x1").put("y1").put("x2").put("y2")
            "phone_type_text" -> JSONArray().put("text")
            "phone_key" -> JSONArray().put("key")
            "phone_launch_app" -> JSONArray().put("package_name")
            else -> JSONArray()
        }
        return JSONObject().put("name",name).put("description",description)
            .put("inputSchema",JSONObject().put("type","object").put("properties",props).put("required",required))
    }
    private fun toolsList() = JSONObject().put("tools", JSONArray()
        .put(tool("phone_status","Get phone model, Android version and service status",JSONObject()))
        .put(tool("phone_list_files","List files inside the user-selected shared folder",JSONObject().put("path",schema("Relative folder path; empty for root"))))
        .put(tool("phone_read_text_file","Read a UTF-8 file inside the selected shared folder (200 KB maximum)",JSONObject().put("path",schema("Relative file path"))))
        .put(tool("phone_read_file_base64","Read a file inside the selected shared folder as base64 (5 MB maximum)",JSONObject().put("path",schema("Relative file path"))))
        .put(tool("phone_push_file","Write a base64 file into the selected shared folder (2 MB maximum); requires remote file writes enabled",JSONObject().put("path",schema("Relative destination file path")).put("base64",schema("Base64 file contents"))))
        .put(tool("phone_screenshot","Capture the current phone screen as PNG using Magisk; requires remote root tools enabled",JSONObject()))
        .put(tool("phone_shell_exec","Run arbitrary commands through the Android app-user shell",JSONObject().put("command",schema("Shell command")).put("timeout_ms",numSchema("Optional timeout in milliseconds; defaults to 120000"))))
        .put(tool("phone_root_exec","Run arbitrary commands through Magisk root after remote root tools are enabled and Magisk grants su",JSONObject().put("command",schema("Shell command")).put("timeout_ms",numSchema("Optional timeout in milliseconds; defaults to 120000"))))
        .put(tool("phone_logcat","Read a bounded recent Android logcat snapshot",JSONObject()))
        .put(tool("phone_ui_tree","Read the visible accessibility tree; requires remote screen interaction and Accessibility Service enabled",JSONObject()))
        .put(tool("phone_tap","Tap screen coordinates; requires remote screen interaction enabled",JSONObject().put("x",numSchema("X pixel coordinate")).put("y",numSchema("Y pixel coordinate"))))
        .put(tool("phone_swipe","Swipe between screen coordinates; requires remote screen interaction enabled",JSONObject().put("x1",numSchema("Start X")).put("y1",numSchema("Start Y")).put("x2",numSchema("End X")).put("y2",numSchema("End Y")).put("duration_ms",numSchema("Duration 100–2000 ms"))))
        .put(tool("phone_type_text","Enter text into the focused field; requires remote screen interaction enabled",JSONObject().put("text",schema("Text, maximum 2000 characters"))))
        .put(tool("phone_key","Send BACK, HOME, RECENTS, NOTIFICATIONS or QUICK_SETTINGS",JSONObject().put("key",schema("Supported navigation action"))))
        .put(tool("phone_launch_app","Launch an installed app by package name",JSONObject().put("package_name",schema("Installed Android package name")))))
    private fun callTool(name: String, args: JSONObject): JSONObject {
        val data = when(name) {
            "phone_status" -> JSONObject().put("model",Build.MODEL).put("manufacturer",Build.MANUFACTURER).put("android",Build.VERSION.RELEASE).put("server","running")
            "phone_list_files" -> listFiles(args.optString("path",""))
            "phone_read_text_file" -> JSONObject().put("text",readBytes(args.getString("path"),200000).toString(Charsets.UTF_8).take(20000))
            "phone_read_file_base64" -> JSONObject().put("base64",Base64.getEncoder().encodeToString(readBytes(args.getString("path"),5000000)))
            "phone_push_file" -> pushFile(args.getString("path"),args.getString("base64"))
            "phone_screenshot" -> return screenshotResult()
            "phone_root_exec" -> rootDiagnostic(args.getString("command"),true,args.optLong("timeout_ms",120000))
            "phone_shell_exec" -> rootDiagnostic(args.getString("command"),false,args.optLong("timeout_ms",120000))
            "phone_logcat" -> JSONObject().put("text",readLogcat())
            "phone_ui_tree" -> JSONObject().put("tree",accessibilityService().tree())
            "phone_tap" -> {
                requireRemoteUiEnabled()
                val x=args.getDouble("x").toFloat(); val y=args.getDouble("y").toFloat()
                check(x>=0 && y>=0 && x<context.resources.displayMetrics.widthPixels && y<context.resources.displayMetrics.heightPixels) { "Tap coordinates outside screen." }
                JSONObject().put("success",accessibilityService().tap(x,y))
            }
            "phone_swipe" -> {
                requireRemoteUiEnabled()
                val x1=args.getDouble("x1").toFloat(); val y1=args.getDouble("y1").toFloat()
                val x2=args.getDouble("x2").toFloat(); val y2=args.getDouble("y2").toFloat()
                val w=context.resources.displayMetrics.widthPixels; val h=context.resources.displayMetrics.heightPixels
                require(listOf(x1,x2).all { it>=0 && it<w } && listOf(y1,y2).all { it>=0 && it<h }) { "Swipe coordinates outside screen." }
                JSONObject().put("success",accessibilityService().swipe(x1,y1,x2,y2,args.optLong("duration_ms",500).coerceIn(100,2000)))
            }
            "phone_type_text" -> JSONObject().put("success",accessibilityService().typeText(args.getString("text")))
            "phone_key" -> JSONObject().put("success",accessibilityService().press(args.getString("key")))
            "phone_launch_app" -> {
                requireRemoteUiEnabled()
                val pkg=args.getString("package_name")
                require(pkg.matches(Regex("[A-Za-z0-9_.]+"))) { "Invalid package name." }
                val intent=context.packageManager.getLaunchIntentForPackage(pkg) ?: error("No launchable installed app: $pkg")
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK); context.startActivity(intent)
                JSONObject().put("launched",pkg)
            }
            else -> throw IllegalArgumentException("Unknown tool: $name")
        }
        return JSONObject().put("content",JSONArray().put(JSONObject().put("type","text").put("text",data.toString())))
    }
    private fun requireRemoteRootEnabled() = check(prefs.getBoolean("remote_root_tools_enabled",false)) { "Remote root tools are disabled in the app." }
    private fun requireRemoteUiEnabled() = check(prefs.getBoolean("remote_ui_enabled",false)) { "Remote screen interaction is disabled in the app." }
    private fun accessibilityService(): PhoneControlAccessibilityService {
        requireRemoteUiEnabled()
        return PhoneControlAccessibilityService.active ?: error("Enable Phone MCP in Android Accessibility settings first.")
    }
    private fun rootDiagnostic(command:String, root:Boolean, timeoutMs:Long):JSONObject {
        require(command.isNotBlank()) { "Command cannot be empty." }
        if(root) requireRemoteRootEnabled()
        val timeout=timeoutMs.coerceIn(1000,1800000)
        val process=if(root) ProcessBuilder("su","-c",command).redirectErrorStream(true).start()
            else ProcessBuilder("/system/bin/sh","-c",command).redirectErrorStream(true).start()
        val output=ByteArrayOutputStream()
        val reader=Thread {
            process.inputStream.use { input ->
                val buffer=ByteArray(8192); var total=0
                while(true) {
                    val n=input.read(buffer); if(n<0) break
                    val keep=(1000000-total).coerceAtLeast(0).coerceAtMost(n)
                    if(keep>0) output.write(buffer,0,keep)
                    total+=n
                }
            }
        }
        reader.start()
        if(!process.waitFor(timeout,TimeUnit.MILLISECONDS)){process.destroyForcibly();reader.join(2000);error("Command timed out after ${timeout}ms.")}
        reader.join(3000)
        val result=output.toString("UTF-8")
        appendLog((if(root) "REMOTE ROOT" else "REMOTE APP-USER")+" shell command=${safeForLog(command)} exit="+process.exitValue())
        return JSONObject().put("mode",if(root) "magisk" else "app-user").put("command",command).put("exit_code",process.exitValue()).put("output",result).put("output_truncated",result.length>=1000000)
    }
    private fun readLogcat():String {
        val process=ProcessBuilder("logcat","-d","-t","300").redirectErrorStream(true).start()
        val output=ByteArrayOutputStream()
        val reader=Thread {
            process.inputStream.use { input ->
                val buffer=ByteArray(8192)
                while(true) {
                    val n=input.read(buffer)
                    if(n<0) break
                    // Keep a rolling 256 KB tail while continuing to drain the pipe.
                    if(output.size()+n>256000) {
                        val old=output.toByteArray()
                        output.reset()
                        val keep=(256000-n).coerceAtLeast(0)
                        if(keep>0 && old.isNotEmpty()) output.write(old, (old.size-keep).coerceAtLeast(0), minOf(keep,old.size))
                    }
                    output.write(buffer,0,n)
                }
            }
        }
        reader.start()
        if(!process.waitFor(5,TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            error("Logcat timed out.")
        }
        reader.join(2000)
        val text=String(output.toByteArray(),Charsets.UTF_8).takeLast(24000)
        return text
            .replace(Regex("""(?i)Bearer\s+[^\s]+"""),"Bearer [redacted]")
            .replace(Regex("""(?i)(token|secret|password)=([^&\s]+)"""),"$1=[redacted]")
    }
    private fun pushFile(path:String, encoded:String):JSONObject {
        check(prefs.getBoolean("remote_file_write_enabled",false)) { "Remote file writes are disabled in the app." }
        require(encoded.length<=2800000) { "Encoded file exceeds 2 MB limit." }
        val bytes=Base64.getDecoder().decode(encoded); require(bytes.size<=2000000) { "File exceeds 2 MB limit." }
        require(path.isNotBlank() && !path.endsWith("/")) { "Destination file path required." }
        val name=path.substringAfterLast('/'); require(name.isNotBlank() && !name.contains("..")) { "Invalid file name." }
        val parent=resolve(path.substringBeforeLast('/',""))
        val ext=name.substringAfterLast('.', "").lowercase()
        val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val target=DocumentsContract.createDocument(context.contentResolver,parent,mime,name) ?: error("Could not create file.")
        context.contentResolver.openOutputStream(target,"w").use { out -> requireNotNull(out) { "Cannot open destination." }; out.write(bytes); out.flush() }
        appendLog("REMOTE FILE write path=$path bytes="+bytes.size)
        return JSONObject().put("path",path).put("bytes_written",bytes.size)
    }
    private fun readLogcatUnusedMarker() = Unit
    private fun screenshotResult():JSONObject {
        requireRemoteRootEnabled()
        val process=ProcessBuilder("su","-c","screencap -p").start()
        val bytes=process.inputStream.use { input ->
            val out=ByteArrayOutputStream(); val buffer=ByteArray(8192); var total=0
            while(true){val n=input.read(buffer);if(n<0)break;total+=n;require(total<=8000000){"Screenshot exceeds 8 MB."};out.write(buffer,0,n)}
            out.toByteArray()
        }
        if(!process.waitFor(8,TimeUnit.SECONDS)){process.destroyForcibly();error("Screenshot timed out.")}
        require(process.exitValue()==0 && bytes.isNotEmpty()) { "Screenshot failed, exit="+process.exitValue() }
        appendLog("REMOTE ROOT screenshot bytes="+bytes.size)
        return JSONObject().put("content",JSONArray().put(JSONObject().put("type","image").put("data",Base64.getEncoder().encodeToString(bytes)).put("mimeType","image/png")))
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