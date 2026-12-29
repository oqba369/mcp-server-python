package tech.semanty.phonebridge

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD

class BridgeService : Service() {
    private var server: PhoneMcpServer? = null
    override fun onCreate() {
        super.onCreate()
        val channel = "phone_bridge"
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(channel, "Phone MCP Server", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Samsung Phone MCP")
            .setContentText("Phone-hosted MCP server is running")
            .setOngoing(true).build()
        startForeground(7, notification)
        try {
            server = PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
        } catch (e: Exception) {
            stopSelf()
        }
    }
    override fun onDestroy() { server?.stop(); server = null; super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}