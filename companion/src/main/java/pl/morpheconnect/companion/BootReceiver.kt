package pl.morpheconnect.companion

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!DeviceRole.isHost) return
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = context.getSharedPreferences("host_config", Context.MODE_PRIVATE)
        if (pairingCapability(context)==null) return
        val share=prefs.getBoolean("auto_start",false) && prefs.getBoolean("share_requested",false)
        val recovery=PlaybackRecovery(context)
        val localRestore=recovery.enabled() && recovery.local() && recovery.hasRadio()
        val timer=SleepPolicy(context).remaining()>=0
        if(!share && !localRestore && !timer)return
        val service=Intent(context,PlayerHostService::class.java)
        if(!share)service.setAction("LOCAL_RADIO")
        runCatching { context.startForegroundService(service) }
            .onFailure { android.util.Log.w("ConnectCompanion", "Autostart blocked: " + it.javaClass.simpleName) }
    }
}
