package pl.morpheconnect.companion

import android.content.Context
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket
import org.json.JSONObject

/** One authenticated subscription per selected host. No commands are replayed. */
internal class EventClient(private val context: Context) {
    @Volatile private var generation = 0L
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var running = false
    @Volatile private var state: String? = null
    @Volatile private var received = 0L
    @Volatile private var heartbeat = 0L
    @Volatile private var latency = -1L
    @Volatile private var retryAt = 0L

    @Synchronized fun stop() {
        generation++
        running = false
        state = null
        received = 0L
        heartbeat = 0L
        retryAt = 0L
        runCatching { socket?.close() }
        socket = null
    }

    fun cached(): JSONObject? {
        val raw = state ?: return null
        if (!running || SystemClock.elapsedRealtime() - heartbeat > 12000L) return null
        return JSONObject(raw).apply {
            optJSONObject("clock")?.put("receivedAt", received)
            put("eventProtocol",2).put("heartbeatAgeMs",SystemClock.elapsedRealtime()-heartbeat)
            put("eventLatencyMs",latency)
        }
    }

    @Synchronized fun start(target: NsdServiceInfo, code: PlayerCode) {
        if (running || SystemClock.elapsedRealtime() < retryAt) return
        val ticket = ++generation
        running = true
        state = null
        Thread({
            var transport: java.net.Socket? = null
            try {
                val wifi = checkNotNull(context.wifiNetwork())
                val host = checkNotNull(target.host)
                val raw = wifi.socketFactory.createSocket()
                transport = raw
                raw.connect(InetSocketAddress(host,target.port),2500)
                val tls = PlayerIdentity.client(code.pin)
                val secure = tls.socketFactory.createSocket(raw,host.hostAddress,target.port,true) as SSLSocket
                synchronized(this) {
                    if (ticket != generation) { secure.close(); return@Thread }
                    socket = secure
                }
                secure.use {
                    it.soTimeout = 8000
                    it.enabledProtocols = it.supportedProtocols.filter { p -> p == "TLSv1.2" || p == "TLSv1.3" }.toTypedArray()
                    val started = SystemClock.elapsedRealtime()
                    it.startHandshake()
                    val output = DataOutputStream(it.outputStream)
                    val input = DataInputStream(it.inputStream)
                    output.writeJson(JSONObject().put("version",1).put("token",code.token)
                        .put("request",JSONObject().put("op","SUBSCRIBE_V2")),MAX_REQUEST)
                    val hello = input.readJson(MAX_RESPONSE)
                    check(hello.optBoolean("ok") && hello.optInt("eventProtocol")==2)
                    latency = SystemClock.elapsedRealtime()-started
                    it.soTimeout = 15000
                    var revision = -1L
                    var last: JSONObject? = null
                    while (ticket == generation) {
                        val frame = input.readJson(MAX_RESPONSE)
                        val next = frame.getLong("revision")
                        val kind = frame.getString("type")
                        check(next >= revision)
                        check(frame.optLong("sampleAgeMs",0) < 15000L) { "Host state stale" }
                        if (kind == "state" && next > revision) {
                            last = frame.getJSONObject("state")
                            revision = next
                        } else if (kind == "heartbeat" && next == revision && last != null) {
                            frame.optJSONObject("clock")?.let { clock -> last!!.put("clock",clock) }
                        } else throw IllegalStateException("Invalid event revision")
                        synchronized(this) {
                            if (ticket != generation) return@Thread
                            received = SystemClock.elapsedRealtime()
                            heartbeat = received
                            state = last!!.toString()
                        }
                        output.writeJson(JSONObject().put("ack",revision),MAX_REQUEST)
                    }
                }
            } catch (_: Exception) {
                // Older hosts or an interrupted stream: fall back to ordinary snapshots.
            } finally {
                runCatching { transport?.close() }
                synchronized(this) {
                    if (ticket == generation) {
                        socket = null
                        running = false
                        state = null
                        retryAt = SystemClock.elapsedRealtime()+10000L
                    }
                }
            }
        },"MCC state subscription").start()
    }
}
