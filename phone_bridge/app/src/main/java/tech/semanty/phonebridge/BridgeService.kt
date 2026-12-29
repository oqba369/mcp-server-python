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
  val secret=prefs.getString("runtime_key","") ?: ""
  val safe=if(secret.isNotEmpty()) message.replace(secret,"[runtime-key-redacted]") else message
  synchronized(this) { val old=prefs.getString("logs","") ?: ""; prefs.edit().putString("logs",(old+"[$stamp] $safe\n").takeLast(60000)).apply() }
 }
 override fun onCreate() {
  super.onCreate()
  val channel="phone_bridge"
  if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Phone MCP Tunnel",NotificationManager.IMPORTANCE_LOW))
  startForeground(7,NotificationCompat.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Phone MCP").setContentText("OpenAI Secure Tunnel is running").setOngoing(true).build())
  log("Phone MCP service starting.")
  try { server=PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT,false) }; log("Local MCP server listening at 127.0.0.1:8765/mcp."); startOpenAITunnel() }
  catch(e:Exception) { log("Startup failed: ${e.message ?: e.javaClass.simpleName}"); prefs.edit().putString("status","Startup failed: ${e.message}").putBoolean("enabled",false).apply(); stopSelf() }
 }
 private fun startOpenAITunnel() {
  val id=prefs.getString("tunnel_id","") ?: ""; val key=prefs.getString("runtime_key","") ?: ""
  require(id.isNotBlank() && key.isNotBlank()) { "OpenAI tunnel ID or runtime API key is missing" }
  val binary=File(applicationInfo.nativeLibraryDir,"libtunnelclient.so")
  require(binary.isFile) { "OpenAI tunnel-client binary is missing from this APK" }
  if(!binary.canExecute()) binary.setExecutable(true,true)
  require(binary.canExecute()) { "Android could not mark tunnel-client executable" }
  log("Starting OpenAI tunnel-client runtime.")
  val pb=ProcessBuilder(
   binary.absolutePath, "run",
   "--control-plane.tunnel-id", id,
   "--mcp.server-url", "http://127.0.0.1:8765/mcp",
   "--health.listen-addr", "127.0.0.1:8080",
   "--log.level", "info",
   "--log.format", "json"
  ).redirectErrorStream(true)
  pb.environment().apply {
   put("CONTROL_PLANE_API_KEY", key)
   put("HOME", filesDir.absolutePath)
   put("TMPDIR", cacheDir.absolutePath)
  }
  tunnel=pb.start(); log("OpenAI tunnel-client process started.")
  Thread({
   try {
    tunnel?.inputStream?.bufferedReader()?.forEachLine { log("tunnel-client: $it") }
    val exit=tunnel?.waitFor()
    log("OpenAI tunnel-client exited with code ${exit ?: "unknown"}.")
    prefs.edit().putString("status","Tunnel client stopped (exit ${exit ?: "unknown"}).").putBoolean("enabled",false).apply()
    stopSelf()
   } catch(e:Exception) { log("Log reader failed: ${e.message ?: e.javaClass.simpleName}") }
  },"openai-tunnel-logs").start()
  Thread({
   repeat(40) {
    if(tunnel?.isAlive!=true) return@Thread
    try {
     val c=URL("http://127.0.0.1:8080/readyz").openConnection() as HttpURLConnection
     c.connectTimeout=1200; c.readTimeout=1200
     val code=c.responseCode
     val body=(if(code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
     if(code==200) { prefs.edit().putString("status","OpenAI tunnel READY. Add the tunnel ID in ChatGPT.").apply(); log("Tunnel readiness check: READY."); return@Thread }
     prefs.edit().putString("status","Tunnel client running; readiness HTTP $code $body").apply()
    } catch(_:Exception) { prefs.edit().putString("status","Tunnel client running; waiting for OpenAI connection…").apply() }
    Thread.sleep(3000)
   }
   if(tunnel?.isAlive==true) log("Tunnel readiness did not reach HTTP 200; inspect logs.")
  },"openai-tunnel-health").start()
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
