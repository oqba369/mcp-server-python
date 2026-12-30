package tech.semanty.phonebridge
import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BridgeService : Service() {
 private var server: PhoneMcpServer?=null
 private var tunnel: Process?=null
 private val prefs by lazy { getSharedPreferences("bridge",MODE_PRIVATE) }
 private fun log(message:String) {
  val stamp=SimpleDateFormat("HH:mm:ss",Locale.US).format(Date())
  val secrets=listOf(prefs.getString("cloudflare_token","") ?: "",prefs.getString("bearer_token","") ?: "").filter { it.isNotEmpty() }
  var safe=message
  secrets.forEach { safe=safe.replace(it,"[secret-redacted]") }
  synchronized(this) { val old=prefs.getString("logs","") ?: ""; prefs.edit().putString("logs",(old+"[$stamp] $safe\n").takeLast(60000)).apply() }
 }
 override fun onCreate() {
  super.onCreate()
  val channel="phone_bridge"
  if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Phone MCP Tunnel",NotificationManager.IMPORTANCE_LOW))
  startForeground(7,NotificationCompat.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Phone MCP").setContentText("Cloudflare Tunnel is running").setOngoing(true).build())
  log("Phone MCP service starting.")
  try { server=PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT,false) }; log("Local MCP server listening at 127.0.0.1:8765/mcp."); startCloudflareTunnel() }
  catch(e:Exception) { log("Startup failed: ${e.message ?: e.javaClass.simpleName}"); prefs.edit().putString("status","Startup failed: ${e.message}").putBoolean("enabled",false).apply(); stopSelf() }
 }
 private fun startCloudflareTunnel() {
  val token=prefs.getString("cloudflare_token","") ?: ""
  require(token.isNotBlank()) { "Cloudflare Tunnel token is missing" }
  val binary=File(applicationInfo.nativeLibraryDir,"libcloudflared.so")
  require(binary.isFile) { "Cloudflared Android runtime is missing from this APK" }
  if(!binary.canExecute()) binary.setExecutable(true,true)
  require(binary.canExecute()) { "Android could not mark cloudflared executable" }
  log("Starting Cloudflare cloudflared runtime.")
  val pb=ProcessBuilder(binary.absolutePath,"tunnel","--no-autoupdate","--loglevel","info","--metrics","127.0.0.1:2000","run").redirectErrorStream(true)
  pb.environment().apply {
   put("TUNNEL_TOKEN",token)
   put("HOME",filesDir.absolutePath)
   put("TMPDIR",cacheDir.absolutePath)
  }
  tunnel=pb.start(); log("Cloudflare tunnel process started.")
  Thread({
   try {
    tunnel?.inputStream?.bufferedReader()?.forEachLine { log("cloudflared: $it") }
    val exit=tunnel?.waitFor()
    log("Cloudflare tunnel exited with code ${exit ?: "unknown"}.")
    prefs.edit().putString("status","Cloudflare Tunnel stopped (exit ${exit ?: "unknown"}).").putBoolean("enabled",false).apply()
    stopSelf()
   } catch(e:Exception) { log("Log reader failed: ${e.message ?: e.javaClass.simpleName}") }
  },"cloudflared-logs").start()
  Thread({
   repeat(40) {
    if(tunnel?.isAlive!=true) return@Thread
    try {
     val c=URL("http://127.0.0.1:2000/ready").openConnection() as HttpURLConnection
     c.connectTimeout=1200; c.readTimeout=1200
     val code=c.responseCode
     if(code==200) { prefs.edit().putString("status","Cloudflare Tunnel READY. MCP URL: https://mcp.semanty.tech/mcp").apply(); log("Cloudflare tunnel readiness check: READY."); return@Thread }
     prefs.edit().putString("status","Cloudflare Tunnel running; readiness HTTP $code").apply()
    } catch(_:Exception) { prefs.edit().putString("status","Cloudflare Tunnel running; waiting for Cloudflare connection…").apply() }
    Thread.sleep(3000)
   }
   if(tunnel?.isAlive==true) log("Tunnel readiness did not reach HTTP 200; inspect logs.")
  },"cloudflared-health").start()
 }
 override fun onDestroy() {
  log("Phone MCP service stopping.")
  try { tunnel?.destroy(); if(tunnel?.isAlive==true) tunnel?.destroyForcibly() } catch(_:Exception) {}
  tunnel=null; server?.stop(); server=null
  prefs.edit().putBoolean("enabled",false).apply()
  super.onDestroy()
 }
 override fun onBind(intent:Intent?):IBinder?=null
}
