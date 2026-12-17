package pl.morpheconnect.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** All MediaPlayer state belongs to the main looper. LAN callers send station IDs, never URLs. */
internal class RadioEngine(private val context: Context) {
    companion object {
        private data class Station(val id: String, val name: String, val url: String, val category: String = "RADIO", val mayContainAds: Boolean = false)
        private val stations = listOf(
            Station("zet", "Radio ZET", "https://r.dcs.redcdn.pl/sc/o2/Eurozet/live/audio.livx?audio=5"),
            Station("chillizet", "Chillizet", "https://ch01.cdn.eurozet.pl/chi-net.mp3"),
            Station("plus", "Radio Plus", "https://pl02.cdn.eurozet.pl/plu-waw.mp3"),
            Station("antyradio", "Antyradio", "https://an.cdn.eurozet.pl/ant-waw.mp3"),
            Station("eska", "Radio ESKA", "https://waw.ic.smcdn.pl/2380-1.mp3"),
            Station("asp", "Ambient Sleeping Pill", "https://radio.stereoscenic.com/asp-s", "RELAX", false),
            Station("rp_serenity", "RP Serenity", "https://stream.radioparadise.com/serenity", "RELAX", false),
            Station("soma_drone", "SomaFM Drone Zone", "https://ice5.somafm.com/dronezone-128-mp3", "RELAX", false),
            Station("soma_space", "SomaFM Deep Space One", "https://ice5.somafm.com/deepspaceone-128-mp3", "RELAX", false),
            Station("soma_synphaera", "SomaFM Synphaera", "https://ice5.somafm.com/synphaera-128-mp3", "RELAX", false),
            Station("cotn", "COTN Radio", "https://streaming.smartradio.ch:8510/stream", "RELAX", false),
            Station("rp_mellow", "RP Mellow Mix", "https://stream.radioparadise.com/mellow-128", "RELAX", false),
            Station("art_sleep", "Radio Art Sleep", "https://live.radioart.com/fSleep.mp3", "RELAX", true),
            Station("art_spa", "Radio Art Spa", "https://live.radioart.com/fSpa.mp3", "RELAX", true),
            Station("art_stress", "Radio Art Stress Relief", "https://live.radioart.com/fStress_relief.mp3", "RELAX", true),
            Station("art_piano", "Radio Art Solo Piano", "https://live.radioart.com/fSolo_piano.mp3", "RELAX", true)
        )
        fun stationCatalog(): JSONArray = JSONArray().apply {
            stations.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("category",it.category).put("mayContainAds",it.mayContainAds)) }
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var selected: Station? = null
    private var media: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var generation = 0L
    private var phase = "idle"
    private var error = ""
    private var retries = 0
    private var closed = false
    private var smartGain = 1f
    private var fadeGain = 1f
    private var policyGain = 1f
    private val recovery=PlaybackRecovery(context)
    private var streamTitle = ""
    private val metadata = IcyMetadata(main)


    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == main.looper) return block()
        val task = FutureTask<T> { block() }
        main.post(task)
        try { return task.get(5, TimeUnit.SECONDS) }
        finally { task.cancel(false) }
    }

    private fun state() = JSONObject()
        .put("active", selected != null).put("station", selected?.id ?: "")
        .put("name", selected?.name ?: "").put("phase", phase)
        .put("playing", phase == "playing").put("error", error).put("streamTitle", streamTitle)

    fun status(): JSONObject = onMain { state() }
    fun setSmartGain(value: Float, applyNow: Boolean = true) = onMain {
        smartGain = SmartVolumeMath.clamp(value.toDouble())
        if (applyNow && phase == "playing") runCatching {
            val volume = smartGain * fadeGain * policyGain
            media?.setVolume(volume, volume)
        }
        Unit
    }
    fun setPolicyGain(value: Float) = onMain {
        policyGain=value.coerceIn(0f,1f)
        if(phase=="playing") runCatching { media?.setVolume(smartGain*fadeGain*policyGain,smartGain*fadeGain*policyGain) }
        Unit
    }
    fun catalog(): JSONArray = stationCatalog()

    fun validate(id: String) {
        require(stations.any { it.id == id }) { "Nieznana stacja radiowa." }
    }

    fun start(id: String, recovered: Boolean = false): JSONObject = onMain {
        check(!closed) { "Odtwarzacz radia został zatrzymany." }
        val station = stations.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Nieznana stacja radiowa.")
        if (selected == station && phase in setOf("playing", "connecting", "retrying")) {
            return@onMain state()
        }
        generation++
        release()
        selected = station
        retries = 0
        error = ""
        if (!recovered) recovery.radioStarted(id)
        connect(generation)
        state()
    }

    fun preparePaused(id: String): JSONObject = onMain {
        recovery.clear()
        check(!closed)
        val station = stations.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Nieznana stacja radiowa.")
        generation++
        release()
        selected = station
        phase = "paused"
        error = ""
        retries = 0
        state()
    }

    fun pause(): JSONObject = onMain {
        recovery.clear()
        generation++
        release()
        phase = if (selected == null) "idle" else "paused"
        error = ""
        state()
    }

    fun stop(): JSONObject = onMain {
        recovery.radioStopped()
        generation++
        release()
        selected = null
        phase = "idle"
        error = ""
        state()
    }

    fun close() = onMain { closed = true; generation++; release(); selected=null; phase="idle"; metadata.close(); Unit }

    private fun release() {
        metadata.stop()
        streamTitle = ""
        val old = media
        media = null
        runCatching { old?.release() }
        val f = focus
        focus = null
        if (f != null) runCatching { audio.abandonAudioFocusRequest(f) }
    }

    private fun failed(ticket: Long, reason: String) {
        if (closed || ticket != generation || selected == null) return
        generation++ // Invalidate callbacks and timeout from this MediaPlayer.
        release()
        error = reason
        if (retries++ < 2) {
            phase = "retrying"
            val next = generation
            main.postDelayed({ if (next == generation && !closed) connect(next) }, 3000L * retries)
        } else phase = "error"
    }

    private fun connect(ticket: Long) {
        val station = selected ?: return
        if (closed || ticket != generation) return
        phase = "connecting"
        try {
            val p = MediaPlayer()
            media = p
            p.setAudioAttributes(attrs)
            p.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            p.setOnPreparedListener {
                if (ticket != generation || media !== p) return@setOnPreparedListener
                try {
                    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener({ change ->
                            if (ticket == generation && change < 0) {
                                // Never automatically resume over another audio source or a call.
                                pause()
                            }
                        }, main).build()
                    focus = request
                    if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                        generation++
                        release()
                        phase = "paused"
                        recovery.clear()
                        error = "Brak zgody systemu na odtwarzanie dźwięku."
                    } else {
                        val fadeEnabled=context.getSharedPreferences("host_config",Context.MODE_PRIVATE).getBoolean("smart_fade",true)
                        fadeGain = if(fadeEnabled) 0f else 1f
                        val initial=smartGain*fadeGain*policyGain
                        p.setVolume(initial, initial)
                        p.start()
                        recovery.radioStarted(station.id)
                        if(fadeEnabled)for (step in 1..10) {
                            main.postDelayed({
                                if (ticket == generation && media === p && phase == "playing") {
                                    fadeGain = step / 10f
                                    val gain = fadeGain * smartGain * policyGain
                                    runCatching { p.setVolume(gain, gain) }
                                }
                            }, 120L * step)
                        }
                        phase = "playing"
                        error = ""
                        metadata.start(station.url) { title ->
                            if (ticket == generation && media === p && phase == "playing") streamTitle = title
                        }
                    }
                } catch (_: Exception) { failed(ticket, "Nie można uruchomić strumienia.") }
            }
            p.setOnErrorListener { _, _, _ ->
                failed(ticket, "Przerwano połączenie ze stacją.")
                true
            }
            p.setOnCompletionListener { failed(ticket, "Stacja zakończyła transmisję.") }
            p.setDataSource(station.url)
            p.prepareAsync()
            main.postDelayed({
                if (ticket == generation && phase == "connecting") failed(ticket, "Stacja nie odpowiedziała.")
            }, 20000)
        } catch (_: Exception) {
            failed(ticket, "Nie można połączyć się ze stacją.")
        }
    }
}
