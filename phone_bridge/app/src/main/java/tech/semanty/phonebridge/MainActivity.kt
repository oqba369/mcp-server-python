package tech.semanty.phonebridge

import androidx.activity.ComponentActivity
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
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
    private lateinit var tunnelToken: EditText
    private lateinit var logView: TextView
    private lateinit var logsScroll: ScrollView
    private lateinit var batteryOptimizationStatus: TextView

    private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val refreshLogs = object : Runnable {
        override fun run() {
            if (::logView.isInitialized) {
                val latest = (prefs.getString("logs", "No logs yet.") ?: "No logs yet.").takeLast(12000)
                if (logView.text.toString() != latest) {
                    logView.text = latest
                    scrollLogsToEnd()
                }
            }
            if (::status.isInitialized) status.text = prefs.getString("status", status.text.toString())
            if (::power.isInitialized) power.text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
            updateBatteryOptimizationStatus()
            refreshHandler.postDelayed(this, 2000)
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
        root.addView(TextView(this).apply { text = "ANDROID2 PHONE MCP"; textSize = 23f; gravity = Gravity.CENTER })
        root.addView(TextView(this).apply { text = "CLOUDFLARE TUNNEL"; textSize = 13f; gravity = Gravity.CENTER })
        tunnelToken = EditText(this).apply {
            hint = "Cloudflare Tunnel Token"
            setText(prefs.getString("cloudflare_token", ""))
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(tunnelToken)

        val folder = Button(this).apply { text = "CHOOSE SHARED FOLDER" }
        val save = Button(this).apply { text = "SAVE CONFIGURATION" }
        val load = Button(this).apply { text = "USE SAVED CONFIGURATION" }
        power = Button(this).apply {
            text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
            textSize = 19f
        }
        endpoint = TextView(this).apply { gravity = Gravity.CENTER; text = endpointText() }
        status = TextView(this).apply {
            gravity = Gravity.CENTER
            text = prefs.getString("status", "Enter your Cloudflare Tunnel token to start the phone MCP server.")
        }
        root.addView(folder)
        root.addView(save)
        root.addView(load)
        root.addView(power)
        root.addView(endpoint)
        root.addView(status)

        root.addView(TextView(this).apply {
            text = "BACKGROUND RELIABILITY"
            textSize = 17f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "To keep the tunnel connected while the screen is locked, allow unrestricted background operation. The service holds CPU and Wi-Fi awake while running and automatically reconnects after network loss. This uses more battery."
            textSize = 13f
            gravity = Gravity.CENTER
        })
        batteryOptimizationStatus = TextView(this).apply { gravity = Gravity.CENTER }
        val batteryOptimization = Button(this).apply { text = "ALLOW BACKGROUND OPERATION" }
        root.addView(batteryOptimizationStatus)
        root.addView(batteryOptimization)
        batteryOptimization.setOnClickListener { requestBatteryOptimizationExemption() }

        root.addView(TextView(this).apply {
            text = "NEW MCP CONNECTIONS — OWNER PASSWORD"
            textSize = 17f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Set a private password on this phone. Existing ChatGPT connections stay connected; every new approval requires this password."
            textSize = 13f
            gravity = Gravity.CENTER
        })
        val ownerPassword = EditText(this).apply {
            hint = "New owner password (12+ characters)"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val ownerPasswordConfirm = EditText(this).apply {
            hint = "Confirm owner password"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val ownerPasswordStatus = TextView(this).apply {
            gravity = Gravity.CENTER
            text = if (OwnerPasswordGate(SharedPreferencesOwnerPasswordStore(prefs)).isConfigured())
                "Owner password is configured. New connections require it."
            else "No owner password configured. New connections are blocked until you set one."
        }
        val saveOwnerPassword = Button(this).apply { text = "SAVE OWNER PASSWORD" }
        root.addView(ownerPassword)
        root.addView(ownerPasswordConfirm)
        root.addView(saveOwnerPassword)
        root.addView(ownerPasswordStatus)
        saveOwnerPassword.setOnClickListener {
            val first = ownerPassword.text.toString()
            val second = ownerPasswordConfirm.text.toString()
            when {
                first.length !in OwnerPasswordGate.MIN_PASSWORD_LENGTH..OwnerPasswordGate.MAX_PASSWORD_LENGTH ->
                    ownerPasswordStatus.text = "Use a password between 12 and 128 characters."
                first != second ->
                    ownerPasswordStatus.text = "The passwords do not match."
                else -> try {
                    OwnerPasswordGate(SharedPreferencesOwnerPasswordStore(prefs)).configurePassword(first)
                    ownerPassword.text.clear()
                    ownerPasswordConfirm.text.clear()
                    ownerPasswordStatus.text = "Owner password saved securely. New MCP approvals now require it."
                    Toast.makeText(this, "Owner password saved", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    ownerPasswordStatus.text = "Could not save password: " + (e.message ?: "storage error")
                }
            }
        }

        root.addView(TextView(this).apply { text = "ROOT ACCESS (MAGISK)"; textSize = 17f })
        rootStatus = TextView(this).apply { text = "Root access not checked."; gravity = Gravity.CENTER }
        val rootCheck = Button(this).apply { text = "REQUEST / CHECK MAGISK ACCESS" }
        val remoteRoot = Switch(this).apply {
            text = "ALLOW REMOTE ROOT COMMANDS AND SCREENSHOTS"
            isChecked = prefs.getBoolean("remote_root_tools_enabled", false)
            setOnCheckedChangeListener { _, enabled ->
                prefs.edit().putBoolean("remote_root_tools_enabled", enabled).apply()
                appendLog("Remote root command access " + if (enabled) "enabled" else "disabled")
            }
        }
        val rootCommands = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Check root identity", "Device details", "Storage usage", "Network interfaces", "Battery status"))
        }
        val runRoot = Button(this).apply { text = "RUN SELECTED ROOT DIAGNOSTIC" }
        val remoteFileWrite = Switch(this).apply {
            text = "ALLOW REMOTE FILE WRITES (SELECTED FOLDER ONLY)"
            isChecked = prefs.getBoolean("remote_file_write_enabled", false)
            setOnCheckedChangeListener { _, enabled ->
                prefs.edit().putBoolean("remote_file_write_enabled", enabled).apply()
                appendLog("Remote file writes " + if (enabled) "enabled" else "disabled")
            }
        }
        val remoteUi = Switch(this).apply {
            text = "ALLOW REMOTE SCREEN INTERACTION"
            isChecked = prefs.getBoolean("remote_ui_enabled", false)
            setOnCheckedChangeListener { _, enabled ->
                prefs.edit().putBoolean("remote_ui_enabled", enabled).apply()
                appendLog("Remote screen interaction " + if (enabled) "enabled" else "disabled")
            }
        }
        val accessibilitySettings = Button(this).apply { text = "OPEN ACCESSIBILITY SETTINGS" }
        accessibilitySettings.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        root.addView(rootStatus)
        root.addView(rootCheck)
        root.addView(remoteRoot)
        root.addView(remoteUi)
        root.addView(remoteFileWrite)
        root.addView(accessibilitySettings)
        root.addView(rootCommands)
        root.addView(runRoot)

        root.addView(TextView(this).apply { text = "LOGS"; textSize = 17f })
        logView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            text = (prefs.getString("logs", "No logs yet.") ?: "No logs yet.").takeLast(12000)
            setTextIsSelectable(true)
            setPadding(10, 10, 10, 10)
        }
        logsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(logView)
            layoutParams = LinearLayout.LayoutParams(-1, 230)
        }
        root.addView(logsScroll)
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val copy = Button(this).apply { text = "COPY LOGS" }
        val clear = Button(this).apply { text = "CLEAR LOGS" }
        buttons.addView(copy)
        buttons.addView(clear)
        root.addView(buttons)
        setContentView(ScrollView(this).apply { addView(root) })

        folder.setOnClickListener { folderPicker.launch(null) }
        save.setOnClickListener { saveConfig(); status.text = "Configuration saved on this phone." }
        load.setOnClickListener {
            val id = prefs.getString("cloudflare_token", null)
            if (id.isNullOrBlank()) {
                status.text = "No saved Cloudflare Tunnel configuration. Enter the token and save first."
            } else {
                tunnelToken.setText(id)
                endpoint.text = endpointText()
                status.text = "Saved configuration loaded."
            }
        }
        copy.setOnClickListener {
            val logs = prefs.getString("logs", "") ?: ""
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(
                ClipData.newPlainText("Phone MCP logs", if (logs.isBlank()) "No logs recorded yet." else logs))
            Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
        }
        clear.setOnClickListener {
            synchronized(prefs) { prefs.edit().remove("logs").apply() }
            logView.text = "Logs cleared."
            Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show()
        }

        power.setOnClickListener {
            if (prefs.getBoolean("enabled", false)) {
                // Clear desired-running state before stopping. Lifecycle callbacks never clear it.
                prefs.edit().putBoolean("enabled", false)
                    .putString("status", "Tunnel stopped by you from the app.").commit()
                stopService(Intent(this, BridgeService::class.java))
                power.text = "START TUNNEL"
                status.text = "Tunnel stopped by you from the app."
                appendLog("User pressed STOP TUNNEL. Automatic recovery is now disabled.")
            } else {
                val token = tunnelToken.text.toString().trim()
                if (token.isBlank()) {
                    status.text = "Paste the Cloudflare Tunnel token from Zero Trust."
                    return@setOnClickListener
                }
                saveConfig()
                prefs.edit().putBoolean("enabled", true)
                    .putString("status", "Starting local MCP server and Cloudflare Tunnel…")
                    .commit()
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_START))
                power.text = "STOP TUNNEL"
                status.text = "Starting local MCP server and Cloudflare Tunnel…"
                appendLog("User pressed START TUNNEL. Automatic recovery is enabled until STOP TUNNEL is pressed.")
            }
        }

        rootCheck.setOnClickListener { runRootCommand("id", "Magisk root permission check", rootStatus) }
        runRoot.setOnClickListener {
            val selected = rootCommands.selectedItemPosition
            val commands = listOf("id", "getprop ro.product.model; getprop ro.build.version.release", "df -h /data", "ip addr", "dumpsys battery")
            val labels = listOf("Root identity", "Device details", "Storage usage", "Network interfaces", "Battery status")
            runRootCommand(commands[selected], labels[selected], rootStatus)
        }

        updateBatteryOptimizationStatus()
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val manager = getSystemService(POWER_SERVICE) as PowerManager
        return manager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun updateBatteryOptimizationStatus() {
        if (!::batteryOptimizationStatus.isInitialized) return
        batteryOptimizationStatus.text = if (isBatteryOptimizationIgnored()) {
            "Background restriction exemption: ENABLED"
        } else {
            "Background restriction exemption: NOT ENABLED — Android may pause network activity during sleep."
        }
    }

    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isBatteryOptimizationIgnored()) {
            updateBatteryOptimizationStatus()
            Toast.makeText(this, "Background operation is already unrestricted.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                )
            }
        }
    }

    private fun runRootCommand(command: String, label: String, target: TextView) {
        target.text = "Requesting Magisk superuser permission…"
        Thread {
            try {
                val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }.take(12000)
                val exit = process.waitFor()
                appendLog("[ROOT] " + label + " (exit " + exit + ")\n" + output)
                runOnUiThread { target.text = if (exit == 0) "Root granted · " + label else "Root command failed · " + label }
            } catch (e: Exception) {
                val message = label + " failed: " + (e.message ?: e.javaClass.simpleName)
                appendLog("[ROOT] " + message)
                runOnUiThread { target.text = message }
            }
        }.start()
    }

    private fun appendLog(message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        val updated = synchronized(prefs) {
            val old = prefs.getString("logs", "") ?: ""
            (old + "[" + stamp + "] [APP] " + message + "\n").takeLast(30000).also {
                prefs.edit().putString("logs", it).apply()
            }
        }
        runOnUiThread {
            logView.text = updated.takeLast(12000)
            scrollLogsToEnd()
        }
    }

    private fun saveConfig() {
        prefs.edit().putString("cloudflare_token", tunnelToken.text.toString().trim()).remove("bearer_token").apply()
        endpoint.text = endpointText()
    }

    private fun endpointText() = "MCP URL: https://mcp.semanty.tech/mcp"

    override fun onResume() {
        super.onResume()
        endpoint.text = endpointText()
        status.text = prefs.getString("status", "Enter your Cloudflare Tunnel token to start the phone MCP server.")
        power.text = if (prefs.getBoolean("enabled", false)) "STOP TUNNEL" else "START TUNNEL"
        logView.text = (prefs.getString("logs", "No logs yet.") ?: "No logs yet.").takeLast(12000)
        updateBatteryOptimizationStatus()
        scrollLogsToEnd()
    }

    override fun onStart() {
        super.onStart()
        refreshHandler.removeCallbacks(refreshLogs)
        refreshHandler.post(refreshLogs)
    }

    override fun onDestroy() {
        refreshHandler.removeCallbacks(refreshLogs)
        super.onDestroy()
    }

    private fun scrollLogsToEnd() {
        if (!::logsScroll.isInitialized) return
        logsScroll.post { logsScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }
}
