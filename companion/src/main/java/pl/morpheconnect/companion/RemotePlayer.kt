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

    @Synchronized
    fun call(request: JSONObject): JSONObject = when (request.getString("op")) {
        "LAN_LIST" -> list()
        "LAN_SELECT" -> select(request)
        "LAN_LOCAL", "END" -> {
            check(prefs.edit().remove("selected").commit())
            endpoint = null
            idleView()
        }
        "VIEW" -> view()
        "LAN_SNAPSHOT" -> selectedCall(JSONObject().put("op", "SNAPSHOT"))
        "RADIO_STATUS", "RADIO_PLAY", "RADIO_PAUSE", "RADIO_STOP", "RADIO_RETURN_MUSIC" -> selectedCall(request)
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

    private fun idleView() = JSONObject().put("ok", true)
        .put("session", JSONObject().put("role", "Idle").put("paired", true))

    private fun participantSession(id: String) = JSONObject()
        .put("role", "Participant").put("paired", true).put("lan", true)
        .put("transport", "LAN")
        .put("allowGuestEdits", true).put("id", id)

    private fun view(): JSONObject {
        val id = prefs.getString("selected", null) ?: return idleView()
        val snapshot = try {
            selectedCall(JSONObject().put("op", "SNAPSHOT"), timeoutMs = 4000)
        } catch (_: Exception) {
            playerError("Odtwarzacz Wi-Fi niedostępny.")
        }
        // Elapsed realtime is device-local. Stamp the sample on the controller.
        snapshot.optJSONObject("clock")?.put("receivedAt", android.os.SystemClock.elapsedRealtime())
        return snapshot.put("session", participantSession(id))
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
        check(context.wifiNetwork() != null) { "Połącz telefon z Wi-Fi." }
        players = discovery.scan().associateBy { it.id }
        val selected = prefs.getString("selected", "") ?: ""
        val rows = JSONArray()
        for (player in players.values) {
            rows.put(
                JSONObject().put("id", player.id).put("name", player.name)
                    .put("paired", prefs.contains("code.${player.id}"))
            )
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
        check(prefs.edit().putString(code.preferenceKey(), code.toString()).putString("selected", id).commit())
        endpoint = address
        // Publish the remote role immediately, even when its queue has not initialized.
        return hello.put("session", participantSession(id))
    }

    private fun selectedCall(command: JSONObject, timeoutMs: Int = 25000): JSONObject {
        val id = checkNotNull(prefs.getString("selected", null)) { "Wybierz Note 4 w Morphe → Sterowanie Jam → Odtwarzacz Wi-Fi." }
        val code = PlayerCode.parse(checkNotNull(prefs.getString("code.$id", null)))
        val address = endpoint ?: resolve(id).also { endpoint = it }
        return try {
            exchange(address, code, command, timeoutMs)
        } catch (_: IOException) {
            endpoint = null
            playerError("Brak odpowiedzi od odtwarzacza. Odśwież jego stan.")
        }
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
