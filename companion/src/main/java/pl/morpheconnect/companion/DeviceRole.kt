package pl.morpheconnect.companion

import android.os.Build

/** Fixed hardware role shared by every MCC entry point. */
internal object DeviceRole {
    val isHost: Boolean
        get() = DeviceRolePolicy.isHost(Build.MANUFACTURER, Build.MODEL, Build.DEVICE)
    val label: String
        get() = if (isHost) "Odtwarzacz (Note 4)" else "Pilot Wi-Fi"
}
