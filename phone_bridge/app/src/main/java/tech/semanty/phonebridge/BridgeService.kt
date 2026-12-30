package tech.semanty.phonebridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BridgeService : Service() {
    companion object {
        const val ACTION_START = "tech.semanty.phonebridge.action.START"
        private const val NOTIFICATION_ID = 7
        private const val NOTIFICATION_CHANNEL = "phone_bridge"
        private const val LOCAL_METRICS_PORT = 2000
        private const val LOCAL_MCP_PORT = 8765
        private const val WATCHDOG_INTERVAL_SECONDS = 30L
        private const val MAX_READINESS_FAILURES = 3
    }

    private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }
    private val processLock = Any()
    private val recoveryScheduled = AtomicBoolean(false)
    private val reconnectBackoff = ReconnectBackoff()

    @Volatile private var serviceStopping = false
    @Volatile private var tunnelProcess: Process? = null
    @Volatile private var networkAvailable = false

    private var server: PhoneMcpServer? = null
    private var scheduler: ScheduledExecutorService? = null
    private var watchdogFuture: ScheduledFuture<*>? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var consecutiveReadinessFailures = 0
    private var powerLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val token = prefs.getString("cloudflare_token", "") ?: ""
        var safe = if (token.isNotEmpty()) message.replace(token, "[secret-redacted]") else message
        safe = safe.replace(Regex("(?i)Bearer\\s+[^\\s]+"), "Bearer [redacted]")
            .replace(Regex("(?i)(access_token|refresh_token|client_secret|code_verifier|token)=([^&\\s]+)"), "\\$1=[redacted]")
        synchronized(prefs) {
            val old = prefs.getString("logs", "") ?: ""
            prefs.edit().putString("logs", old + "[" + stamp + "] [SERVICE] " + safe + "\n").apply()
            val current = prefs.getString("logs", "") ?: ""
            if (current.length > 30000) prefs.edit().putString("logs", current.takeLast(30000)).apply()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Starting Phone MCP bridge…"))
        log("Phone MCP foreground service created.")
        scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "phone-mcp-reconnect").apply { isDaemon = true }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.getBoolean("enabled", false)) {
            log("Service start ignored because the app's desired tunnel state is STOPPED.")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        serviceStopping = false
        try {
            startLocalServerIfNeeded()
            acquireReliabilityLocks()
            registerNetworkCallback()
            networkAvailable = hasValidatedInternet()
            scheduleWatchdog()

            if (networkAvailable) {
                startTunnelProcess("service start")
            } else {
                setStatus("Local MCP server running; waiting for internet. Tunnel will reconnect automatically.")
                updateNotification("Waiting for internet — automatic reconnect enabled")
                log("No validated network at service start; waiting for network callback/watchdog.")
            }
        } catch (e: Exception) {
            log("SERVICE START ERROR type=" + e.javaClass.name + " message=" + e.message)
            setStatus("Bridge startup issue; automatic recovery remains enabled. See logs.")
            scheduleRecovery("service startup error")
        }

        // Android can recreate this foreground service after process reclamation.
        // The persisted enabled flag distinguishes recovery from an app-initiated stop.
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "Phone MCP tunnel",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    private fun buildNotification(text: String) =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Phone MCP Bridge")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun setStatus(value: String) {
        prefs.edit().putString("status", value).apply()
    }

    private fun startLocalServerIfNeeded() {
        if (server != null) return
        server = PhoneMcpServer(this).also {
            it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        }
        log("Local MCP server listening at 127.0.0.1:" + LOCAL_MCP_PORT + "/mcp.")
    }

    private fun acquireReliabilityLocks() {
        if (powerLock?.isHeld != true) {
            val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
            powerLock = manager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                packageName + ":PhoneMcpTunnel"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            log("Partial wake lock acquired for the active tunnel.")
        }

        if (wifiLock?.isHeld != true) {
            try {
                val manager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = manager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    packageName + ":PhoneMcpWifi"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
                log("High-performance Wi-Fi lock acquired for the active tunnel.")
            } catch (e: Exception) {
                log("Wi-Fi lock unavailable type=" + e.javaClass.simpleName + " message=" + e.message)
            }
        }
    }

    private fun releaseReliabilityLocks() {
        try {
            powerLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            log("Wake lock release warning: " + e.message)
        } finally {
            powerLock = null
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            log("Wi-Fi lock release warning: " + e.message)
        } finally {
            wifiLock = null
        }
    }

    private fun connectivityManager() =
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun hasValidatedInternet(): Boolean {
        return try {
            val manager = connectivityManager()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = manager.activeNetwork ?: return false
                val capabilities = manager.getNetworkCapabilities(active) ?: return false
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                @Suppress("DEPRECATION")
                manager.activeNetworkInfo?.isConnected == true
            }
        } catch (e: Exception) {
            log("Network state check failed: " + e.javaClass.simpleName + ": " + e.message)
            false
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networkAvailable = true
                log("Android reports an available default network; checking tunnel recovery.")
                try {
                    scheduler?.execute {
                        if (isDesiredRunning() && !serviceStopping) {
                            try {
                                startLocalServerIfNeeded()
                                startTunnelProcess("network available")
                            } catch (e: Exception) {
                                log("Network callback recovery failed: " + e.javaClass.simpleName + ": " + e.message)
                                scheduleRecovery("network callback recovery error")
                            }
                        }
                    }
                } catch (e: Exception) {
                    log("Could not schedule network-available recovery: " + e.message)
                }
            }

            override fun onLost(network: Network) {
                try {
                    scheduler?.execute {
                        networkAvailable = hasValidatedInternet()
                        if (!networkAvailable) {
                            setStatus("Internet temporarily unavailable; waiting to reconnect automatically.")
                            updateNotification("Internet unavailable — reconnecting automatically")
                            log("Default network lost; keeping the bridge enabled and waiting for a replacement network.")
                        } else {
                            log("A network was lost, but another validated network is available.")
                            startTunnelProcess("network handover")
                        }
                    }
                } catch (e: Exception) {
                    log("Could not schedule network-lost check: " + e.message)
                }
            }

            override fun onUnavailable() {
                networkAvailable = false
                log("Android reports no available default network.")
            }
        }

        try {
            connectivityManager().registerDefaultNetworkCallback(callback)
            networkCallback = callback
            log("Default-network callback registered.")
        } catch (e: Exception) {
            log("Network callback registration failed type=" + e.javaClass.simpleName + " message=" + e.message)
        }
    }

    private fun scheduleWatchdog() {
        if (watchdogFuture != null) return
        watchdogFuture = scheduler?.scheduleWithFixedDelay(
            { watchdogTick() },
            WATCHDOG_INTERVAL_SECONDS,
            WATCHDOG_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )
    }

    private fun watchdogTick() {
        if (!isDesiredRunning() || serviceStopping) return

        val connected = hasValidatedInternet()
        networkAvailable = connected
        if (!connected) {
            setStatus("Bridge is on; waiting for internet. It will reconnect automatically.")
            updateNotification("Waiting for internet — automatic reconnect enabled")
            return
        }

        try {
            startLocalServerIfNeeded()
        } catch (e: Exception) {
            log("Local MCP server recovery failed: " + e.javaClass.simpleName + ": " + e.message)
            return
        }

        val process = tunnelProcess
        if (process == null || !process.isAlive) {
            scheduleRecovery("Cloudflared process is not running")
            return
        }

        val readyCode = probeCloudflaredReadiness()
        if (readyCode == 200) {
            consecutiveReadinessFailures = 0
            reconnectBackoff.reset()
            setStatus("CLOUDFLARE CONNECTED · local tunnel readiness healthy · https://mcp.semanty.tech/mcp")
            updateNotification("Cloudflare tunnel connected")
            return
        }

        consecutiveReadinessFailures += 1
        if (consecutiveReadinessFailures == 1 || consecutiveReadinessFailures % 3 == 0) {
            log("Tunnel watchdog: local /ready returned HTTP " + readyCode + " (failure " +
                consecutiveReadinessFailures + "/" + MAX_READINESS_FAILURES + ").")
        }
        setStatus("Tunnel process is running; checking Cloudflare connection (HTTP " + readyCode + ").")

        if (consecutiveReadinessFailures >= MAX_READINESS_FAILURES) {
            consecutiveReadinessFailures = 0
            log("Tunnel watchdog detected repeated unhealthy readiness; restarting only the Cloudflared child process.")
            destroyTunnelProcess()
            scheduleRecovery("Cloudflared readiness stayed unhealthy")
        }
    }

    private fun probeCloudflaredReadiness(): Int {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", LOCAL_METRICS_PORT), 2500)
                socket.soTimeout = 2500
                socket.getOutputStream().write(
                    "GET /ready HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                )
                val statusLine = BufferedReader(InputStreamReader(socket.getInputStream())).readLine().orEmpty()
                statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun isDesiredRunning() = prefs.getBoolean("enabled", false)

    private fun startTunnelProcess(reason: String) {
        if (!isDesiredRunning() || serviceStopping) return
        if (!hasValidatedInternet()) {
            networkAvailable = false
            setStatus("Local MCP server running; waiting for validated internet.")
            return
        }

        synchronized(processLock) {
            val current = tunnelProcess
            if (current != null && current.isAlive) return

            val token = prefs.getString("cloudflare_token", "") ?: ""
            if (token.isBlank()) {
                log("Cloudflare token is missing; keeping the bridge enabled but not starting Cloudflared.")
                setStatus("Cloudflare token missing. Save the configuration to reconnect.")
                return
            }

            val binary = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
            if (!binary.isFile) {
                log("Cloudflared Android runtime is missing from this APK.")
                setStatus("Cloudflared runtime missing from the installed APK.")
                scheduleRecovery("Cloudflared binary missing")
                return
            }
            if (!binary.canExecute()) binary.setExecutable(true, true)
            if (!binary.canExecute()) {
                log("Android could not mark the Cloudflared runtime executable.")
                setStatus("Cloudflared could not be executed. See logs.")
                return
            }

            try {
                log("Starting Cloudflare cloudflared runtime (reason: " + reason + ").")
                val builder = ProcessBuilder(
                    binary.absolutePath,
                    "tunnel",
                    "--no-autoupdate",
                    "--loglevel",
                    "info",
                    "--metrics",
                    "127.0.0.1:" + LOCAL_METRICS_PORT,
                    "run"
                ).redirectErrorStream(true)
                builder.environment()["TUNNEL_TOKEN"] = token
                builder.environment()["HOME"] = filesDir.absolutePath
                builder.environment()["TMPDIR"] = cacheDir.absolutePath
                val process = builder.start()

                tunnelProcess = process
                updateNotification("Cloudflare tunnel starting")
                setStatus("Starting Cloudflare tunnel; automatic recovery is enabled.")
                log("Cloudflare tunnel process started.")

                Thread({
                    try {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line -> log("cloudflared: " + line) }
                        }
                    } catch (e: Exception) {
                        log("Cloudflared output reader ended: " + e.javaClass.simpleName + ": " + e.message)
                    } finally {
                        val exitCode = try {
                            process.waitFor().toString()
                        } catch (_: Exception) {
                            "unknown"
                        }
                        synchronized(processLock) {
                            if (tunnelProcess === process) tunnelProcess = null
                        }
                        log("Cloudflared process exited with code " + exitCode + ".")
                        if (isDesiredRunning() && !serviceStopping) {
                            scheduleRecovery("Cloudflared exited with code " + exitCode)
                        }
                    }
                }, "cloudflared-output").apply { isDaemon = true }.start()
            } catch (e: Exception) {
                log("Cloudflared launch failed type=" + e.javaClass.name + " message=" + e.message)
                setStatus("Cloudflared launch failed; automatic retry is scheduled.")
                scheduleRecovery("Cloudflared launch exception")
            }
        }
    }

    private fun scheduleRecovery(reason: String) {
        if (!isDesiredRunning() || serviceStopping) return
        val executor = scheduler ?: return
        if (!recoveryScheduled.compareAndSet(false, true)) return

        val delay = reconnectBackoff.nextDelayMillis()
        log("AUTOMATIC RECOVERY: " + reason + "; retrying in " + (delay / 1000) + "s. The app remains enabled.")
        setStatus("Tunnel interrupted; automatic reconnect in " + (delay / 1000) + "s.")
        updateNotification("Tunnel interrupted — automatic reconnect scheduled")

        try {
            executor.schedule({
                recoveryScheduled.set(false)
                if (isDesiredRunning() && !serviceStopping) {
                    networkAvailable = hasValidatedInternet()
                    if (networkAvailable) {
                        startTunnelProcess("automatic recovery")
                    } else {
                        setStatus("Waiting for internet; automatic reconnect is still enabled.")
                    }
                }
            }, delay, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            recoveryScheduled.set(false)
            log("Could not schedule automatic recovery: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    private fun destroyTunnelProcess() {
        val process = synchronized(processLock) {
            val current = tunnelProcess
            tunnelProcess = null
            current
        }
        try {
            process?.destroy()
            if (process?.isAlive == true) process.destroyForcibly()
        } catch (e: Exception) {
            log("Cloudflared process cleanup warning: " + e.javaClass.simpleName + ": " + e.message)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Removing the activity from Recents must not be interpreted as a user stop.
        log("App task removed from Recents; foreground tunnel service remains enabled.")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        serviceStopping = true
        log("Foreground service destroyed. Desired tunnel state remains " +
            isDesiredRunning() + "; only the app Stop control clears it.")

        watchdogFuture?.cancel(true)
        watchdogFuture = null
        try {
            networkCallback?.let { connectivityManager().unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        networkCallback = null

        destroyTunnelProcess()
        try {
            server?.stop()
            log("Local MCP HTTP server stopped.")
        } catch (e: Exception) {
            log("Local server stop warning: " + e.javaClass.simpleName + ": " + e.message)
        }
        server = null
        releaseReliabilityLocks()

        scheduler?.shutdownNow()
        scheduler = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
