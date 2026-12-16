package pl.morpheconnect.companion

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class ShareTrackActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        val videoId = if (intent.action == Intent.ACTION_SEND) sharedText?.let(::videoIdFromShare) else null
        if (videoId == null) {
            finishWithMessage("Udostępnij link do konkretnego utworu z Morphe lub YouTube Music.")
            return
        }

        setContentView(TextView(this).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            text = "Przesyłanie utworu na Note 4…"
            textSize = 18f
        })
        worker.execute {
            val message = try {
                val response = RemotePlayer(applicationContext).playVideo(videoId)
                if (response.optBoolean("ok")) "Note 4 odtwarza wybrany utwór."
                else response.optString("error", "Note 4 nie przyjął utworu.")
            } catch (e: IllegalStateException) {
                e.message ?: "Note 4 jest niedostępny."
            } catch (_: Exception) {
                "Nie udało się wysłać utworu. Sprawdź połączenie z Note 4."
            }
            runOnUiThread { if (!isDestroyed && !isFinishing) finishWithMessage(message) }
        }
    }

    private fun finishWithMessage(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}

private val sharedLink = Regex("""https?://[^\s<>"]+""")

internal fun videoIdFromShare(text: CharSequence): String? =
    sharedLink.findAll(text.take(8192)).mapNotNull { match ->
        val uri = Uri.parse(match.value.trimEnd('.', ',', ')', ']', '>'))
        val segments = uri.pathSegments
        val candidate = when (uri.host?.lowercase()) {
            "youtu.be" -> segments.singleOrNull()
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> when {
                uri.path == "/watch" -> uri.getQueryParameter("v")
                segments.size == 2 && segments.first() in setOf("shorts", "live") -> segments[1]
                else -> null
            }
            else -> null
        }
        candidate?.takeIf(youtubeVideoId::matches)
    }.firstOrNull()
