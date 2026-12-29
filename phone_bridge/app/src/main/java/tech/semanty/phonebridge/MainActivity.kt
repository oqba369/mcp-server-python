package tech.semanty.phonebridge

import androidx.activity.ComponentActivity
import android.content.*
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }
    private lateinit var status: TextView
    private lateinit var rootStatus: TextView
    private lateinit var power: Button
    private lateinit var endpoint: TextView
    private lateinit var tunnelId: EditText
    private lateinit var runtimeKey: EditText
    private lateinit var logView: TextView
 private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
 private val refreshLogs = object : Runnable {
  override fun run() {
   if (::logView.isInitialized) logView.text = prefs.getString("logs", "No logs yet.")
   if (::status.isInitialized) status.text = prefs.getString("status", status.text.toString())
   if (::power.isInitialized) power.text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
   refreshHandler.postDelayed(this, 1000)
  }
 }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("folder_uri", uri.toString()).apply()
            status.text = "Shared folder selected"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 24)
        }
        root.addView(TextView(this).apply { text = "PHONE MCP"; textSize = 23f; gravity = Gravity.CENTER })
        root.addView(TextView(this).apply { text = "OPENAI SECURE TUNNEL"; textSize = 13f; gravity = Gravity.CENTER })
        tunnelId = EditText(this).apply { hint = "OpenAI Tunnel ID (tunnel_...)"; setText(prefs.getString("tunnel_id", "")); setSingleLine(true) }
        runtimeKey = EditText(this).apply { hint = "Runtime API key (not admin key)"; setText(prefs.getString("runtime_key", "")); setSingleLine(true) }
        root.addView(tunnelId)
        root.addView(runtimeKey)

        val folder = Button(this).apply { text = "CHOOSE SHARED FOLDER" }
        val save = Button(this).apply { text = "SAVE CONFIGURATION" }
        val load = Button(this).apply { text = "USE SAVED CONFIGURATION" }
        power = Button(this).apply { text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"; textSize = 19f }
        endpoint = TextView(this).apply { gravity = Gravity.CENTER; text = endpointText() }
        status = TextView(this).apply { gravity = Gravity.CENTER; text = prefs.getString("status", "Enter your OpenAI tunnel ID and runtime key.") }
        root.addView(folder); root.addView(save); root.addView(load); root.addView(power); root.addView(endpoint); root.addView(status)

        root.addView(TextView(this).apply { text = "ROOT ACCESS (MAGISK)"; textSize = 17f })
        rootStatus = TextView(this).apply { text = "Root access not checked."; gravity = Gravity.CENTER }
        val rootCheck = Button(this).apply { text = "REQUEST / CHECK MAGISK ACCESS" }
        val rootCommands = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Check root identity", "Device details", "Storage usage", "Network interfaces", "Battery status"))
        }
        val runRoot = Button(this).apply { text = "RUN SELECTED ROOT DIAGNOSTIC" }
        root.addView(rootStatus); root.addView(rootCheck); root.addView(rootCommands); root.addView(runRoot)

        root.addView(TextView(this).apply { text = "LOGS"; textSize = 17f })
        logView = TextView(this).apply {
            textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE
            text = prefs.getString("logs", "No logs yet."); setTextIsSelectable(true); setPadding(10, 10, 10, 10)
        }
        root.addView(ScrollView(this).apply { addView(logView); layoutParams = LinearLayout.LayoutParams(-1, 230) })
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val copy = Button(this).apply { text = "COPY LOGS" }
        val clear = Button(this).apply { text = "CLEAR LOGS" }
        buttons.addView(copy); buttons.addView(clear); root.addView(buttons)
        setContentView(ScrollView(this).apply { addView(root) })

        folder.setOnClickListener { folderPicker.launch(null) }
        save.setOnClickListener { saveConfig(); status.text = "Configuration saved on this phone." }
        load.setOnClickListener {
            val id = prefs.getString("tunnel_id", null)
            val key = prefs.getString("runtime_key", null)
            if (id.isNullOrBlank() || key.isNullOrBlank()) status.text = "No complete saved configuration. Enter both values and save first."
            else { tunnelId.setText(id); runtimeKey.setText(key); endpoint.text = endpointText(); status.text = "Saved configuration loaded." }
        }
        copy.setOnClickListener {
            val logs = prefs.getString("logs", "") ?: ""
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                ClipData.newPlainText("Phone MCP logs", if (logs.isBlank()) "No logs recorded yet." else logs))
            Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
        }
        clear.setOnClickListener {
            prefs.edit().remove("logs").apply(); logView.text = "Logs cleared."
            Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show()
        }
        power.setOnClickListener {
            if (prefs.getBoolean("enabled", false)) {
                stopService(Intent(this, BridgeService::class.java))
                prefs.edit().putBoolean("enabled", false).putString("status", "Tunnel stopped").apply()
                power.text = "START TUNNEL"; status.text = "Tunnel stopped"
            } else {
                val id = tunnelId.text.toString().trim()
                val key = runtimeKey.text.toString().trim()
                if (!Regex("^tunnel_(?:[a-z0-9]{32}|[a-z0-9]{4}_[a-z0-9]{32})$").matches(id)) {
                    status.text = "Enter the complete OpenAI tunnel ID."; return@setOnClickListener
                }
                if (key.isBlank()) { status.text = "Paste a Runtime API key with Tunnels Read + Use."; return@setOnClickListener }
                saveConfig()
                prefs.edit().putBoolean("enabled", true).putString("status", "Starting local MCP server and OpenAI tunnel…").apply()
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                power.text = "STOP TUNNEL"; status.text = "Starting local MCP server and OpenAI tunnel…"
            }
        }
        rootCheck.setOnClickListener { runRootCommand("id", "Magisk root permission check", rootStatus) }
        runRoot.setOnClickListener {
            val selected = rootCommands.selectedItemPosition
            val commands = listOf("id", "getprop ro.product.model; getprop ro.build.version.release", "df -h /data", "ip addr", "dumpsys battery")
            val labels = listOf("Root identity", "Device details", "Storage usage", "Network interfaces", "Battery status")
            runRootCommand(commands[selected], labels[selected], rootStatus)
        }
    }

    private fun runRootCommand(command: String, label: String, target: TextView) {
        target.text = "Requesting Magisk superuser permission…"
        Thread {
            try {
                val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }.take(12000)
                val exit = process.waitFor()
                appendLog("[ROOT] " + label + " (exit " + exit + ")\\n" + output)
                runOnUiThread { target.text = if (exit == 0) "Root granted · " + label else "Root command failed · " + label }
            } catch (e: Exception) {
                val message = label + " failed: " + (e.message ?: e.javaClass.simpleName)
                appendLog("[ROOT] " + message)
                runOnUiThread { target.text = message }
            }
        }.start()
    }

    private fun appendLog(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val old = prefs.getString("logs", "") ?: ""
        val updated = (old + "[" + stamp + "] " + message + "\\n").takeLast(60000)
        prefs.edit().putString("logs", updated).apply()
        runOnUiThread { logView.text = updated }
    }

    private fun saveConfig() {
        prefs.edit().putString("tunnel_id", tunnelId.text.toString().trim())
            .putString("runtime_key", runtimeKey.text.toString().trim()).apply()
        endpoint.text = endpointText()
    }

    private fun endpointText(): String {
        val id = prefs.getString("tunnel_id", "") ?: ""
        return if (id.isBlank()) "ChatGPT connector tunnel ID will appear here" else "Use this Tunnel ID in ChatGPT: " + id
    }

    override fun onResume() {
        super.onResume()
        endpoint.text = endpointText()
        status.text = prefs.getString("status", "Enter your OpenAI tunnel ID and runtime key.")
        power.text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
        logView.text = prefs.getString("logs", "No logs yet.")
    }
}
