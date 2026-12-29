package tech.semanty.phonebridge

import androidx.activity.ComponentActivity
import android.content.ClipData
import android.content.ClipboardManager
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
    private lateinit var endpoint: TextView
    private lateinit var bearer: EditText
    private lateinit var tunnelToken: EditText
    private lateinit var hostname: EditText
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("folder_uri", uri.toString()).apply()
            status.text = "Shared folder selected"
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(24, 24, 24, 24) }
        val title = TextView(this).apply { text = "SAMSUNG PHONE MCP"; textSize = 22f; gravity = Gravity.CENTER }
        val subtitle = TextView(this).apply { text = "REVERSE TUNNEL ONLY"; textSize = 13f; gravity = Gravity.CENTER }
        hostname = EditText(this).apply { hint = "Public hostname (mcp.example.com)"; setText(prefs.getString("hostname", "")); setSingleLine(true) }
        tunnelToken = EditText(this).apply { hint = "Cloudflare Tunnel token"; setText(prefs.getString("tunnel_token", "")); setSingleLine(true) }
        bearer = EditText(this).apply { hint = "MCP bearer token (24+ characters)"; setText(prefs.getString("token", "")); setSingleLine(true) }
        val folder = Button(this).apply { text = "Choose shared folder" }
        val save = Button(this).apply { text = "SAVE CONFIGURATION" }
        val useSaved = Button(this).apply { text = "USE SAVED CONFIGURATION" }
        power = Button(this).apply { text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"; textSize = 20f }
        endpoint = TextView(this).apply { textSize = 14f; gravity = Gravity.CENTER; text = endpointText() }
        status = TextView(this).apply { text = prefs.getString("status", "Configure your Cloudflare tunnel, then start."); gravity = Gravity.CENTER; textSize = 14f }
        val copyLogs = Button(this).apply { text = "COPY LOGS" }
        val clearLogs = Button(this).apply { text = "CLEAR LOGS" }
        root.addView(title); root.addView(subtitle); root.addView(hostname); root.addView(tunnelToken); root.addView(bearer)
        root.addView(folder); root.addView(save); root.addView(useSaved); root.addView(power); root.addView(endpoint); root.addView(status)
        root.addView(copyLogs); root.addView(clearLogs)
        setContentView(ScrollView(this).apply { addView(root) })
        folder.setOnClickListener { folderPicker.launch(null) }
        save.setOnClickListener { saveConfig(); status.text = "Configuration saved on this phone." }
        useSaved.setOnClickListener {
            val savedHost = prefs.getString("hostname", null)
            val savedTunnel = prefs.getString("tunnel_token", null)
            val savedBearer = prefs.getString("token", null)
            if (savedHost.isNullOrBlank() || savedTunnel.isNullOrBlank() || savedBearer.isNullOrBlank()) {
                status.text = "No complete saved configuration yet. Fill the fields and tap SAVE CONFIGURATION."
            } else {
                hostname.setText(savedHost)
                tunnelToken.setText(savedTunnel)
                bearer.setText(savedBearer)
                endpoint.text = endpointText()
                status.text = "Saved configuration loaded. Tap START TUNNEL when ready."
            }
        }
        copyLogs.setOnClickListener {
            val logs = prefs.getString("logs", "") ?: ""
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Samsung Phone MCP logs", if (logs.isBlank()) "No logs recorded yet." else logs))
            Toast.makeText(this, "Logs copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        clearLogs.setOnClickListener {
            prefs.edit().remove("logs").apply()
            Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show()
        }
        power.setOnClickListener {
            if (prefs.getBoolean("enabled", false)) {
                stopService(Intent(this, BridgeService::class.java))
                prefs.edit().putBoolean("enabled", false).putString("status", "Tunnel stopped").apply()
                power.text = "START TUNNEL"; status.text = "Tunnel stopped"
            } else {
                val h = hostname.text.toString().trim()
                val ct = tunnelToken.text.toString().trim()
                val bt = bearer.text.toString().trim()
                if (!h.contains(".") || h.contains("/") || h.contains(" ")) { status.text = "Enter the public hostname configured in Cloudflare."; return@setOnClickListener }
                if (ct.isBlank()) { status.text = "Paste your Cloudflare Tunnel token."; return@setOnClickListener }
                if (bt.length < 24) { status.text = "MCP bearer token must contain at least 24 characters."; return@setOnClickListener }
                saveConfig()
                prefs.edit().putBoolean("enabled", true).putString("status", "Starting MCP server and reverse tunnel…").apply()
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                power.text = "STOP TUNNEL"; status.text = "Starting MCP server and reverse tunnel…"
            }
        }
    }
    private fun saveConfig() {
        prefs.edit().putString("hostname", hostname.text.toString().trim())
            .putString("tunnel_token", tunnelToken.text.toString().trim())
            .putString("token", bearer.text.toString().trim()).apply()
        endpoint.text = endpointText()
    }
    private fun endpointText(): String {
        val h = prefs.getString("hostname", "") ?: ""
        return if (h.isBlank()) "Public MCP URL will appear here" else "MCP URL:\\nhttps://$h/mcp"
    }
    override fun onResume() {
        super.onResume()
        endpoint.text = endpointText()
        status.text = prefs.getString("status", "Configure your Cloudflare tunnel, then start.")
        power.text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
    }
}