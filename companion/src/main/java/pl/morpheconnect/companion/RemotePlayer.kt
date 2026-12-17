package pl.morpheconnect.companion

import android.content.Context
import android.net.nsd.NsdServiceInfo
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.util.UUID
import javax.net.ssl.SSLSocket
import org.json.JSONArray
import org.json.JSONObject

private val Context.playerPreferences
    get() = getSharedPreferences("lan_client", Context.MODE_PRIVATE)

private fun PlayerCode.preferenceKey() = "code.$playerId"

internal fun Context.savePlayerCode(code: PlayerCode) {
    check(playerPreferences.edit().putString(code.preferenceKey(), code.toString()).commit())
}

internal class RemotePlayer(private val context: Context) {
    private val prefs = context.playerPreferences
    private val discovery = PlayerDiscovery(context)
    private var players = emptyMap<String, PlayerDiscovery.Player>()
    private var endpoint: NsdServiceInfo? = null
    private val events = EventClient(context)
    private var forceView = false
    private var retryAt = 0L
    private var failures = 0
    private val diagnostics = context.getSharedPreferences("connection_state", Context.MODE_PRIVATE)

    private fun connection(state: String, latency: Long = -1L, error: String = "") {
        diagnostics.edit().putString("state", state).putLong("latency", latency)
            .putString("error", error.take(200)).apply()
    }

    private fun localRadio(request: JSONObject): JSONObject =
        PlayerHostService.localCommand(context, request)

    private fun resetConnection() { events.stop(); endpoint = null; failures = 0; retryAt = 0L }
    fun close() { events.stop() }


    @Synchronized
    fun call(request: JSONObject): JSONObject = when (request.getString("op")) {
        "LAN_LIST" -> list()
        "LAN_SELECT" -> select(request)
        "LAN_LOCAL", "END" -> {
            check(prefs.edit().remove("selected").commit())
            resetConnection()
            connection("local")
            idleView()
        }
        "VIEW" -> view()
        "VOLUME_SET" -> if (prefs.getString("selected", null) == null) localVolume(request.getInt("volume")) else {
            require(request.optString("player") == prefs.getString("selected", null)) { "Player selection changed." }
            selectedCall(request, timeoutMs = 4000)
        }
        "LAN_SNAPSHOT" -> selectedCall(JSONObject().put("op", "SNAPSHOT"))
        "RADIO_STATUS", "RADIO_PLAY", "RADIO_PAUSE", "RADIO_STOP", "RADIO_RETURN_MUSIC" -> {
            if (prefs.getString("selected", null) == null) localRadio(request)
            else selectedCall(request)
        }
        "VOLUME_ADJUST" -> {
            require(request.getString("player") == prefs.getString("selected", null)) { "Player selection changed." }
            selectedCall(request, timeoutMs = 4000)
        }
        "LAN_CONTROL" -> {
            val command = request.getJSONObject("command")
            require(command.getString("op") in playbackOps) { "Nieobsługiwane sterowanie." }
            selectedCall(command)
        }
        in playbackOps -> selectedCall(request)
        else -> playerError("Nieobsługiwana operacja.")
    }

