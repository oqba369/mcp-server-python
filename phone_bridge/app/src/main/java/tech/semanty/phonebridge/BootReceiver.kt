package tech.semanty.phonebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
        val shouldRun = prefs.getBoolean("enabled", false)
        val tokenPresent = !prefs.getString("cloudflare_token", "").isNullOrBlank()
        if (!shouldRun || !tokenPresent) {
            Log.i("PhoneMcpBoot", "Bridge remains stopped; no persisted running request.")
            return
        }

        try {
            val serviceIntent = Intent(context, BridgeService::class.java).setAction(BridgeService.ACTION_START)
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i("PhoneMcpBoot", "Started Phone MCP foreground service after $action.")
        } catch (e: Exception) {
            Log.e("PhoneMcpBoot", "Could not restart Phone MCP foreground service: " + e.message, e)
        }
    }
}