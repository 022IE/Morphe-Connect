package pl.morpheconnect.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A controller-only MediaSession, never a local audio player. */
internal class RemoteMediaService : Service() {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val remote by lazy { RemotePlayer.shared(this) }
    private lateinit var session: MediaSession
    private var provider: VolumeProvider? = null
    private var providerKey = ""
    private var confirmedVolume = 0
    private var volumeSending = false
    private data class VolumeChange(val key:String, val receiver:String, val minimum:Int, val value:Int)
    private var queuedVolume: VolumeChange? = null
    private var selected = ""
    private var signature = ""
    private val artWorker=Executors.newSingleThreadExecutor()
    private var artKey=""
    private var cover:android.graphics.Bitmap?=null
    private var notificationRefresh:(()->Unit)?=null
    private val commandPending = AtomicBoolean()
    private var closed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (DeviceRole.isHost) { stopSelf(); return }
        running = true
        session = MediaSession(this,"Morphe Connect Remote")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setSessionActivity(openPlayer())
        session.setCallback(object: MediaSession.Callback() {
            override fun onPlay() = transport("PLAY")
            override fun onPause() = transport("PAUSE")
            override fun onSkipToNext() = transport("SKIP_NEXT")
            override fun onSkipToPrevious() = transport("SKIP_PREVIOUS")
            override fun onSeekTo(pos: Long) = transport("SEEK",pos)
        },main)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("remote_media","Zdalne odtwarzanie Morphe",NotificationManager.IMPORTANCE_LOW))
        startForeground(23, notification("MCC","Otwórz sterowanie odtwarzaczem",false,false,""))
        worker.scheduleWithFixedDelay({
            if (!worker.isShutdown) runCatching { remote.call(JSONObject().put("op","VIEW")) }
                .onSuccess { state -> main.post { if (!closed) render(state) } }
        },0,1000,TimeUnit.MILLISECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (DeviceRole.isHost) { stopSelf(startId); return START_NOT_STICKY }
        val action = intent?.action ?: ""
        if (action in setOf("PLAY","PAUSE","SKIP_NEXT","SKIP_PREVIOUS"))
            transport(action, receiver=intent?.getStringExtra("player") ?: "")
        return START_NOT_STICKY
    }

    private fun transport(action: String,position: Long=0L, receiver: String=selected) {
        if (receiver.isBlank() || closed) return
        send(JSONObject().put("op","SYSTEM_TRANSPORT").put("action",action)
            .put("position",position).put("player",receiver))
    }

    private fun send(request: JSONObject) {
        if (!commandPending.compareAndSet(false,true)) return
        try {
            worker.execute {
                try { remote.call(request) } catch (_: Exception) {} finally { commandPending.set(false) }
            }
        } catch (_: Exception) { commandPending.set(false) }
    }

    private fun enqueueVolume(key:String, receiver:String, min:Int, limit:Int, value:Int) {
        if (closed || providerKey != key || selected != receiver) return
        val target = value.coerceIn(0,limit-min)
        provider?.setCurrentVolume(target)
        queuedVolume = VolumeChange(key,receiver,min,target+min)
        drainVolume()
    }

    private fun drainVolume() {
        if (closed || volumeSending) return
        val change = queuedVolume ?: return
        queuedVolume = null
        if (providerKey != change.key || selected != change.receiver) return
        volumeSending = true
        worker.execute {
            val response = runCatching { remote.call(JSONObject().put("op","VOLUME_SET")
                .put("player",change.receiver).put("volume",change.value)) }.getOrNull()
            main.post {
                volumeSending = false
                if (closed) return@post
                if (providerKey == change.key) {
                    if (response?.optBoolean("ok") == true) confirmedVolume = response.optInt("volume",change.value)-change.minimum
                    if (queuedVolume == null) provider?.setCurrentVolume(confirmedVolume.coerceIn(0,provider?.maxVolume ?: 0))
                }
                drainVolume()
            }
        }
    }

    private fun render(state: JSONObject) {
        val role = state.optJSONObject("session")
        if (role?.optString("role") != "Participant") {
            if (getSharedPreferences("lan_client",MODE_PRIVATE).getString("selected",null)==null) {
                selected=""; provider=null; providerKey=""; queuedVolume=null
                session.isActive=false
                if (signature!="local") {
                    signature="local"; artKey=""; cover=null; notificationRefresh=null
                    getSystemService(NotificationManager::class.java).notify(23,
                        notification("MCC","Otwórz sterowanie odtwarzaczem",false,false,""))
                }
            }
            return
        }
        selected = role.optString("id")
        val connected = state.optBoolean("ok") && state.optString("connection")=="connected"
        val radio = state.optJSONObject("radio")
        val isRadio = radio?.optBoolean("active")==true
        val clock = state.optJSONObject("clock")
        val rows = state.optJSONArray("items")
        val row = if (rows == null) null else (0 until rows.length()).map(rows::getJSONObject).firstOrNull { it.optBoolean("current") }
        val playing = connected && (if (isRadio) radio?.optBoolean("playing")==true else clock?.optBoolean("playing")==true)
        val ready = connected && (isRadio || (row != null && clock?.has("playing")==true))
        val nativeActions = clock?.optLong("actions",0L) ?: 0L
        val skipNext = ready && !isRadio && (nativeActions and PlaybackState.ACTION_SKIP_TO_NEXT)!=0L
        val skipPrev = ready && !isRadio && (nativeActions and PlaybackState.ACTION_SKIP_TO_PREVIOUS)!=0L
        val canSeek = ready && !isRadio && (nativeActions and PlaybackState.ACTION_SEEK_TO)!=0L
        val title = if (!connected) "Odtwarzacz niedostępny" else if(isRadio)
            radio?.optString("streamTitle")?.ifBlank { radio?.optString("name") ?: "Radio" } ?: "Radio"
            else row?.optString("title") ?: "Odtwarzacz Wi-Fi"
        val artist = if (isRadio) radio?.optString("name") ?: "" else row?.optString("artist") ?: ""
        val device = state.optString("deviceName","Odtwarzacz Wi-Fi")
        var actions = 0L
        if (ready) actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
        if(skipNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if(skipPrev) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if(canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        val position = if(isRadio) -1L else clock?.optLong("position",-1L) ?: -1L
        val updateTime = clock?.optLong("receivedAt",SystemClock.elapsedRealtime()) ?: SystemClock.elapsedRealtime()
        val playback = if (!connected) PlaybackState.STATE_ERROR else if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val builder = PlaybackState.Builder().setActions(actions)
            .setState(playback,position,if (playing && !isRadio) 1f else 0f,updateTime)
        if (!connected) builder.setErrorMessage("Odtwarzacz Wi-Fi niedostępny")
        session.setPlaybackState(builder.build())
        val volume = state.optJSONObject("hostVolume")
        if (volume != null) {
            val min = volume.optInt("minimum")
            val max = volume.optInt("maximum",15)
            val limit = volume.optInt("limit",max)
            if (limit >= min && max > min) {
                val current = (volume.optInt("volume")-min).coerceIn(0,limit-min)
                val receiver = selected
                val key = receiver+":"+min+":"+max+":"+limit
                if (providerKey != key || provider==null) {
                    providerKey=key; queuedVolume=null; confirmedVolume=current
                    provider=object: VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE,max-min,current) {
                        override fun onSetVolumeTo(value: Int) {
                            main.post { enqueueVolume(key,receiver,min,limit,value) }
                        }
                        override fun onAdjustVolume(direction: Int) {
                            if (direction in listOf(AudioManager.ADJUST_RAISE,AudioManager.ADJUST_LOWER))
                                main.post {
                                    if (providerKey==key) enqueueVolume(key,receiver,min,limit,currentVolume+direction)
                                }
                        }
                    }
                    session.setPlaybackToRemote(provider!!)
                } else if (!volumeSending && queuedVolume==null) {
                    confirmedVolume=current
                    provider?.setCurrentVolume(current)
                }
            }
        }
        session.isActive = connected && provider != null
        val key=if(connected && !isRadio) row?.optString("videoId").orEmpty() else ""
        if(key!=artKey) {
            artKey=key; cover=null
            if(key.matches(Regex("[A-Za-z0-9_-]{11}"))) artWorker.execute {
                val bmp=runCatching {
                    val c=java.net.URL("https://i.ytimg.com/vi/"+key+"/mqdefault.jpg").openConnection() as java.net.HttpURLConnection
                    try { c.connectTimeout=4000;c.readTimeout=4000;c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) } } finally { c.disconnect() }
                }.getOrNull()
                main.post { if(!closed && artKey==key && bmp!=null){cover=bmp;notificationRefresh?.invoke()} }
            }
        }
        val sig = listOf(title,artist,device,playing,ready,skipNext,skipPrev,selected,connected,clock?.optLong("duration",0L),key).joinToString("|")
        if (sig == signature) return
        signature=sig
        notificationRefresh = {
            val metadata=MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE,title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST,artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM,device)
                .putLong(MediaMetadata.METADATA_KEY_DURATION,if(isRadio) -1L else clock?.optLong("duration",0L) ?: 0L)
            cover?.let { metadata.putBitmap(MediaMetadata.METADATA_KEY_ART,it).putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART,it) }
            session.setMetadata(metadata.build())
            getSystemService(NotificationManager::class.java).notify(23,notification(title,artist.ifBlank { device },playing,ready,selected,skipPrev,skipNext))
        }
        notificationRefresh?.invoke()
    }

    private fun openPlayer(): PendingIntent {
        val open = Intent(this,DashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(this,24,open,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun command(action: String, receiver: String, code: Int): PendingIntent =
        PendingIntent.getService(this,code,Intent(this,RemoteMediaService::class.java).setAction(action)
            .putExtra("player",receiver),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun notification(title:String,subtitle:String,playing:Boolean,ready:Boolean,receiver:String,
                             previous:Boolean=false,next:Boolean=false): Notification {
        val builder = Notification.Builder(this,"remote_media")
            .setSmallIcon(R.drawable.ic_mcc_wave).setContentTitle(if(receiver.isBlank()) title else "MCC • $title").setContentText(subtitle)
            .setColor(0xfff6b04c.toInt()).setVisibility(Notification.VISIBILITY_PUBLIC).setCategory(Notification.CATEGORY_SERVICE).setShowWhen(false)
            .setContentIntent(openPlayer()).setOnlyAlertOnce(true).setOngoing(true)
        cover?.let { builder.setLargeIcon(it) }
        if(previous) { builder.addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous,"Poprzedni",command("SKIP_PREVIOUS",receiver,31)).build()) }
        if(ready) { builder.addAction(Notification.Action.Builder(if(playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if(playing) "Pauza" else "Odtwórz",command(if(playing) "PAUSE" else "PLAY",receiver,32)).build()) }
        if(next) { builder.addAction(Notification.Action.Builder(android.R.drawable.ic_media_next,"Następny",command("SKIP_NEXT",receiver,33)).build()) }
        // A regular ongoing notification stays in the MIUI notification shade.
        // The separate MediaSession remains active for hardware volume and transport.
        return builder.build()
    }

    override fun onDestroy() {
        closed=true
        running=false
        worker.shutdownNow()
        artWorker.shutdownNow()
        notificationRefresh=null
        if (::session.isInitialized) {
            session.isActive=false
            session.release()
        }
        super.onDestroy()
    }

    companion object {
        @Volatile var running=false
            private set
        private var attemptedAt=-30000L
        @Synchronized fun reconcile(context: Context, state: JSONObject? = null) {
            val intent=Intent(context,RemoteMediaService::class.java)
            if (DeviceRole.isHost) { context.stopService(intent); return }
            if(running || SystemClock.elapsedRealtime()-attemptedAt<15000L) return
            // A direct dashboard launch always posts MCC. Background MYM requests must not
            // create a persistent local shortcut unless a remote receiver is selected.
            if (state!=null && context.getSharedPreferences("lan_client",MODE_PRIVATE).getString("selected",null).isNullOrBlank()) return
            attemptedAt=SystemClock.elapsedRealtime()
            runCatching { context.startForegroundService(intent) }
        }
    }
}
