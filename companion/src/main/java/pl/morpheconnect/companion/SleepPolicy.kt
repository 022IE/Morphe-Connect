package pl.morpheconnect.companion

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject

/** Persist the timer on the actual receiver, not the controller. */
internal class SleepPolicy(private val context: Context) {
    private val prefs=context.getSharedPreferences("sleep_timer",Context.MODE_PRIVATE)
    private fun boot()=runCatching { Settings.Global.getInt(context.contentResolver,"boot_count") }.getOrDefault(-1)
    fun remaining(): Long=PlaybackTiming.remaining(prefs.getLong("elapsed",0),prefs.getLong("wall",0),
        prefs.getInt("boot",-1),SystemClock.elapsedRealtime(),System.currentTimeMillis(),boot())
    fun fading()=prefs.getBoolean("fade",true)
    fun arm(minutes:Int,fade:Boolean) {
        require(minutes in 1..720) { "Ustaw czas od 1 do 720 minut." }
        val duration=minutes*60000L
        check(prefs.edit().putLong("elapsed",SystemClock.elapsedRealtime()+duration)
            .putLong("wall",System.currentTimeMillis()+duration).putInt("boot",boot()).putBoolean("fade",fade).commit())
    }
    fun clear() { check(prefs.edit().clear().commit()) }
    fun state():JSONObject {
        val left=remaining()
        return JSONObject().put("active",left>=0).put("expired",left==0L)
            .put("deadline",if(left>=0) prefs.getLong("wall",0) else 0L)
            .put("fade",fading())
    }
}
