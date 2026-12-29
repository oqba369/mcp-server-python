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
    private lateinit var token: EditText
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("folder_uri", uri.toString()).apply()
            status.text = "Shared folder selected"
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(24, 28, 24, 28) }
        val title = TextView(this).apply { text = "SAMSUNG PHONE MCP"; textSize = 22f; gravity = Gravity.CENTER }
        val mode = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Direct server", "Reverse tunnel (coming next)")) }
        token = EditText(this).apply { hint = "Private bearer token (24+ characters)"; setText(prefs.getString("token", "")); setSingleLine(true) }
        val folder = Button(this).apply { text = "Choose shared folder" }
        val save = Button(this).apply { text = "Save token" }
        power = Button(this).apply { text = if (prefs.getBoolean("enabled", false)) "TURN OFF" else "TURN ON"; textSize = 22f }
        status = TextView(this).apply { text = "Direct MCP endpoint: http://127.0.0.1:8765/mcp\nSelect a folder and set a private token."; gravity = Gravity.CENTER; textSize = 14f }
        root.addView(title); root.addView(mode); root.addView(token); root.addView(folder); root.addView(save); root.addView(power); root.addView(status)
        setContentView(root)
        folder.setOnClickListener { folderPicker.launch(null) }
        save.setOnClickListener { prefs.edit().putString("token", token.text.toString().trim()).apply(); status.text = "Token saved" }
        power.setOnClickListener {
            if (prefs.getBoolean("enabled", false)) {
                stopService(Intent(this, BridgeService::class.java)); prefs.edit().putBoolean("enabled", false).apply()
                power.text = "TURN ON"; status.text = "MCP server stopped"
            } else {
                val key = token.text.toString().trim()
                if (key.length < 24) { status.text = "Use a token with at least 24 characters."; return@setOnClickListener }
                prefs.edit().putString("token", key).putBoolean("enabled", true).apply()
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                power.text = "TURN OFF"; status.text = "Starting local MCP server on port 8765…"
            }
        }
    }
}