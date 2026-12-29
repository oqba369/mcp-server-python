package tech.semanty.phonebridge
import androidx.activity.ComponentActivity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
 private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }
 private lateinit var status: TextView
 private lateinit var power: Button
 private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
  if (uri != null) { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); prefs.edit().putString("folder_uri", uri.toString()).apply(); status.text = "Shared folder selected" }
 }
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; gravity=Gravity.CENTER; setPadding(28,36,28,36) }
  val title=TextView(this).apply { text="SAMSUNG PHONE BRIDGE"; textSize=20f; gravity=Gravity.CENTER }
  val endpoint=EditText(this).apply { hint="https://your-server.onrender.com"; setText(prefs.getString("endpoint","")); singleLine=true }
  val token=EditText(this).apply { hint="Pairing token"; setText(prefs.getString("token","")); singleLine=true }
  val folder=Button(this).apply { text="Choose shared folder" }
  val save=Button(this).apply { text="Save connection settings" }
  power=Button(this).apply { text=if(prefs.getBoolean("enabled",false)) "TURN OFF" else "TURN ON"; textSize=22f }
  status=TextView(this).apply { text="Choose a folder, save settings, then connect."; gravity=Gravity.CENTER; textSize=14f }
  root.addView(title); root.addView(endpoint); root.addView(token); root.addView(folder); root.addView(save); root.addView(power); root.addView(status); setContentView(root)
  folder.setOnClickListener { folderPicker.launch(null) }
  save.setOnClickListener { prefs.edit().putString("endpoint",endpoint.text.toString().trim().removeSuffix("/")).putString("token",token.text.toString().trim()).apply(); status.text="Settings saved" }
  power.setOnClickListener {
   if(prefs.getBoolean("enabled",false)) { stopService(Intent(this,BridgeService::class.java)); prefs.edit().putBoolean("enabled",false).apply(); power.text="TURN ON"; status.text="Disconnected" }
   else {
    val base=endpoint.text.toString().trim().removeSuffix("/"); val key=token.text.toString().trim()
    if(!base.startsWith("https://") || key.length<24) { status.text="Enter an HTTPS server URL and a strong pairing token."; return@setOnClickListener }
    prefs.edit().putString("endpoint",base).putString("token",key).putBoolean("enabled",true).apply()
    ContextCompat.startForegroundService(this,Intent(this,BridgeService::class.java)); power.text="TURN OFF"; status.text="Connecting…"
   }
  }
 }
}
