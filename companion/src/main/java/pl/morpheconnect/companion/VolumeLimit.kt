package pl.morpheconnect.companion

import android.content.Context
import android.media.AudioManager
import android.os.Build
import org.json.JSONArray
import java.util.Calendar

internal fun deviceName(context: Context): String =
    context.getSharedPreferences("host_config", Context.MODE_PRIVATE).getString("device_name", null)
        ?.takeIf { it.isNotBlank() } ?: Build.MODEL.take(32)

internal class VolumeLimit(context: Context) {
    private val prefs = context.getSharedPreferences("host_config", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(AudioManager::class.java)
    fun percent(): Int {
        if (!prefs.getBoolean("volume_schedule_enabled", false)) return 100
        val now = Calendar.getInstance()
        val minute = now.get(Calendar.HOUR_OF_DAY)*60 + now.get(Calendar.MINUTE)
        val rows = runCatching { JSONArray(prefs.getString("volume_schedule", "[]")) }.getOrElse { JSONArray() }
        val periods = (0 until rows.length()).mapNotNull { i ->
            rows.optJSONArray(i)?.takeIf { it.length() == 3 }?.let {
                intArrayOf(it.optInt(0,-1),it.optInt(1,-1),it.optInt(2,-1))
            }
        }.toTypedArray()
        return VolumeSchedule.percent(minute, periods)
    }
    fun maximum(): Int {
        val stream = AudioManager.STREAM_MUSIC
        val min = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        return VolumeSchedule.index(min, audio.getStreamMaxVolume(stream), percent())
    }
    fun enforce() {
        if (audio.isVolumeFixed) return
        val stream = AudioManager.STREAM_MUSIC
        val limit = maximum()
        if (audio.getStreamVolume(stream) > limit) audio.setStreamVolume(stream, limit, 0)
    }
}
