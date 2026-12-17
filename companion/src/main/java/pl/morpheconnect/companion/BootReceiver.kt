package pl.morpheconnect.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("host_config", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_start", false) || !prefs.getBoolean("share_requested", false) ||
            pairingCapability(context) == null) return
        runCatching { context.startForegroundService(Intent(context, PlayerHostService::class.java)) }
            .onFailure { android.util.Log.w("ConnectCompanion", "Autostart blocked: " + it.javaClass.simpleName) }
    }
}
