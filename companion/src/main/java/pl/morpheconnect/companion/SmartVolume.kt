package pl.morpheconnect.companion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.ArrayDeque

/** Host only. Measures output-mix RMS/peak, never records microphone audio or saves samples.
 * A stable reference is held across source changes. The controller only attenuates.
 * All entry points are called under the host's LocalPlayer lock, on worker threads.
 */
internal class SmartVolume(
    private val context: Context, private val player: LocalPlayer, private val radio: RadioEngine
) {
    private val prefs = context.getSharedPreferences("smart_volume", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(AudioManager::class.java)
    @Volatile private var meter: Visualizer? = null
    private var source = "music"
    private var gain = 1f
    private var reference: Int? = null
    private val samples = ArrayDeque<Int>()
    private var lastValid = 0L
    private var lastAdjust = 0L
    private var settleUntil = 0L
    private var adjustmentDeadline = 0L
    private var lastOpenAttempt = -60000L
    private var route = ""
    private var streamVolume = -1
    private var active = false
    private var nativeSupported = false
    private var musicTrack = ""
    private var manualUntil = 0L

    private fun allowed() = prefs.getBoolean("enabled", false) &&
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun routeKey(): String = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .map { it.type }.sorted().joinToString("_")

    private fun native(value: Float? = null): JSONObject? = runCatching {
        val request = JSONObject().put("op", "SMART_VOLUME_NATIVE")
        if (value != null) request.put("gain", value.toDouble())
        player.call(request).takeIf { it.optBoolean("ok") }
    }.getOrNull()

    private fun releaseMeter() {
        val old = meter
        meter = null
        runCatching { old?.release() }
    }

    private fun ensureMeter(now: Long): Boolean {
        if (meter != null) return true
        if (now - lastOpenAttempt < 30000L) return false
        lastOpenAttempt = now
        var opened: Visualizer? = null
        return try {
            opened = Visualizer(0)
            check(opened.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED) == Visualizer.SUCCESS)
            check(opened.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS) == Visualizer.SUCCESS)
            check(opened.setEnabled(true) == Visualizer.SUCCESS)
            if (closed) { opened.release(); return false }
            meter = opened
            Log.i("SmartVolume", "Output mix meter enabled")
            true
        } catch (error: Exception) {
            runCatching { opened?.release() }
            Log.w("SmartVolume", "Output meter unavailable: " + error.javaClass.simpleName)
            false
        }
    }

    private fun clearWindow(now: Long) {
        samples.clear()
        lastValid = 0L
        settleUntil = now + 1800L
        lastAdjust = now
    }

    private fun key(id: String) = "gain:" + route + ":" + id

    private fun applyGain(value: Float, deferRadio: Boolean = false): Boolean {
        val next = SmartVolumeMath.clamp(value.toDouble())
        if (source == "music") {
            val state = native(next)
            nativeSupported = state?.optBoolean("supported") == true
            if (!nativeSupported) {
                gain = 1f
                return false
            }
            gain = state!!.optDouble("gain", next.toDouble()).toFloat()
        } else {
            radio.setSmartGain(next, !deferRadio)
            gain = next
        }
        return true
    }

    /** Manual volume always cancels an outstanding transition, without changing gain. */
    fun manualVolumeChanged(value: Int, now: Long = SystemClock.elapsedRealtime()) {
        streamVolume = value
        reference = null
        adjustmentDeadline = 0L
        manualUntil = now + 2500L
        clearWindow(now)
    }

    private fun startTransition(now: Long) {
        clearWindow(now)
        adjustmentDeadline = if (now >= manualUntil) now + 18000L else 0L
    }

    private fun select(id: String, now: Long, deferRadio: Boolean = false) {
        if (source == id) return
        if (reference == null && samples.size >= 7 && now - lastValid <= 5000L)
            reference = SmartVolumeMath.median(samples.toIntArray())
        source = id
        musicTrack = ""
        startTransition(now)
        val learned = prefs.getFloat(key(id), if (id == "music") 1f else 0.5f)
        // No changes when the meter cannot run. A learned gain is safe, but
        // applying it without a working meter would hide unexpected device issues.
        if (now >= manualUntil && allowed() && ensureMeter(now) && reference != null) applyGain(learned, deferRadio)
        else if (now >= manualUntil) applyGain(1f, deferRadio)
        else applyGain(gain, deferRadio)
    }

    fun diagnostics(): JSONObject = JSONObject()
        .put("enabled", allowed()).put("meter", meter != null)
        .put("source", source).put("nativeSupported", nativeSupported)
        .put("transition", adjustmentDeadline > SystemClock.elapsedRealtime())
        .put("gainDb", 20.0 * kotlin.math.log10(gain.toDouble()))
        .put("referenceDb", reference?.let { it / 100.0 } ?: JSONObject.NULL)

    fun beforeRadio(station: String) {
        if (!allowed()) return
        select("radio:" + station, SystemClock.elapsedRealtime(), true)
    }

    fun beforeMusic() {
        if (!allowed()) return
        select("music", SystemClock.elapsedRealtime())
    }

    fun tick(suppressMeasurement:Boolean=false) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (!allowed()) {
            if (active) {
                releaseMeter()
                radio.setSmartGain(1f)
                native(1f)
                active = false
                reference = null
                source = "music"
                musicTrack = ""
                adjustmentDeadline = 0L
                gain = 1f
                clearWindow(now)
            }
            return
        }
        if (!ensureMeter(now)) return
        if (!active) {
            active = true
            route = routeKey()
            streamVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            clearWindow(now)
        }
        val newRoute = routeKey()
        val newVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (newRoute != route || newVolume != streamVolume) {
            // The physical volume control always wins. Relearn the reference.
            route = newRoute
            manualVolumeChanged(newVolume, now)
        }
        val state = radio.status()
        val id = if (state.optBoolean("active")) "radio:" + state.optString("station") else "music"
        select(id, now)
        val playing = if (id == "music") {
            // Renew the native gain lease; no queue snapshot or artwork transfer.
            val info = native(gain)
            nativeSupported = info?.optBoolean("supported") == true
            info?.optBoolean("playing") == true
        } else state.optBoolean("playing")
        if (id == "music" && playing && !suppressMeasurement) {
            // LOCAL_MUSIC_STATE also detects automatic advancement, not just next/previous commands.
            val track = runCatching { player.call(JSONObject().put("op", "LOCAL_MUSIC_STATE")) }
                .getOrNull()?.takeIf { it.optBoolean("ok") && it.optBoolean("hasTrack") }
                ?.optString("videoId").orEmpty()
            if (track.isNotBlank() && track != musicTrack) {
                if (musicTrack.isNotBlank()) startTransition(now)
                musicTrack = track
            }
        }
        if (suppressMeasurement || !playing || !audio.isMusicActive || newVolume == 0) {
            clearWindow(now)
            return
        }
        if (now < settleUntil) return
        val measured = Visualizer.MeasurementPeakRms()
        val result = runCatching { meter!!.getMeasurementPeakRms(measured) }.getOrDefault(-1)
        if (result != Visualizer.SUCCESS) {
            releaseMeter()
            return
        }
        if (!SmartVolumeMath.valid(measured.mRms, measured.mPeak)) {
            if (lastValid > 0L && now - lastValid > 5000L) samples.clear()
            return
        }
        samples.addLast(measured.mRms)
        while (samples.size > 9) samples.removeFirst()
        lastValid = now
        if (samples.size < 7) return
        val level = SmartVolumeMath.median(samples.toIntArray())
        if (reference == null) {
            reference = level
            Log.i("SmartVolume", "Reference " + source + ": " + level + " mB")
            return
        }
        if (adjustmentDeadline == 0L || now > adjustmentDeadline || now - lastAdjust < 3500L) return
        if (id == "music" && !nativeSupported) return
        val target = reference ?: return
        val next = SmartVolumeMath.adjust(gain, target, level)
        // Evaluate once per confirmed source/track transition. Never chase musical dynamics.
        adjustmentDeadline = 0L
        if (kotlin.math.abs(next - gain) < 0.005f) return
        if (applyGain(next)) {
            prefs.edit().putFloat(key(id), gain).apply()
            Log.i("SmartVolume", "Adjusted " + id + " to " + gain + " (RMS " + level + " mB)")
            clearWindow(now)
        }
    }

    @Volatile private var closed = false

    fun releaseOnShutdown() {
        closed = true
        // Host destruction runs on the main looper; do not make a Binder call there.
        releaseMeter()
        active = false
    }
}
