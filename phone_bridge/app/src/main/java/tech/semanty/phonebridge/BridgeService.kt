package tech.semanty.phonebridge

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.File

class BridgeService : Service() {
    private var server: PhoneMcpServer? = null
    private var tunnel: Process? = null
    private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }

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
        try {
            server = PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
            startCloudflareTunnel()
        } catch (e: Exception) {
            prefs.edit().putString("status", "Startup failed: ${e.message}").putBoolean("enabled", false).apply()
            stopSelf()
        }
    }

    private fun startCloudflareTunnel() {
        val token = prefs.getString("tunnel_token", "") ?: error("Cloudflare tunnel token is missing")
        require(token.isNotBlank()) { "Cloudflare tunnel token is missing" }
        val binary = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
        require(binary.isFile && binary.canExecute()) { "Cloudflare tunnel binary is missing or not executable in this APK" }
        val dns = try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm?.getLinkProperties(cm.activeNetwork)?.dnsServers?.mapNotNull { it.hostAddress }?.distinct().orEmpty()
        } catch (_: Exception) { emptyList() }
        val dnsServers = if (dns.isEmpty()) listOf("1.1.1.1", "8.8.8.8") else dns
        val resolv = File(filesDir, "cloudflared-resolv.conf")
        resolv.writeText(dnsServers.joinToString("\\n") { "nameserver $it" } + "\\n")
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
        Thread({
            try {
                tunnel?.inputStream?.bufferedReader()?.forEachLine { line ->
                    val safe = line.replace(token, "[redacted]")
                    if (safe.contains("Registered tunnel connection") || safe.contains("Connection registered")) {
                        prefs.edit().putString("status", "Cloudflare tunnel connected. Public MCP: https://${prefs.getString("hostname", "")}/mcp").apply()
                    } else if (safe.contains("ERR") || safe.contains("error")) {
                        prefs.edit().putString("status", "Tunnel: $safe").apply()
                    }
                }
            } catch (_: Exception) { }
        }, "cloudflared-log").start()
    }

    override fun onDestroy() {
        try { tunnel?.destroy(); if (tunnel?.isAlive == true) tunnel?.destroyForcibly() } catch (_: Exception) { }
        tunnel = null
        server?.stop(); server = null
        prefs.edit().putBoolean("enabled", false).apply()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}