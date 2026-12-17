package pl.morpheconnect.companion

import android.content.Context
import org.json.JSONObject

/** Persist explicit radio intent at the transport, not from stale network snapshots. */
internal class PlaybackRecovery(private val context: Context) {
    private val prefs=context.getSharedPreferences("playback_recovery",Context.MODE_PRIVATE)
    private val config=context.getSharedPreferences("host_config",Context.MODE_PRIVATE)
    fun enabled()=config.getBoolean("smart_recovery",false)
    fun local()=context.getSharedPreferences("lan_client",Context.MODE_PRIVATE).getString("selected",null)==null
    fun radioStarted(station:String) {
        prefs.edit().putString("radio",station).remove("music").commit()
    }
    fun radioStopped() { prefs.edit().remove("radio").commit() }
    fun clear() { prefs.edit().clear().commit() }
    fun hasRadio()=prefs.getString("radio",null)!=null
    fun takeRadio():String? {
        val station=prefs.getString("radio",null)
        if(station!=null)prefs.edit().remove("radio").commit()
        return station
    }
    fun music(state:JSONObject) {
        if(!state.optBoolean("ok") || !local())return
        val video=state.optString("videoId")
        if(state.optBoolean("playing") && video.isNotEmpty()) {
            if(prefs.getString("music",null)!=video)
                prefs.edit().remove("radio").putString("music",video).commit()
        } else if(state.optString("state") in setOf("paused","stopped","none")) {
            prefs.edit().remove("music").commit()
        }
    }
    fun takeMusicError(state:JSONObject):Boolean {
        if(!enabled() || !local() || state.optString("state")!="error")return false
        val video=state.optString("videoId")
        if(video.isBlank() || prefs.getString("music",null)!=video)return false
        prefs.edit().remove("music").commit()
        return true
    }
    companion object {
        fun disarm(context:Context) { PlaybackRecovery(context).clear() }
    }
}
