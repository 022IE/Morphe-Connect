package pl.morpheconnect.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.UUID
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

internal class PlayerHostService : Service() {
    private val player by lazy { LocalPlayer(this) }
    private val radio by lazy { RadioEngine(this) }
    private val smart by lazy { SmartVolume(this, player, radio) }
    private val smartWorker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, SynchronousQueue())
    private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var closed = false
    @Volatile private var listener: SSLServerSocket? = null
    private var multicast: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (hostStatus.active) return START_NOT_STICKY
        startForeground(1, notification())
        hostStatus = Status("Uruchamianie odtwarzacza…", active = true)
        try {
            check(pairingCapability(this) != null) { "Najpierw sparuj Companion z Morphe." }
            check(wifiNetwork() != null) { "Połącz odtwarzacz z Wi-Fi." }
            multicast = multicastLock("MorpheConnectHost")
            player.bind()
            Thread(::serve, "Morphe LAN listener").start()
            smartWorker.scheduleWithFixedDelay({
                if (!closed) synchronized(player) {
                    if (!closed) runCatching { smart.tick() }
                        .onFailure { Log.w("SmartVolume", "Measurement unavailable: " + it.javaClass.simpleName) }
                }
            }, 1, 1, TimeUnit.SECONDS)
        } catch (e: Exception) {
            fail(e.message ?: "Nie można uruchomić odtwarzacza.")
        }
        return START_NOT_STICKY
    }

    private fun serve() {
        try {
            val (tls, code) = PlayerIdentity.server(this)
            (tls.serverSocketFactory.createServerSocket(0, 8) as SSLServerSocket).use { server ->
                listener = server
                if (closed) return
                server.enabledProtocols = server.supportedProtocols.filter {
                    it == "TLSv1.2" || it == "TLSv1.3"
                }.toTypedArray()
                main.post { if (!closed) advertise(server.localPort, code) }
                while (!closed) {
                    val socket = server.accept() as SSLSocket
                    connections.add(socket)
                    try {
                        workers.execute {
                            try {
                                socket.use { if (!closed) handle(socket, code) }
                            } catch (e: SSLHandshakeException) {
                                Log.d("ConnectCompanion", "LAN TLS handshake failed", e)
                            } catch (e: Exception) {
                                Log.d("ConnectCompanion", "LAN request ended: " + e.javaClass.simpleName)
                            } finally {
                                connections.remove(socket)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        connections.remove(socket)
                        socket.close()
                    }
                }
            }
        } catch (_: Exception) {
            main.post { if (!closed) fail("Nie można otworzyć serwera odtwarzacza.") }
        }
    }

    private fun advertise(port: Int, code: PlayerCode) {
        val label = Build.MODEL.replace(Regex("[^A-Za-z0-9 ._-]"), "").take(32).trim()
            .ifEmpty { "Morphe" }
        val info = NsdServiceInfo().apply {
            serviceName = "$label [${code.playerId}]"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", code.playerId)
        }
        val callback = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                main.post {
                    if (!closed) hostStatus = Status("Odtwarzacz dostępny przez Wi-Fi.", code.toString(), true)
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post { if (!closed) fail("Rejestracja mDNS nie powiodła się ($errorCode).") }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = callback
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, callback)
        } catch (_: RuntimeException) {
            fail("Rejestracja mDNS nie powiodła się.")
        }
    }

    private fun handle(socket: SSLSocket, code: PlayerCode) {
        val wifi = wifiNetwork() ?: return
        val addresses = connectivity.getLinkProperties(wifi)?.linkAddresses ?: return
        if (addresses.none { it.address.address.contentEquals(socket.localAddress.address) }) {
            Log.d("ConnectCompanion", "LAN connection arrived outside Wi-Fi")
            return
        }
        socket.soTimeout = 4000
        socket.startHandshake()
        val envelope = DataInputStream(socket.inputStream).readJson(MAX_REQUEST)
        if (envelope.optInt("version") != 1 || !sameSecret(code.token, envelope.optString("token"))) return
        val request = envelope.getJSONObject("request")
        val response = try {
            synchronized(player) {
                when (request.optString("op")) {
                    "VOLUME_ADJUST" -> adjustVolume(request)
                    "RADIO_STATUS" -> radioResponse(radio.status())
                    "RADIO_PLAY" -> {
                        val station = request.getString("station")
                        radio.validate(station)
                        pauseNativeMusic()
                        smart.beforeRadio(station)
                        radioResponse(radio.start(station))
                    }
                    "RADIO_PAUSE" -> radioResponse(radio.pause())
                    "RADIO_STOP" -> {
                        smart.beforeMusic()
                        radioResponse(radio.stop())
                    }
                    "RADIO_RETURN_MUSIC" -> returnToMusic()
                    "PLAY_ENDPOINT" -> {
                        val raw = request.getString("endpoint")
                        require(raw.length in 1..87384) { "Nieprawidłowy rozmiar polecenia." }
                        require(raw.matches(Regex("[A-Za-z0-9+/]+={0,2}"))) { "Nieprawidłowe polecenie." }
                        if (radio.status().optBoolean("active")) smart.beforeMusic()
                        radio.stop()
                        player.call(request)
                    }
                    "HELLO", "SNAPSHOT" -> {
                        val radioState = radio.status()
                        val view = try { player.call(request) } catch (e: Exception) {
                            if (!radioState.optBoolean("active")) throw e
                            JSONObject().put("ok", true)
                        }
                        if (radioState.optBoolean("active")) view.put("ok", true)
                        view.put("radio", radioState).put("hostVolume", volumeState())
                    }
                    in playbackOps -> {
                        val op = request.getString("op")
                        if (op == "PLAY" && (!request.has("playing") || request.optBoolean("playing")) ||
                            op == "SKIP_NEXT" || op == "SKIP_PREVIOUS") {
                            if (radio.status().optBoolean("active")) smart.beforeMusic()
                            radio.stop()
                        }
                        if (op == "SEEK" && radio.status().optBoolean("active"))
                            playerError("Radio na żywo nie obsługuje przewijania.")
                        else player.call(request)
                    }
                    "PLAY_VIDEO" -> {
                        if (radio.status().optBoolean("active")) smart.beforeMusic()
                        radio.stop()
                        playVideo(request)
                    }
                    else -> playerError("Nieobsługiwana operacja.")
                }
            }
        } catch (e: IllegalArgumentException) {
            playerError(e.message ?: "Nieprawidłowe polecenie.")
        } catch (e: IllegalStateException) {
            playerError(e.message ?: "Odtwarzacz niedostępny.")
        } catch (_: Exception) {
            playerError("Morphe nie odpowiada. Sprawdź stan Jam i parowanie.")
        }
        DataOutputStream(socket.outputStream).writeJson(response, MAX_RESPONSE)
    }

    private fun radioResponse(state: JSONObject): JSONObject = JSONObject()
        .put("ok", true).put("radio", state).put("stations", radio.catalog())
        .put("hostVolume", volumeState())

    /** Stop the radio, then resume the still-current native item without replacing its queue. */
    private fun returnToMusic(): JSONObject {
        val wasRadio = radio.status().optBoolean("active")
        if (wasRadio) smart.beforeMusic()
        radio.stop()
        if (!wasRadio) return radioResponse(radio.status())
        repeat(3) {
            val snapshot = player.call(JSONObject().put("op", "SNAPSHOT"))
            if (!snapshot.optBoolean("ok")) return snapshot
            val rows = snapshot.optJSONArray("items")
            val track = if (rows == null) null else (0 until rows.length())
                .map(rows::getJSONObject).firstOrNull { it.optBoolean("current") }
            // No current item: return to music mode without choosing a random track.
            if (track == null) return radioResponse(radio.status())
            val result = player.call(JSONObject().put("op", "PLAY")
                .put("id", UUID.randomUUID().toString()).put("item", track.getString("id"))
                .put("videoId", track.getString("videoId")).put("playing", true))
            if (!result.optBoolean("ok")) {
                if (result.optString("error").contains("Host track changed", ignoreCase = true)) return@repeat
                return result
            }
            repeat(8) {
                val clock = player.call(JSONObject().put("op", "SNAPSHOT")).optJSONObject("clock")
                if (clock?.optBoolean("playing") == true) return radioResponse(radio.status())
                Thread.sleep(80)
            }
        }
        return playerError("Radio wyłączone, ale MYM nie potwierdził wznowienia muzyki.")
    }

    /** Pause the native player and wait for confirmation before opening the stream. */
    private fun pauseNativeMusic() {
        // The native queue can change between SNAPSHOT and PLAY. Only retry
        // a rejected stale-track pause against a fresh snapshot; never resume music.
        repeat(3) {
            val before = player.call(JSONObject().put("op", "SNAPSHOT"))
            check(before.optBoolean("ok")) { "Otwórz MYM na odtwarzaczu przed uruchomieniem radia." }
            val clock = before.optJSONObject("clock")
            if (clock?.has("playing") == true && !clock.optBoolean("playing")) return
            val rows = before.optJSONArray("items")
            val track = if (rows == null) null else (0 until rows.length())
                .map(rows::getJSONObject).firstOrNull { it.optBoolean("current") }
            if (track == null) {
                check(clock?.optBoolean("playing") != true) { "Nie udało się potwierdzić zatrzymania muzyki." }
                return
            }
            val result = player.call(JSONObject().put("op", "PLAY").put("id", UUID.randomUUID().toString())
                .put("item", track.getString("id")).put("videoId", track.getString("videoId"))
                .put("playing", false))
            if (!result.optBoolean("ok")) {
                val reason = result.optString("error", "Nie udało się zatrzymać muzyki.")
                if (reason.contains("Host track changed", ignoreCase = true)) return@repeat
                throw IllegalStateException(reason)
            }
            repeat(8) {
                val state = player.call(JSONObject().put("op", "SNAPSHOT")).optJSONObject("clock")
                if (state?.has("playing") == true && !state.optBoolean("playing")) return
                Thread.sleep(80)
            }
        }
        throw IllegalStateException("MYM nie potwierdził zatrzymania muzyki.")
    }

    private fun volumeState(): JSONObject {
        val audio = getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        return JSONObject().put("volume", audio.getStreamVolume(stream))
            .put("minimum", if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0)
            .put("maximum", audio.getStreamMaxVolume(stream))
    }

    private fun adjustVolume(request: JSONObject): JSONObject {
        val delta = request.get("delta")
        require(delta is Int && delta in -15..15 && delta != 0) { "Invalid volume adjustment." }
        val audio = getSystemService(AudioManager::class.java)
        if (audio.isVolumeFixed) return playerError("Player volume is fixed.")
        val stream = AudioManager.STREAM_MUSIC
        val minimum = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        val maximum = audio.getStreamMaxVolume(stream)
        val current = audio.getStreamVolume(stream)
        audio.setStreamVolume(stream, (current + delta).coerceIn(minimum, maximum), 0)
        return JSONObject().put("ok", true).put("volume", audio.getStreamVolume(stream))
            .put("minimum", minimum).put("maximum", maximum)
    }

    private fun playVideo(request: JSONObject): JSONObject {
        val videoId = request.getString("videoId")
        require(youtubeVideoId.matches(videoId)) { "Nieprawidłowy identyfikator utworu." }
        val commandId = request.getString("id")
        require(UUID.fromString(commandId).toString() == commandId) { "Nieprawidłowe polecenie." }

        val before = player.call(JSONObject().put("op", "SNAPSHOT"))
        if (!before.optBoolean("ok")) return before
        val existing = matchingTracks(before, videoId)
        val track = existing.firstOrNull { it.optBoolean("current") } ?: existing.firstOrNull()
        val itemId = if (track != null) {
            track.getString("id")
        } else {
            // Different IDs let the bridge deduplicate the separate queue and playback commands.
            val queueId = UUID.nameUUIDFromBytes("connect-add:$commandId".toByteArray()).toString()
            val added = player.call(
                JSONObject().put("op", "PLAY_NEXT").put("videoId", videoId).put("id", queueId)
            )
            if (!added.optBoolean("ok")) return added
            val inserted = matchingTracks(added, videoId).singleOrNull()
                ?: return playerError("Nie udało się wskazać dodanego utworu na Note 4.")
            inserted.getString("id")
        }
        val result = player.call(
            JSONObject().put("op", "PLAY").put("id", commandId)
                .put("videoId", videoId).put("item", itemId)
        )
        if (!result.optBoolean("ok")) return result
        return JSONObject().put("ok", true).put("videoId", videoId)
    }

    private fun matchingTracks(snapshot: JSONObject, videoId: String): List<JSONObject> {
        val rows = snapshot.getJSONArray("items")
        return (0 until rows.length()).map(rows::getJSONObject).filter { it.optString("videoId") == videoId }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("lan_player", "Odtwarzacz Wi-Fi", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PlayerHostService::class.java).setAction("STOP"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, "lan_player")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Odtwarzacz Morphe Connect")
            .setContentText("Odtwarzacz dostępny w sieci Wi-Fi")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Zatrzymaj", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun fail(reason: String) {
        hostStatus = Status(reason)
        stopSelf()
    }

    override fun onDestroy() {
        closed = true
        registration?.let { runCatching { nsd.unregisterService(it) } }
        multicast?.release()
        runCatching { listener?.close() }
        connections.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        smartWorker.shutdownNow()
        smart.releaseOnShutdown()
        radio.close()
        player.close()
        if (hostStatus.active) hostStatus = Status()
        super.onDestroy()
    }

    data class Status(val message: String = "Odtwarzacz Wi-Fi wyłączony.", val code: String? = null, val active: Boolean = false)

    companion object {
        @Volatile var hostStatus = Status()
            private set
    }
}
