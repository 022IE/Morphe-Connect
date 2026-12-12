package pl.morpheconnect.diagnostics
import android.app.Activity
import android.os.Bundle
import android.content.ComponentName
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.widget.TextView
import android.widget.ScrollView
import android.util.Log

class MainActivity : Activity() {
    private lateinit var output: TextView
    private var browser: MediaBrowser? = null
    private var controller: MediaController? = null
    private fun report(s: String) { Log.i("MorpheDiag", s); output.append(s + "\n") }
    private fun artwork(item: MediaBrowser.MediaItem) {
        val d = item.description
        val bitmap = d.iconBitmap
        report("ART title=${d.title} subtitle=${d.subtitle} bitmap=${bitmap?.width}x${bitmap?.height} uriScheme=${d.iconUri?.scheme} uriHost=${d.iconUri?.host} uriPresent=${d.iconUri != null}")
    }
    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { report("STATE: ${state?.state} actions=${state?.actions}") }
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) { report("Metadata keys: ${metadata?.keySet()}") }
        override fun onSessionDestroyed() { report("Session destroyed") }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this)
        setContentView(ScrollView(this).apply { addView(output) })
        report("Passive probe: no transport commands")
        val component = ComponentName("app.morphe.android.apps.youtube.music", "com.google.android.apps.youtube.music.mediabrowser.MusicBrowserService")
        browser = MediaBrowser(this, component, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                try {
                    val b = browser ?: return
                    report("CONNECTED root=${b.root}")
                    val c = MediaController(this@MainActivity, b.sessionToken)
                    controller = c
                    c.registerCallback(callback)
                    report("State=${c.playbackState?.state} actions=${c.playbackState?.actions}")
                    report("Metadata keys=${c.metadata?.keySet()}")
                    report("Queue size=${c.queue?.size}")
                    report("Artwork present=${c.metadata?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART) != null}")
                    b.subscribe(b.root, object : MediaBrowser.SubscriptionCallback() {
                        override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                            report("Children count=${children.size}")
                            children.take(30).forEach { item ->
                                report("Item id=${item.mediaId} browsable=${item.isBrowsable} playable=${item.isPlayable}")
                                val folderId = item.mediaId
                                if (item.isBrowsable && folderId != null) b.subscribe(folderId, object : MediaBrowser.SubscriptionCallback() {
                                    override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                                        report("Folder $parentId count=${children.size}")
                                        children.take(50).forEach { child ->
                                            artwork(child)
                                            val id = child.mediaId
                                            if (child.isBrowsable && id != null && id.startsWith("morphe-aa-library://collection/")) b.subscribe(id, object : MediaBrowser.SubscriptionCallback() {
                                                override fun onChildrenLoaded(parentId: String, children: MutableList<MediaBrowser.MediaItem>) {
                                                    report("Collection $parentId count=${children.size}")
                                                    children.take(20).forEach { entry -> artwork(entry) }
                                                }
                                                override fun onError(parentId: String) { report("Collection error: $parentId") }
                                            })
                                        }
                                    }
                                    override fun onError(parentId: String) { report("Folder error: $parentId") }
                                })
                            }
                        }
                        override fun onError(parentId: String) { report("Children error: $parentId") }
                    })
                } catch (e: Exception) { report("Probe error: $e") }
            }
            override fun onConnectionFailed() { report("CONNECTION FAILED") }
            override fun onConnectionSuspended() { report("CONNECTION SUSPENDED") }
        }, null)
        try { browser?.connect() } catch (e: Exception) { report("Connect error: $e") }
    }
    override fun onDestroy() { controller?.unregisterCallback(callback); browser?.disconnect(); super.onDestroy() }
}
