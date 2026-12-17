package pl.morpheconnect.companion

import android.os.Handler
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/** Best-effort ICY metadata. Never records audio; discards a bounded amount of stream data.
 * Runs on the host only; station changes invalidate late callbacks. */
internal class IcyMetadata(private val main: Handler) {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicLong()
    private var job: Future<*>? = null
    fun start(url: String, onTitle: (String) -> Unit) {
        stop()
        val ticket = generation.get()
        job = worker.scheduleWithFixedDelay({
            if (ticket != generation.get()) return@scheduleWithFixedDelay
            var connection: HttpURLConnection? = null
            try {
                connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 6500
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Icy-MetaData", "1")
                val interval = connection.getHeaderField("icy-metaint")?.toIntOrNull() ?: 0
                if (interval !in 1..262144) {
                    main.post { if (ticket == generation.get()) stop() }
                    return@scheduleWithFixedDelay
                }
                java.io.DataInputStream(connection.inputStream).use { input ->
                    val scratch = ByteArray(minOf(interval, 8192))
                    repeat(2) {
                        var remaining = interval
                        while (remaining > 0) {
                            if (ticket != generation.get() || Thread.currentThread().isInterrupted) return@scheduleWithFixedDelay
                            val count = input.read(scratch, 0, minOf(remaining, scratch.size))
                            if (count < 0) return@scheduleWithFixedDelay
                            remaining -= count
                        }
                        val length = input.readUnsignedByte() * 16
                        if (length > 0) {
                            val bytes = ByteArray(length)
                            input.readFully(bytes)
                            val text = bytes.toString(Charsets.UTF_8).trimEnd('\u0000')
                            val title = Regex("StreamTitle='(.*?)';").find(text)?.groupValues?.get(1)
                                ?.trim()?.take(240)
                            if (!title.isNullOrBlank()) {
                                main.post { if (ticket == generation.get()) onTitle(title) }
                                return@scheduleWithFixedDelay
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Metadata is optional; audio playback must never be affected.
            } finally { connection?.disconnect() }
        }, 0, 30, TimeUnit.SECONDS)
    }
    fun stop() { generation.incrementAndGet(); job?.cancel(true); job = null }
    fun close() { stop(); worker.shutdownNow() }
}
