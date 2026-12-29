package tech.semanty.phonebridge
import android.app.*
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import androidx.core.app.NotificationCompat
import okhttp3.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

class BridgeService : Service() {
 private var socket:WebSocket?=null
 private val prefs by lazy { getSharedPreferences("bridge",MODE_PRIVATE) }
 private val client=OkHttpClient.Builder().readTimeout(0,TimeUnit.MILLISECONDS).build()
 override fun onCreate() {
  super.onCreate(); val channel="phone_bridge"
  if(Build.VERSION.SDK_INT>=26) getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(channel,"Phone Bridge",NotificationManager.IMPORTANCE_LOW))
  val notification=NotificationCompat.Builder(this,channel).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Samsung Phone Bridge").setContentText("Remote connection is active").setOngoing(true).build()
  startForeground(7,notification); connect()
 }
 private fun connect() {
  val endpoint=prefs.getString("endpoint","")?:return; val token=prefs.getString("token","")?:return
  val req=Request.Builder().url(endpoint.replaceFirst("https://","wss://")+"/phone/ws").header("X-Device-Token",token).build()
  socket=client.newWebSocket(req,object:WebSocketListener(){
   override fun onOpen(webSocket:WebSocket,response:Response){webSocket.send(JSONObject().put("type","status").put("device",JSONObject().put("model",Build.MODEL).put("manufacturer",Build.MANUFACTURER).put("android",Build.VERSION.RELEASE)).toString())}
   override fun onMessage(webSocket:WebSocket,text:String){try{val m=JSONObject(text);if(m.optString("type")=="request")handle(m)}catch(_:Exception){}}
   override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){stopSelf()}
  })
 }
 private fun handle(msg:JSONObject) {
  val id=msg.optString("id"); val p=msg.optJSONObject("params")?:JSONObject()
  val result=try{when(msg.optString("action")){"list_files"->listFiles(p.optString("path",""));"read_text"->readText(p.optString("path",""),p.optInt("max_chars",20000));"read_file_base64"->readBase64(p.optString("path",""),p.optLong("max_bytes",5000000));else->JSONObject().put("error","Unsupported action")}}catch(e:Exception){JSONObject().put("error",e.message?:"Operation failed")}
  socket?.send(JSONObject().put("type","response").put("id",id).put("result",result).toString())
 }
 private fun rootUri()=Uri.parse(prefs.getString("folder_uri",null)?:error("Choose a shared folder first."))
 private fun resolve(path:String):Uri {
  require(!path.startsWith("/")&&!path.split("/").contains("..")){"Invalid relative path"}
  val tree=rootUri();val rootId=DocumentsContract.getTreeDocumentId(tree);var current=DocumentsContract.buildDocumentUriUsingTree(tree,rootId)
  if(path.isBlank())return current
  for(part in path.split("/").filter{it.isNotBlank()}) {
   val parent=DocumentsContract.getDocumentId(current);val children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,parent)
   val c=contentResolver.query(children,arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME),null,null,null);var found:String?=null
   c?.use{while(it.moveToNext())if(it.getString(1)==part)found=it.getString(0)}
   current=found?.let{DocumentsContract.buildDocumentUriUsingTree(tree,it)}?:error("File not found: $part")
  };return current
 }
 private fun listFiles(path:String):JSONObject {
  val tree=rootUri();val id=DocumentsContract.getDocumentId(resolve(path));val children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
  val c=contentResolver.query(children,arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_SIZE),null,null,null);val items=org.json.JSONArray()
  c?.use{while(it.moveToNext())items.put(JSONObject().put("name",it.getString(0)).put("mime_type",it.getString(1)).put("size",if(it.isNull(2))JSONObject.NULL else it.getLong(2)))}
  return JSONObject().put("path",path).put("items",items)
 }
 private fun readBytes(path:String,limit:Long):ByteArray {
  val out=ByteArrayOutputStream();contentResolver.openInputStream(resolve(path)).use{input->requireNotNull(input){"Could not open file"};val b=ByteArray(8192);var total=0L
   while(true){val n=input.read(b);if(n<0)break;total+=n;require(total<=limit){"File exceeds allowed size"};out.write(b,0,n)}
  };return out.toByteArray()
 }
 private fun readText(path:String,maxChars:Int)=JSONObject().put("path",path).put("text",readBytes(path,200000).toString(Charsets.UTF_8).take(maxChars.coerceIn(100,20000)))
 private fun readBase64(path:String,maxBytes:Long)=JSONObject().put("path",path).put("base64",Base64.getEncoder().encodeToString(readBytes(path,maxBytes.coerceIn(1024,5000000))))
 override fun onDestroy(){socket?.close(1000,"User switched bridge off");client.dispatcher.executorService.shutdown();super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}
