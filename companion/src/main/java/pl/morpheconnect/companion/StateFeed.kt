package pl.morpheconnect.companion

import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Latest-only state publisher. A slow client never accumulates a queue of events. */
internal class StateFeed {
    data class Sample(val revision: Long, val state: String, val sampledAt: Long)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var sample: Sample? = null
    private var signature = ""
    private var revision = 0L
    private var closed = false

    fun publish(value: JSONObject) = lock.withLock {
        if (closed) return@withLock
        val stable = JSONObject(value.toString())
        stable.optJSONObject("clock")?.apply {
            remove("position"); remove("sampledAt"); remove("sequence"); remove("receivedAt")
        }
        stable.optJSONObject("hostVolume")?.remove("sampledAt")
        // Keep the newest clock sample even when the queue/state did not change.
        val next = stable.toString()
        val oldClock = sample?.let { JSONObject(it.state).optJSONObject("clock") }
        val newClock = value.optJSONObject("clock")
        val seek = if (oldClock != null && newClock != null &&
            oldClock.has("position") && newClock.has("position")) {
            val elapsed = (newClock.optLong("sampledAt")-oldClock.optLong("sampledAt")).coerceAtLeast(0)
            val predicted = oldClock.optLong("position") +
                if (oldClock.optBoolean("playing")) (elapsed * oldClock.optDouble("speed",1.0)).toLong() else 0L
            kotlin.math.abs(newClock.optLong("position") - predicted) > 2500
        } else false
        if (next != signature || sample == null || seek) {
            signature = next
            revision++
            changed.signalAll()
        }
        sample = Sample(revision, value.toString(), android.os.SystemClock.elapsedRealtime())
    }

    fun await(after: Long): Sample? = lock.withLock {
        var remaining = TimeUnit.SECONDS.toNanos(5)
        while (!closed && (sample == null || sample!!.revision == after) && remaining > 0)
            remaining = changed.awaitNanos(remaining)
        if (closed) null else sample
    }

    fun close() = lock.withLock { closed = true; changed.signalAll() }
}