    private fun localVolume(value: Int? = null): JSONObject {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val stream = android.media.AudioManager.STREAM_MUSIC
        val min = if (android.os.Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        val max = audio.getStreamMaxVolume(stream)
        val policy = VolumeLimit(context)
        if (value != null && !audio.isVolumeFixed) audio.setStreamVolume(stream,value.coerceIn(min,policy.maximum()),0)
        return JSONObject().put("ok",true).put("volume",audio.getStreamVolume(stream))
            .put("minimum",min).put("maximum",max).put("limit",policy.maximum()).put("limitPercent",policy.percent())
    }

    private fun idleView(): JSONObject {
        val state = runCatching { localRadio(JSONObject().put("op", "RADIO_STATUS")) }
            .getOrElse { JSONObject().put("ok", true) }
        return state.put("session", JSONObject().put("role", "Idle").put("paired", true))
            .put("connection", "local").put("hostVolume",localVolume()).put("deviceName",deviceName(context))
    }

    private fun participantSession(id: String) = JSONObject()
        .put("role", "Participant").put("paired", true).put("lan", true)
        .put("transport", "LAN")
        .put("allowGuestEdits", true).put("id", id)

    private fun view(): JSONObject {
        val id = prefs.getString("selected", null) ?: return idleView()
        val cached = if (forceView) null else events.cached()
        forceView = false
        val snapshot = if (cached != null) {
            connection("connected",cached.optLong("eventLatencyMs",-1))
            updateDiagnostics(cached)
            cached
        } else selectedCall(JSONObject().put("op", "SNAPSHOT"), timeoutMs = 4000, polling = true).apply {
            optJSONObject("clock")?.put("receivedAt", android.os.SystemClock.elapsedRealtime())
        }
        val state = diagnostics.getString("state", "connecting")
        return snapshot.put("session", participantSession(id)).put("connection", state)
            .put("latencyMs", diagnostics.getLong("latency", -1L))
    }

    fun playVideo(videoId: String): JSONObject {
        require(youtubeVideoId.matches(videoId)) { "Nieprawidłowy identyfikator utworu." }
        return selectedCall(
            JSONObject().put("op", "PLAY_VIDEO").put("videoId", videoId)
                .put("id", UUID.randomUUID().toString()),
            timeoutMs = 60000
        )
    }

    private fun list(): JSONObject {
        players = if (context.wifiNetwork() != null)
            runCatching { discovery.scan().associateBy { it.id } }.getOrElse { emptyMap() }
        else emptyMap()
        val selected = prefs.getString("selected", "") ?: ""
        val rows = JSONArray()
        for (player in players.values) {
            rows.put(
                JSONObject().put("id", player.id).put("name", player.name)
                    .put("paired", prefs.contains("code.${player.id}"))
            )
        }
        if (selected.isNotEmpty() && !players.containsKey(selected)) {
            rows.put(JSONObject().put("id", selected)
                .put("name",prefs.getString("last_name.$selected","Odtwarzacz Wi-Fi"))
                .put("paired",true).put("unavailable",true))
        }
        return JSONObject().put("ok", true).put("players", rows).put("selected", selected)
    }

    private fun select(request: JSONObject): JSONObject {
        val id = request.getString("player")
        val provided = request.optString("code")
        val code = PlayerCode.parse(provided.ifBlank {
            checkNotNull(prefs.getString("code.$id", null)) { "Wpisz kod z Companiona odtwarzacza." }
        })
        require(id == code.playerId) { "Kod należy do innego odtwarzacza." }
        val address = resolve(id, usePreviousScan = true)
        val hello = exchange(address, code, JSONObject().put("op", "HELLO"))
        if (!hello.optBoolean("ok")) return hello
        // A successful explicit switch must not leave the controller's local radio playing.
        val stopped = localRadio(JSONObject().put("op", "RADIO_STOP"))
        check(stopped.optBoolean("ok")) { "Nie udało się zatrzymać lokalnego radia." }
        events.stop()
        check(prefs.edit().putString(code.preferenceKey(), code.toString()).putString("selected", id).commit())
        failures = 0
        retryAt = 0L
        connection("connected")
        prefs.edit().putString("last_name.$id",hello.optString("deviceName",players[id]?.name ?: "Odtwarzacz Wi-Fi")).apply()
        endpoint = address
        if (hello.optInt("eventProtocol") == 2) events.start(address,code)
        // Publish the remote role immediately, even when its queue has not initialized.
        return hello.put("session", participantSession(id)).put("connection", "connected")
    }

    private fun selectedCall(command: JSONObject, timeoutMs: Int = 25000, polling: Boolean = false): JSONObject {
        val id = checkNotNull(prefs.getString("selected", null)) { "Wybierz odtwarzacz Wi-Fi w MYM." }
        val now = android.os.SystemClock.elapsedRealtime()
        if (polling && now < retryAt) return playerError("Ponowne łączenie z odtwarzaczem…")
        return try {
            val code = PlayerCode.parse(checkNotNull(prefs.getString("code.$id", null)))
            if (endpoint == null) connection("connecting")
            val address = endpoint ?: resolve(id).also { endpoint = it }
            val started = android.os.SystemClock.elapsedRealtime()
            val response = exchange(address, code, command, timeoutMs)
            failures = 0
            retryAt = 0L
            connection("connected", android.os.SystemClock.elapsedRealtime() - started)
            response.put("connection", "connected")
            updateDiagnostics(response)
            if (response.optBoolean("ok") && command.optString("op") !in setOf("SNAPSHOT","HELLO","RADIO_STATUS")) forceView = true
            if (response.optInt("eventProtocol")==2) events.start(address, code)
            response
        } catch (error: Exception) {
            events.stop()
            endpoint = null
            failures = (failures + 1).coerceAtMost(5)
            retryAt = android.os.SystemClock.elapsedRealtime() + minOf(15000L, 1000L shl failures)
            connection("disconnected", error = error.javaClass.simpleName)
            // Never replay mutations: the host may already have executed the command.
            playerError("Odtwarzacz niedostępny. Sterowanie pozostaje zdalne.")
                .put("connection", "disconnected")
        }
    }

    private fun updateDiagnostics(response: JSONObject) {
            response.optJSONObject("radio")?.let {
                diagnostics.edit().putString("source", if (it.optBoolean("active")) it.optString("name") else "Muzyka")
                    .putString("phase", it.optString("phase")).apply()
            }
            response.optJSONObject("smartVolume")?.let {
                diagnostics.edit().putString("smart", it.toString()).apply()
            }
        diagnostics.edit().putLong("heartbeatAge",response.optLong("heartbeatAgeMs",-1))
            .putString("protocol",if (response.optInt("eventProtocol")==2) "events v2" else "snapshot").apply()
    }

    private fun resolve(id: String, usePreviousScan: Boolean = false): NsdServiceInfo {
        check(context.wifiNetwork() != null) { "Połącz telefon z Wi-Fi." }
        val candidate = (if (usePreviousScan) players[id] else null)
            ?: discovery.scan(id).firstOrNull { it.id == id }
        return discovery.resolve(checkNotNull(candidate) { "Odtwarzacz jest niedostępny w Wi-Fi." })
    }

    @Suppress("DEPRECATION")
    private fun exchange(
        target: NsdServiceInfo,
        code: PlayerCode,
        request: JSONObject,
        timeoutMs: Int = 25000
    ): JSONObject {
        val wifi = checkNotNull(context.wifiNetwork()) { "Połącz telefon z Wi-Fi." }
        val host = checkNotNull(target.host) { "Odtwarzacz nie ma adresu sieciowego." }
        val tls = PlayerIdentity.client(code.pin)
        wifi.socketFactory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(host, target.port), 2500)
            (tls.socketFactory.createSocket(socket, host.hostAddress, target.port, true) as SSLSocket).use { secure ->
                secure.soTimeout = 4000
                secure.enabledProtocols = secure.supportedProtocols.filter {
                    it == "TLSv1.2" || it == "TLSv1.3"
                }.toTypedArray()
                secure.startHandshake()
                secure.soTimeout = timeoutMs
                DataOutputStream(secure.outputStream).writeJson(
                    JSONObject().put("version", 1).put("token", code.token).put("request", request), MAX_REQUEST
                )
                return DataInputStream(secure.inputStream).readJson(MAX_RESPONSE)
            }
        }
    }
}
