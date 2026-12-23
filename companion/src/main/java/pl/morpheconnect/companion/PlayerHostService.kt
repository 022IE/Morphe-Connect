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
    private val workers = ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, SynchronousQueue())
    private val subscribers = java.util.concurrent.Semaphore(3)
    private val feed = StateFeed()
    private val feedWorker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private val listenerCount = java.util.concurrent.atomic.AtomicInteger()
    private val eventWatchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private val volumeLimit by lazy { VolumeLimit(this) }
    private val sleep by lazy { SleepPolicy(this) }
    private val recovery by lazy { PlaybackRecovery(this) }
    private var recoveryChecked=false
    private val serviceStartedAt=android.os.SystemClock.elapsedRealtime()
    private var policyGain=1f
    private var nativeFadeSupported=false
    private var lastRecoveryAttempt=-60000L
    private val config by lazy { getSharedPreferences("host_config",MODE_PRIVATE) }
    private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var closed = false
    @Volatile private var listener: SSLServerSocket? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var highPerfWifi: WifiManager.WifiLock? = null
    @Volatile private var initialized = false
    private var sharingRequested = false
    private var amplifierPower: AmplifierPower? = null
    private var serving = false
    private var advertisedNetwork: android.net.Network? = null
    private var serverCode: PlayerCode? = null
    private var serverPort = 0
    private var advertisedName = ""
    private val sourcePrefs by lazy { getSharedPreferences("last_source", MODE_PRIVATE) }
    private var lastSavedAt = 0L
    private val shareTick = object : Runnable {
        override fun run() {
            if (closed || !sharingRequested) return
            reconcileSharing()
            main.postDelayed(this, 5000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (DeviceRole.isHost) instance = this
    }

    // Keep the receiver responsive even when the Wi-Fi chipset would otherwise
    // enter power save. Hold the lock only while this device is a LAN host.
    @Suppress("DEPRECATION")
    private fun acquireHighPerfWifi() {
        if (highPerfWifi?.isHeld == true) return
        try {
            val lock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MCC:LANHost")
            lock.setReferenceCounted(false)
            lock.acquire()
            highPerfWifi = lock
            Log.i("ConnectCompanion", "LAN host high-performance Wi-Fi lock acquired")
        } catch (e: Exception) {
            Log.w("ConnectCompanion", "Could not acquire LAN host Wi-Fi lock: " + e.javaClass.simpleName)
        }
    }

    private fun releaseHighPerfWifi() {
        highPerfWifi?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        highPerfWifi = null
    }

    private fun reconcileSharing() {
        if (closed || !sharingRequested) return
        val network = wifiNetwork()
        val label = deviceName(this)
        if (network != advertisedNetwork || label != advertisedName) {
            advertisedName = label
            registration?.let { runCatching { nsd.unregisterService(it) } }
            registration = null
            multicast?.let { runCatching { it.release() } }
            multicast = null
            advertisedNetwork = network
        }
        if (network == null) {
            releaseHighPerfWifi()
            hostStatus = Status("Oczekiwanie na Wi-Fi…", active = true)
            return
        }
        acquireHighPerfWifi()
        try {
            if (multicast == null) multicast = multicastLock("MorpheConnectHost")
            if (!serving) {
                serving = true
                Thread(::serve, "Morphe LAN listener").start()
            } else if (serverCode != null && registration == null) {
                advertise(serverPort, serverCode!!)
            }
        } catch (_: Exception) {
            hostStatus = Status("Nie można udostępnić odtwarzacza. Ponawianie…", active = true)
        }
    }

    private fun initialize() {
        if (initialized) return
        check(pairingCapability(this) != null) { "Najpierw sparuj MCC z MYM." }
        player.bind()
        initialized = true
        feedWorker.scheduleWithFixedDelay({
            if (!closed && listenerCount.get() > 0) runCatching {
                synchronized(player) { feed.publish(snapshot()) }
            }
        }, 0, 750, TimeUnit.MILLISECONDS)
        main.post(limitTick)
        smartWorker.scheduleWithFixedDelay({
            if (!closed) synchronized(player) {
                if (!closed) runCatching {
                    policyTick()
                    smart.tick(policyGain < 0.999f)
                    diagnosticText = smart.diagnostics().put("sleep",sleep.state())
                        .put("fadeEnabled",fadeEnabled()).put("nativeFadeSupported",nativeFadeSupported)
                        .put("recoveryEnabled",recovery.enabled()).toString()
                    rememberMusic()
                }.onFailure { Log.w("SmartVolume", "Measurement unavailable: " + it.javaClass.simpleName) }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun fadeEnabled()=config.getBoolean("smart_fade",true)
    private fun timerGain():Float { val left=sleep.remaining(); return if(left>=0 && sleep.fading())PlaybackTiming.fade(left,30000L) else 1f }

    // Independent attenuation layer: does not change system volume or SmartVolume gain.
    private fun fadeTo(value:Float, refresh:Boolean=false) {
        val next=value.coerceIn(0f,1f)
        if (!refresh && kotlin.math.abs(next-policyGain)<0.001f) return
        policyGain=next
        radio.setPolicyGain(next)
        val native=runCatching { player.call(JSONObject().put("op","SMART_VOLUME_NATIVE")
            .put("fade",next.toDouble())) }.getOrNull()
        nativeFadeSupported=native?.optBoolean("fadeSupported")==true
    }

    private fun ramp(to:Float) {
        if (!fadeEnabled()) return
        val from=policyGain
        if (!radio.status().optBoolean("active") && !nativeFadeSupported) {
            fadeTo(from,true)
            if (!nativeFadeSupported) return
        }
        for (i in 1..8) {
            if (closed) break
            fadeTo(from+(to-from)*i/8f)
            if(i<8)Thread.sleep(100)
        }
    }

    private fun sleepCommand(request:JSONObject):JSONObject {
        when(request.getString("op")) {
            "SLEEP_SET" -> { sleep.arm(request.getInt("minutes"),request.optBoolean("fade",true)); fadeTo(1f,true) }
            "SLEEP_CANCEL" -> { sleep.clear(); fadeTo(1f,true) }
            "SLEEP_STATUS" -> Unit
            else -> return playerError("Nieznana operacja timera.")
        }
        return JSONObject().put("ok",true).put("sleep",sleep.state())
    }

    private fun policyTick() {
        val left=sleep.remaining()
        val r=radio.status()
        if(left==0L) {
            // Clear resume intent BEFORE stopping; retain expiration until confirmed.
            recovery.clear()
            recoveryChecked=true
            if(r.optBoolean("active")) {
                radio.pause()
                sleep.clear()
                fadeTo(1f,true)
            } else {
                val m=musicState()
                if(!m.optBoolean("ok") || !m.optBoolean("ready"))return
                if(m.optBoolean("active")) {
                    if(sleep.fading())fadeTo(0f,true)
                    pauseNativeMusic()
                }
                val stopped=musicState()
                if(stopped.optBoolean("ready") && !stopped.optBoolean("active")) {
                    sleep.clear()
                    fadeTo(1f,true)
                }
            }
            return
        }
        val gain=if(left>=0 && sleep.fading())PlaybackTiming.fade(left,30000L) else 1f
        fadeTo(gain,gain<1f || !recoveryChecked)
        if(!recoveryChecked) {
            // Never resume on a controller. Restoring radio must not replace active music.
            if(!recovery.local() || !recovery.enabled()) { recoveryChecked=true; recovery.clear() }
            else {
                val m=musicState()
                if(!m.optBoolean("ok"))return
                val nativeReady=m.optBoolean("ready")
                if(!nativeReady && android.os.SystemClock.elapsedRealtime()-serviceStartedAt<15000L)return
                if(!nativeReady && getSystemService(AudioManager::class.java).isMusicActive)return
                recoveryChecked=true
                val station=recovery.takeRadio()
                if(station!=null && !r.optBoolean("active") && !m.optBoolean("active")) {
                    radio.validate(station)
                    smart.beforeRadio(station)
                    radio.start(station,true)
                    return
                }
            }
        }
        if(!r.optBoolean("active") && recovery.enabled() && recovery.local()) {
            val m=musicState()
            if(m.optBoolean("ok") && m.optBoolean("ready")) {
                val now=android.os.SystemClock.elapsedRealtime()
                if(now-lastRecoveryAttempt>=60000L && recovery.takeMusicError(m)) {
                    lastRecoveryAttempt=now
                    player.call(JSONObject().put("op","LOCAL_MUSIC_TRANSPORT")
                        .put("playing",true).put("videoId",m.optString("videoId")))
                } else recovery.music(m)
            }
        }
    }

    private fun rememberMusic() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSavedAt < 15000 || radio.status().optBoolean("active")) return
        lastSavedAt = now
        val state = runCatching { musicState() }.getOrNull() ?: return
        if (!state.optBoolean("ok") || !state.optBoolean("hasTrack")) return
        if (state.optBoolean("playing")) sourcePrefs.edit().putString("source", "music")
            .putString("video", state.optString("videoId"))
            .putLong("position", state.optLong("position")).apply()
    }

    private fun remembered(): JSONObject = JSONObject()
        .put("source", sourcePrefs.getString("source", "music"))
        .put("station", sourcePrefs.getString("station", ""))
        .put("videoId", sourcePrefs.getString("video", ""))
        .put("position", sourcePrefs.getLong("position", 0L))

    private fun musicState(): JSONObject = player.call(JSONObject().put("op", "LOCAL_MUSIC_STATE"))

    private fun radioCommand(request: JSONObject): JSONObject = when (request.getString("op")) {
        "RADIO_STATUS" -> radioResponse(radio.status())
        "RADIO_PLAY" -> {
            val station = request.getString("station")
            radio.validate(station)
            if (sleep.remaining()==0L) sleep.clear()
            recoveryChecked=true
            if (radio.status().optBoolean("playing") || musicState().optBoolean("playing")) ramp(0f)
            try { pauseNativeMusic() } finally { fadeTo(timerGain(),true) }
            smart.beforeRadio(station)
            sourcePrefs.edit().putString("source", "radio").putString("station", station).apply()
            radioResponse(radio.start(station))
        }
        "RADIO_PAUSE" -> { recovery.clear(); try { ramp(0f); radioResponse(radio.pause()) } finally { fadeTo(timerGain(),true) } }
        "RADIO_STOP" -> {
            if (radio.status().optBoolean("active")) { ramp(0f); smart.beforeMusic() }
            try { radioResponse(radio.stop()) } finally { fadeTo(timerGain(),true) }
        }
        "RADIO_RETURN_MUSIC" -> returnToMusic()
        else -> playerError("Nieobsługiwana operacja.")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!DeviceRole.isHost) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == "STOP") {
            recovery.clear()
            sleep.clear()
            getSharedPreferences("host_config", MODE_PRIVATE).edit().putBoolean("share_requested", false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        if(intent==null && !config.getBoolean("share_requested",false) && sleep.remaining()<0 && (!recovery.enabled() || !recovery.hasRadio())) {
            stopSelf(); return START_NOT_STICKY
        }
        startForeground(1, notification())
        try {
            initialize()
            if ((intent?.action != "LOCAL_RADIO" && (intent!=null || config.getBoolean("share_requested",false))) && !sharingRequested) {
                sharingRequested = true
                getSharedPreferences("host_config", MODE_PRIVATE).edit().putBoolean("share_requested", true).apply()
                hostStatus = Status("Uruchamianie odtwarzacza…", active = true)
                main.post(shareTick)
                // Optional, host-only automation. Failures must never interrupt the LAN player.
                runCatching {
                    val automation = AmplifierPower(applicationContext)
                    amplifierPower = automation
                    automation.start()
                }.onFailure {
                    runCatching { amplifierPower?.close() }
                    amplifierPower = null
                    Log.w("ConnectCompanion", "Could not start Tuya amplifier automation")
                }
            }
        } catch (e: Exception) {
            fail(e.message ?: "Nie można uruchomić odtwarzacza.")
        }
        // A timer may be armed after onStartCommand; preserve the service on process loss.
        return START_STICKY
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
                main.post {
                    if (!closed) {
                        serverPort = server.localPort
                        serverCode = code
                        reconcileSharing()
                    }
                }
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
            main.post {
                if (!closed) {
                    hostStatus = Status("Błąd serwera Wi-Fi. Ponawianie…", active = true)
                    registration?.let { runCatching { nsd.unregisterService(it) } }
                    registration = null
                    serverCode = null
                    listener = null
                    serving = false
                }
            }
        }
    }

    private fun advertise(port: Int, code: PlayerCode) {
        val label = deviceName(this)
        val info = NsdServiceInfo().apply {
            serviceName = "$label [${code.playerId}]"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("id", code.playerId)
        }
        val callback = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                main.post {
                    if (!closed && registration === this) hostStatus = Status("Odtwarzacz dostępny przez Wi-Fi.", code.toString(), true)
                }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                main.post {
                    if (!closed && registration === this) {
                        registration = null
                        hostStatus = Status("Błąd mDNS ($errorCode). Ponawianie…", active = true)
                    }
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = callback
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, callback)
        } catch (_: RuntimeException) {
            registration = null
            hostStatus = Status("Błąd mDNS. Ponawianie…", active = true)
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
        if (request.optString("op") == "SUBSCRIBE_V2") {
            if (!subscribers.tryAcquire()) {
                DataOutputStream(socket.outputStream).writeJson(playerError("Too many subscriptions"), MAX_RESPONSE)
                return
            }
            listenerCount.incrementAndGet()
            try { sendEvents(socket) } finally {
                listenerCount.decrementAndGet()
                subscribers.release()
            }
            return
        }
        if (request.optString("op") == "HEARTBEAT") {
            DataOutputStream(socket.outputStream).writeJson(JSONObject().put("ok", true).put("heartbeat", true), MAX_RESPONSE)
            return
        }
        val response = try {
            synchronized(player) {
                when (request.optString("op")) {
                    "SLEEP_SET", "SLEEP_CANCEL", "SLEEP_STATUS" -> sleepCommand(request)
                    "VOLUME_ADJUST" -> adjustVolume(request)
                    "RADIO_STATUS", "RADIO_PLAY", "RADIO_PAUSE", "RADIO_STOP", "RADIO_RETURN_MUSIC" -> radioCommand(request)
                    "PLAY_ENDPOINT" -> {
                        val raw = request.getString("endpoint")
                        require(raw.length in 1..87384) { "Nieprawidłowy rozmiar polecenia." }
                        require(raw.matches(Regex("[A-Za-z0-9+/]+={0,2}"))) { "Nieprawidłowe polecenie." }
                        recoveryChecked=true
                        if(sleep.remaining()==0L)sleep.clear()
                        if (radio.status().optBoolean("active")) { ramp(0f); smart.beforeMusic() }
                        radio.stop()
                        if(fadeEnabled())fadeTo(0f,true)
                        try { val result=player.call(request); if(result.optBoolean("ok"))ramp(timerGain()); result } finally { fadeTo(timerGain(),true) }
                    }
                    "HELLO", "SNAPSHOT" -> snapshot(request)
                    "TRANSFER_STATE", "TRANSFER_PREPARE", "TRANSFER_PAUSE", "TRANSFER_RESUME" -> transferCommand(request)
                    "VOLUME_SET" -> setVolume(request.getInt("volume"))
                    in playbackOps -> {
                        val op = request.getString("op")
                        if (radio.status().optBoolean("active") && op in setOf("SEEK","SKIP_NEXT","SKIP_PREVIOUS","ADD","PLAY_NEXT","REMOVE","MOVE"))
                            return@synchronized playerError("Ta funkcja jest niedostępna podczas radia na żywo.")
                        if (op == "PLAY" && (!request.has("playing") || request.optBoolean("playing")) ||
                            op == "SKIP_NEXT" || op == "SKIP_PREVIOUS") {
                            if (radio.status().optBoolean("active")) smart.beforeMusic()
                            radio.stop()
                        }
                        if (op == "SEEK" && radio.status().optBoolean("active"))
                            playerError("Radio na żywo nie obsługuje przewijania.")
                        else if(op=="PLAY") {
                            val playing=!request.has("playing") || request.optBoolean("playing")
                            recoveryChecked=true
                            if(playing && sleep.remaining()==0L)sleep.clear()
                            if(!playing)recovery.clear()
                            if(fadeEnabled() && playing)fadeTo(0f,true) else if(!playing)ramp(0f)
                            try {
                                val result=player.call(request)
                                if(playing && result.optBoolean("ok"))ramp(timerGain())
                                result
                            } finally { fadeTo(timerGain(),true) }
                        } else player.call(request)
                    }
                    "PLAY_VIDEO" -> {
                        recoveryChecked=true
                        if(sleep.remaining()==0L)sleep.clear()
                        if (radio.status().optBoolean("active")) { ramp(0f); smart.beforeMusic() }
                        radio.stop()
                        if(fadeEnabled())fadeTo(0f,true)
                        try { val result=playVideo(request); if(result.optBoolean("ok"))ramp(timerGain()); result }
                        finally { fadeTo(timerGain(),true) }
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
        if (listenerCount.get() > 0 && request.optString("op") !in setOf("HELLO", "SNAPSHOT", "RADIO_STATUS")) {
            runCatching { feedWorker.execute {
                if (!closed && listenerCount.get() > 0) runCatching {
                    synchronized(player) { feed.publish(snapshot()) }
                }
            } }
        }
    }

    private fun transferCommand(request: JSONObject): JSONObject {
        val op = request.getString("op")
        if (op == "TRANSFER_STATE") return snapshot()
        val plan = request.getJSONObject("plan")
        val radioSource = plan.getString("source") == "radio"
        require(radioSource || plan.getString("source") == "music")
        val initial = snapshot()
        if (op == "TRANSFER_PREPARE") {
            if (radioSource) {
                val station = plan.getString("station")
                radio.validate(station)
                pauseNativeMusic()
                smart.beforeRadio(station)
                radio.preparePaused(station)
                sourcePrefs.edit().putString("source","radio").putString("station",station).apply()
            } else {
                check(TransferPlan.matches(plan,initial)) { "Kolejki są różne. Transfer nie zmieni kolejki docelowej." }
                pauseNativeMusic()
                val position = plan.getLong("position")
                val clock = checkNotNull(initial.optJSONObject("clock"))
                val seek = player.call(JSONObject().put("op","SEEK").put("id",UUID.randomUUID().toString())
                    .put("videoId",plan.getString("videoId")).put("position",position.coerceIn(0,clock.getLong("duration")-1)))
                check(seek.optBoolean("ok")) { "Nie potwierdzono przewinięcia." }
            }
        } else {
            check(TransferPlan.matches(plan,initial)) { "Źródło lub kolejka zmieniły się podczas transferu." }
            when(op) {
                "TRANSFER_PAUSE" -> { recovery.clear(); if (radioSource) radio.pause() else pauseNativeMusic() }
                "TRANSFER_RESUME" -> {
                    if (plan.getBoolean("playing")) {
                        if (radioSource) radio.start(plan.getString("station"))
                        else {
                            val result = player.call(JSONObject().put("op","LOCAL_MUSIC_TRANSPORT")
                                .put("playing",true).put("videoId",plan.getString("videoId")))
                            check(result.optBoolean("ok")) { "Nie potwierdzono wznowienia." }
                        }
                    }
                }
                else -> return playerError("Nieobsługiwany transfer.")
            }
        }
        repeat(50) {
            val actual = snapshot()
            val matches = TransferPlan.matches(plan,actual)
            val playing = if (radioSource) actual.optJSONObject("radio")?.optBoolean("playing")==true
                else actual.optJSONObject("clock")?.optBoolean("playing")==true
            val targetPlaying = op == "TRANSFER_RESUME" && plan.getBoolean("playing")
            val positionOk = radioSource || op != "TRANSFER_PREPARE" ||
                kotlin.math.abs((actual.optJSONObject("clock")?.optLong("position") ?: -10000L)-plan.optLong("position")) <= 1500L
            if (matches && positionOk && (if (targetPlaying) playing else TransferPlan.paused(actual,plan)))
                return actual.put("transferConfirmed",true)
            Thread.sleep(100)
        }
        return playerError("Nie potwierdzono transferu. Nie ponawiaj automatycznie.")
    }

    private fun snapshot(request: JSONObject = JSONObject().put("op", "SNAPSHOT")): JSONObject {
        val radioState = radio.status()
        val view = runCatching { player.call(request) }.getOrElse {
            JSONObject().put("ok", false).put("error", "Kolejka muzyki nie jest jeszcze dostępna.")
        }
        val musicReady = view.optBoolean("ok")
        if (!musicReady) { view.put("musicError", view.optString("error")); view.remove("error") }
        return view.put("ok", true).put("musicReady", musicReady)
            .put("radio", radioState).put("hostVolume", volumeState())
            .put("smartVolume", smart.diagnostics()).put("remembered", remembered())
            .put("eventProtocol", 2).put("deviceName", deviceName(this))
            .put("sleep",sleep.state()).put("fadeEnabled",fadeEnabled()).put("recoveryEnabled",recovery.enabled())
            .put("capabilities",JSONObject().put("seek",musicReady && !radioState.optBoolean("active"))
                .put("queue",musicReady && !radioState.optBoolean("active"))
                .put("volume",!getSystemService(AudioManager::class.java).isVolumeFixed))
    }

    private fun sendEvents(socket: SSLSocket) {
        val output = DataOutputStream(socket.outputStream)
        val input = DataInputStream(socket.inputStream)
        // Each event requires an acknowledgement. Missing ACK closes the channel;
        // a slow controller cannot occupy an unbounded queue or block other clients.
        socket.soTimeout = 8000
        output.writeJson(JSONObject().put("ok", true).put("eventProtocol", 2), MAX_RESPONSE)
        var last = -1L
        while (!closed) {
            val sample = feed.await(last) ?: return
            val age = android.os.SystemClock.elapsedRealtime() - sample.sampledAt
            val frame = JSONObject().put("revision", sample.revision).put("sampleAgeMs",age)
            if (sample.revision != last) {
                frame.put("type", "state").put("state", JSONObject(sample.state))
            } else {
                frame.put("type", "heartbeat")
                if (age < 3000) JSONObject(sample.state).optJSONObject("clock")?.let { frame.put("clock", it) }
            }
            val deadline = eventWatchdog.schedule({ runCatching { socket.close() } },10,TimeUnit.SECONDS)
            try {
                output.writeJson(frame, MAX_RESPONSE)
                val ack = input.readJson(MAX_REQUEST)
                if (ack.optLong("ack", -2L) != sample.revision) return
            } finally { deadline.cancel(false) }
            last = sample.revision
        }
    }

    private fun radioResponse(state: JSONObject): JSONObject = JSONObject()
        .put("ok", true).put("radio", state).put("stations", radio.catalog()).put("sleep",sleep.state())
        .put("hostVolume", volumeState()).put("smartVolume", smart.diagnostics()).put("remembered", remembered())

    /** Stop the radio, then resume the still-current native item without replacing its queue. */
    private fun returnToMusic(): JSONObject {
        val wasRadio = radio.status().optBoolean("active")
        if (wasRadio) { ramp(0f); smart.beforeMusic() }
        recoveryChecked=true
        if(sleep.remaining()==0L)sleep.clear()
        radio.stop()
        sourcePrefs.edit().putString("source", "music").apply()
        try {
            if (!wasRadio) return radioResponse(radio.status())
            val state = musicState()
            if (!state.optBoolean("ok")) return state
            if (!state.optBoolean("hasTrack")) return radioResponse(radio.status())
            if(fadeEnabled())fadeTo(0f,true)
            val result = player.call(JSONObject().put("op", "LOCAL_MUSIC_TRANSPORT")
                .put("playing", true).put("videoId", state.optString("videoId")))
            if (!result.optBoolean("ok")) return result
            ramp(timerGain())
            return radioResponse(radio.status())
        } finally { fadeTo(timerGain(),true) }
    }

    /** Pause music only if it is actually playing/buffering. An empty queue is valid. */
    private fun pauseNativeMusic() {
        repeat(3) {
            val before = musicState()
            check(before.optBoolean("ok")) { "Zaktualizuj MYM i sprawdź parowanie MCC." }
            if (!before.optBoolean("active")) return
            val result = player.call(JSONObject().put("op", "LOCAL_MUSIC_TRANSPORT")
                .put("playing", false).put("videoId", before.optString("videoId")))
            if (!result.optBoolean("ok")) return@repeat
            repeat(10) {
                val state = musicState()
                if (state.optBoolean("ok") && !state.optBoolean("active")) return
                Thread.sleep(100)
            }
        }
        throw IllegalStateException("MYM nie potwierdził zatrzymania muzyki.")
    }

    private val limitTick = object : Runnable {
        override fun run() {
            if (closed) return
            runCatching { volumeLimit.enforce() }
            main.postDelayed(this, 500)
        }
    }

    private fun volumeState(): JSONObject {
        val audio = getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        return JSONObject().put("volume", audio.getStreamVolume(stream))
            .put("sampledAt", android.os.SystemClock.elapsedRealtime())
            .put("minimum", if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0)
            .put("maximum", audio.getStreamMaxVolume(stream))
            .put("limit", volumeLimit.maximum()).put("limitPercent", volumeLimit.percent())
    }

    private fun adjustVolume(request: JSONObject): JSONObject {
        val delta = request.get("delta")
        require(delta is Int && delta in -15..15 && delta != 0) { "Invalid volume adjustment." }
        val audio = getSystemService(AudioManager::class.java)
        return setVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC) + delta)
    }

    private fun setVolume(value: Int): JSONObject {
        val audio = getSystemService(AudioManager::class.java)
        if (audio.isVolumeFixed) return playerError("Player volume is fixed.")
        val stream = AudioManager.STREAM_MUSIC
        val minimum = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
        audio.setStreamVolume(stream, value.coerceIn(minimum, volumeLimit.maximum()), 0)
        smart.manualVolumeChanged(audio.getStreamVolume(stream))
        return volumeState().put("ok", true)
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
            .setContentText("Odtwarzanie lokalne lub Wi-Fi")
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
        if (instance === this) instance = null
        main.removeCallbacks(shareTick)
        runCatching { amplifierPower?.close() }
        amplifierPower = null
        main.removeCallbacks(limitTick)
        releaseHighPerfWifi()
        feed.close()
        feedWorker.shutdownNow()
        eventWatchdog.shutdownNow()
        registration?.let { runCatching { nsd.unregisterService(it) } }
        multicast?.let { runCatching { it.release() } }
        runCatching { listener?.close() }
        connections.forEach { runCatching { it.close() } }
        workers.shutdownNow()
        smartWorker.shutdownNow()
        if (DeviceRole.isHost) {
            smart.releaseOnShutdown()
            radio.close()
            player.close()
        }
        if (hostStatus.active) hostStatus = Status()
        super.onDestroy()
    }

    data class Status(val message: String = "Odtwarzacz Wi-Fi wyłączony.", val code: String? = null, val active: Boolean = false)

    companion object {
        @Volatile private var instance: PlayerHostService? = null
        @Volatile private var diagnosticText = "—"
        fun localDiagnostics(): String = diagnosticText
        // A controller does not need a local receiver after selecting a remote player.
        // Never stop an actual shared receiver, active local radio or local sleep timer.
        fun releaseIdleControllerReceiver() {
            val host = instance ?: return
            host.main.post {
                if (instance !== host || host.closed || !host.initialized) return@post
                if (host.sharingRequested || host.config.getBoolean("share_requested", false)) return@post
                if (host.getSharedPreferences("lan_client", MODE_PRIVATE).getString("selected", null).isNullOrBlank()) return@post
                if (host.sleep.remaining() >= 0L || host.radio.status().optBoolean("active")) return@post
                host.stopSelf()
            }
        }

        fun localCommand(context: android.content.Context, request: JSONObject): JSONObject {
            if (!DeviceRole.isHost) return playerError("Pilot Wi-Fi nie może uruchomić lokalnego odtwarzacza.")
            val op = request.getString("op")
            var service = instance
            if (service == null && op != "RADIO_PLAY" && op != "SLEEP_SET" && !op.startsWith("TRANSFER_")) {
                if(op=="SLEEP_CANCEL")SleepPolicy(context).clear()
                if(op.startsWith("SLEEP_"))return JSONObject().put("ok",true).put("sleep",SleepPolicy(context).state())
                if(op=="RADIO_STOP" || op=="RADIO_PAUSE")PlaybackRecovery.disarm(context)
                val prefs = context.getSharedPreferences("last_source", MODE_PRIVATE)
                return JSONObject().put("ok", true)
                    .put("radio", JSONObject().put("active", false).put("phase", "idle"))
                    .put("stations", RadioEngine.stationCatalog()).put("sleep",SleepPolicy(context).state())
                    .put("remembered", JSONObject().put("source", prefs.getString("source", "music"))
                        .put("station", prefs.getString("station", "")))
            }
            if (service == null) {
                context.startForegroundService(Intent(context, PlayerHostService::class.java).setAction("LOCAL_RADIO"))
                val deadline = android.os.SystemClock.elapsedRealtime() + 4500
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    service = instance
                    if (service?.initialized == true) break
                    Thread.sleep(50)
                }
            }
            val host = checkNotNull(service) { "Nie udało się uruchomić lokalnego radia." }
            check(host.initialized && !host.closed) { "Odtwarzacz lokalny nie jest jeszcze gotowy." }
            return synchronized(host.player) { when { op.startsWith("TRANSFER_") -> host.transferCommand(request); op.startsWith("SLEEP_") -> host.sleepCommand(request); else -> host.radioCommand(request) } }
        }

        @Volatile var hostStatus = Status()
            private set
    }
}
