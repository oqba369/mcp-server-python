package tech.semanty.phonebridge

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BridgeService : Service() {
    private var server: PhoneMcpServer? = null
    private var tunnel: Process? = null
    private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val tunnelSecret = prefs.getString("tunnel_token", "") ?: ""
        val bearerSecret = prefs.getString("token", "") ?: ""
        var clean = message
        if (tunnelSecret.isNotEmpty()) clean = clean.replace(tunnelSecret, "[tunnel-token-redacted]")
        if (bearerSecret.isNotEmpty()) clean = clean.replace(bearerSecret, "[bearer-token-redacted]")
        synchronized(this) {
            val old = prefs.getString("logs", "") ?: ""
            val updated = (old + "[$stamp] $clean\\n").takeLast(60_000)
            prefs.edit().putString("logs", updated).apply()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val channel = "phone_bridge"
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channel, "Phone MCP Tunnel", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Samsung Phone MCP")
            .setContentText("Reverse tunnel service is running")
            .setOngoing(true).build()
        startForeground(7, notification)
        log("Bridge service starting.")
        try {
            server = PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            log("Local MCP server listening on port 8765.")
            startCloudflareTunnel()
        } catch (e: Exception) {
            log("Startup failed: ${e.message ?: e.javaClass.simpleName}")
            prefs.edit().putString("status", "Startup failed: ${e.message}").putBoolean("enabled", false).apply()
            stopSelf()
        }
    }

    private fun startCloudflareTunnel() {
        val token = prefs.getString("tunnel_token", "") ?: error("Cloudflare tunnel token is missing")
        require(token.isNotBlank()) { "Cloudflare tunnel token is missing" }
        val binary = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
        require(binary.isFile && binary.canExecute()) { "Cloudflare tunnel binary is missing or not executable in this APK" }
        log("Starting cloudflared from ${binary.absolutePath}.")
        val dns = try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm?.getLinkProperties(cm.activeNetwork)?.dnsServers?.mapNotNull { it.hostAddress }?.distinct().orEmpty()
        } catch (_: Exception) { emptyList() }
        val dnsServers = if (dns.isEmpty()) listOf("1.1.1.1", "8.8.8.8") else dns
        val resolv = File(filesDir, "cloudflared-resolv.conf")
        resolv.writeText(dnsServers.joinToString("\\n") { "nameserver $it" } + "\\n")
        log("DNS servers configured: ${dnsServers.joinToString(", ")}.")
        val pb = ProcessBuilder(binary.absolutePath, "tunnel", "--no-autoupdate", "--edge-ip-version", "4", "--protocol", "http2", "run")
            .redirectErrorStream(true).redirectInput(resolv)
        pb.environment().apply {
            put("TUNNEL_TOKEN", token)
            put("HOME", filesDir.absolutePath)
            put("TMPDIR", cacheDir.absolutePath)
            put("GODEBUG", "netdns=go")
            put("SSL_CERT_DIR", "/system/etc/security/cacerts")
        }
        tunnel = pb.start()
        log("cloudflared process started (PID ${tunnel?.let { "available" } ?: "unknown"}).")
        Thread({
            try {
                tunnel?.inputStream?.bufferedReader()?.forEachLine { line ->
                    log("cloudflared: $line")
                    val safe = line.replace(token, "[redacted]")
                    if (safe.contains("Registered tunnel connection") || safe.contains("Connection registered")) {
                        prefs.edit().putString("status", "Cloudflare tunnel connected. Public MCP: https://${prefs.getString("hostname", "")}/mcp").apply()
                    } else if (safe.contains("ERR") || safe.contains("error")) {
                        prefs.edit().putString("status", "Tunnel: $safe").apply()
                    }
                }
                val exit = tunnel?.waitFor()
                log("cloudflared process exited with code ${exit ?: "unknown"}.")
                prefs.edit().putString("status", "Cloudflare tunnel stopped (exit ${exit ?: "unknown"}).").putBoolean("enabled", false).apply()
            } catch (e: Exception) {
                log("Error reading cloudflared output: ${e.message ?: e.javaClass.simpleName}")
            }
        }, "cloudflared-log").start()
    }

    override fun onDestroy() {
        log("Bridge service stopping.")
        try { tunnel?.destroy(); if (tunnel?.isAlive == true) tunnel?.destroyForcibly() } catch (_: Exception) { }
        tunnel = null
        server?.stop(); server = null
        prefs.edit().putBoolean("enabled", false).apply()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}