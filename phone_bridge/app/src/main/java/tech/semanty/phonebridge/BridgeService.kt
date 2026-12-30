package tech.semanty.phonebridge
import android.app.*
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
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
  val stamp=SimpleDateFormat("HH:mm:ss.SSS",Locale.US).format(Date())
  val secrets=listOf(prefs.getString("cloudflare_token","") ?: "").filter { it.isNotEmpty() }
  var safe=message
  secrets.forEach { safe=safe.replace(it,"[secret-redacted]") }
  safe=safe.replace(Regex("(?i)Bearer\\s+[^\\s]+"),"Bearer [redacted]")
      .replace(Regex("(?i)(access_token|refresh_token|client_secret|code_verifier|token)=([^&\\s]+)"),"\$1=[redacted]")
  synchronized(prefs) { val old=prefs.getString("logs","") ?: ""; prefs.edit().putString("logs",(old+"[$stamp] [SERVICE] $safe\n").takeLast(30000)).apply() }
 }
 override fun onCreate() {
  super.onCreate()
  val channel="phone_bridge"
  if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Android2 Phone MCP Tunnel",NotificationManager.IMPORTANCE_LOW))
  startForeground(7,NotificationCompat.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Android2 Phone MCP").setContentText("Cloudflare Tunnel is running").setOngoing(true).build())
  log("Phone MCP service starting.")
  try { server=PhoneMcpServer(this).also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT,false) }; log("Local MCP server listening at 127.0.0.1:8765/mcp."); startCloudflareTunnel() }
  catch(e:Exception) { log("STARTUP ERROR type=${e.javaClass.name} message=${e.message} stack=${e.stackTrace.take(10).joinToString(" <- ") { it.className+"."+it.methodName+":"+it.lineNumber }}"); prefs.edit().putString("status","Startup failed: ${e.message}").putBoolean("enabled",false).apply(); stopSelf() }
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
    log("Cloudflare tunnel process exited with code ${exit ?: "unknown"}.")
    if (prefs.getBoolean("enabled",false)) scheduleTunnelRestart(exit)
   } catch(e:Exception) { log("CLOUDFLARED LOG READER ERROR type=${e.javaClass.name} message=${e.message} stack=${e.stackTrace.take(8).joinToString(" <- ") { it.className+"."+it.methodName+":"+it.lineNumber }}") }
  },"cloudflared-logs").start()
  Thread({
   repeat(40) { attempt ->
    if(tunnel?.isAlive!=true) return@Thread
    try {
     // Use a raw loopback socket: Android may block cleartext HTTP from
     // HttpURLConnection even though this private local metrics endpoint is safe.
     val code=Socket().use { socket ->
      socket.connect(InetSocketAddress("127.0.0.1",2000),1500)
      socket.soTimeout=1500
      socket.getOutputStream().write("GET /ready HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
      val statusLine=BufferedReader(InputStreamReader(socket.getInputStream())).readLine().orEmpty()
      statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0
     }
     if(code==200) {
      prefs.edit().putString("status","Tunnel process ready; checking public MCP endpoint…").apply()
      log("Tunnel local readiness PASS (HTTP 200); public endpoint verification is still required.")
      verifyPublicEndpoint()
      return@Thread
     }
     if(attempt%5==0) log("Tunnel readiness probe HTTP $code (attempt ${attempt+1}/40)")
     prefs.edit().putString("status","Tunnel running; local readiness HTTP $code").apply()
    } catch(e:Exception) {
     if(attempt%5==0) log("Tunnel readiness probe failed type=${e.javaClass.simpleName} message=${e.message}")
     prefs.edit().putString("status","Tunnel running; waiting for Cloudflare connection…").apply()
    }
    Thread.sleep(3000)
   }
   if(tunnel?.isAlive==true) log("TUNNEL READINESS TIMEOUT: local metrics endpoint never returned HTTP 200 after 40 probes.")
  },"cloudflared-health").start()
 }
 private fun verifyPublicEndpoint() {
  Thread({
   repeat(24) { attempt ->
    if(!prefs.getBoolean("enabled",false)) return@Thread
    try {
     val c=URL("https://mcp.semanty.tech/health").openConnection() as HttpURLConnection
     c.connectTimeout=5000; c.readTimeout=5000; c.requestMethod="GET"
     val code=c.responseCode
     val body=(if(code in 200..399) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }?.take(500) ?: ""
     if(code==200 && body.contains("\"status\":\"ok\"")) {
      prefs.edit().putString("status","PUBLIC MCP HEALTHY · https://mcp.semanty.tech/mcp").apply()
      log("PUBLIC HEALTH PASS HTTP 200; bridge health JSON reports status=ok.")
      return@Thread
     }
     if(attempt%3==0) log("PUBLIC HEALTH probe HTTP $code response=$body")
    } catch(e:Exception) {
     if(attempt%3==0) log("PUBLIC HEALTH probe failed type=${e.javaClass.simpleName} message=${e.message}")
    }
    Thread.sleep(5000)
   }
   log("PUBLIC HEALTH TIMEOUT: public /health did not return healthy within 2 minutes.")
   prefs.edit().putString("status","Tunnel process ready; public endpoint check timed out. See logs.").apply()
  },"public-mcp-health").start()
 }
 private fun scheduleTunnelRestart(exitCode:Int?) {
  Thread({
   for(attempt in 1..5) {
    if(!prefs.getBoolean("enabled",false)) return@Thread
    val delay=(attempt*3000L).coerceAtMost(30000L)
    log("RECOVERY: cloudflared exited (code ${exitCode ?: "unknown"}); restart attempt $attempt/5 in ${delay/1000}s.")
    Thread.sleep(delay)
    if(!prefs.getBoolean("enabled",false)) return@Thread
    try {
     startCloudflareTunnel()
     log("RECOVERY: cloudflared restart process launched on attempt $attempt.")
     return@Thread
    } catch(e:Exception) {
     log("RECOVERY RESTART ERROR attempt=$attempt type=${e.javaClass.name} message=${e.message} stack=${e.stackTrace.take(6).joinToString(" <- ") { it.className+"."+it.methodName+":"+it.lineNumber }}")
    }
   }
   log("RECOVERY FAILED: all 5 automatic tunnel restart attempts failed; stopping service with diagnostics retained.")
   prefs.edit().putString("status","Tunnel recovery failed after 5 attempts. Copy logs for diagnosis.").putBoolean("enabled",false).apply()
   stopSelf()
  },"tunnel-recovery").start()
 }
 override fun onDestroy() {
  prefs.edit().putBoolean("enabled",false).apply()
  log("Phone MCP service stopping by app/system request.")
  try { tunnel?.destroy(); if(tunnel?.isAlive==true) tunnel?.destroyForcibly() } catch(e:Exception) { log("Tunnel stop error: ${e.javaClass.simpleName}: ${e.message}") }
  tunnel=null
  try { server?.stop(); log("Local MCP HTTP server stopped.") } catch(e:Exception) { log("Local server stop error: ${e.javaClass.simpleName}: ${e.message}") }
  server=null
  super.onDestroy()
 }
 override fun onBind(intent:Intent?):IBinder?=null
}
