package pl.morpheconnect.companion

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

internal data class TuyaAmplifierConfig(
    val region: String, val accessId: String, val secret: String,
    val deviceId: String, val switchCode: String
) {
    val endpoint: String get() = ENDPOINTS.getValue(region)

    fun validate() {
        require(region in ENDPOINTS) { "Wybierz region projektu Tuya." }
        require(accessId.matches(ID) && deviceId.matches(ID)) { "Sprawdź Access ID i Device ID." }
        require(secret.length in 1..256 && secret.none { it.isWhitespace() }) { "Sprawdź Access Secret." }
        require(switchCode.matches(Regex("[A-Za-z0-9_]{1,64}"))) { "Sprawdź kod przełącznika." }
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val ENDPOINTS = linkedMapOf(
            "Europa Środkowa" to "https://openapi.tuyaeu.com",
            "Europa Zachodnia" to "https://openapi-weaz.tuyaeu.com",
            "USA Zachód" to "https://openapi.tuyaus.com",
            "USA Wschód" to "https://openapi-ueaz.tuyaus.com",
            "Chiny" to "https://openapi.tuyacn.com",
            "Indie" to "https://openapi.tuyain.com",
            "Singapur" to "https://openapi-sg.iotbing.com"
        )
    }
}

/** Credentials stay on the configured phone, encrypted with its Android Keystore. */
internal object TuyaAmplifierSettings {
    private const val ALIAS = "mcc_tuya_amplifier_v1"
    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences("tuya_amplifier", Context.MODE_PRIVATE)

    @Synchronized private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    fun read(context: Context): TuyaAmplifierConfig? {
        val value = prefs(context).getString("configuration", null) ?: return null
        val parts = value.split(':', limit = 2)
        require(parts.size == 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        val json = JSONObject(String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8))
        return TuyaAmplifierConfig(json.getString("region"), json.getString("accessId"),
            json.getString("secret"), json.getString("deviceId"), json.getString("switchCode")).also { it.validate() }
    }

    fun save(context: Context, config: TuyaAmplifierConfig, enabled: Boolean) {
        config.validate()
        val json = JSONObject().put("region", config.region).put("accessId", config.accessId)
            .put("secret", config.secret).put("deviceId", config.deviceId).put("switchCode", config.switchCode)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val value = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        check(prefs(context).edit().putString("configuration", value).putBoolean("enabled", enabled).commit())
    }

    fun disable(context: Context) {
        prefs(context).edit().putBoolean("enabled", false).apply()
    }
}

internal class TuyaApiException(val code: Int) : Exception("Tuya API: $code")

/** Official Tuya Cloud API; no APK, account password or third-party endpoint needed. */
internal class TuyaAmplifierClient(private val config: TuyaAmplifierConfig) {
    private var accessToken = ""
    private var tokenUntil = 0L
    private val devicePath = "/v1.0/iot-03/devices/${config.deviceId}"

    fun readPower(): Boolean {
        val rows = business("GET", "$devicePath/status").getJSONArray("result")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val value = row.opt("value")
            if (row.optString("code") == config.switchCode && value is Boolean) return value
        }
        throw IllegalStateException("Tuya switch not found")
    }

    // Only send a command if needed, and confirm using the device's reported state.
    fun ensurePower(on: Boolean, stillNeeded: () -> Boolean): Boolean {
        if (!stillNeeded()) return false
        if (readPower() == on) return true
        if (!stillNeeded()) return false
        val body = JSONObject().put("commands", JSONArray().put(
            JSONObject().put("code", config.switchCode).put("value", on))).toString()
        val result = business("POST", "$devicePath/commands", body, stillNeeded)
        if (!result.optBoolean("result")) return false
        return stillNeeded() && readPower() == on
    }

    private fun token(): String {
        if (accessToken.isNotEmpty() && SystemClock.elapsedRealtime() < tokenUntil) return accessToken
        val result = request("GET", "/v1.0/token?grant_type=1", "", "").getJSONObject("result")
        accessToken = result.getString("access_token")
        val expires = result.getLong("expire_time").coerceIn(1L, 86400L)
        tokenUntil = SystemClock.elapsedRealtime() + (expires - 60L).coerceAtLeast(0L) * 1000L
        return accessToken
    }

    private fun business(method: String, path: String, body: String = "",
                         allowed: () -> Boolean = { true }): JSONObject {
        repeat(2) { attempt ->
            val t = token()
            if (!allowed()) throw IllegalStateException("Obsolete power request")
            try {
                return request(method, path, body, t)
            } catch (e: TuyaApiException) {
                if (attempt != 0 || e.code !in 1010..1012) throw e
                accessToken = ""
                tokenUntil = 0L
            }
        }
        error("Tuya token unavailable")
    }

    private fun request(method: String, path: String, body: String, token: String): JSONObject {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val timestamp = System.currentTimeMillis().toString()
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val hash = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val toSign = "$method\n$hash\n\n$path"
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(config.secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val signature = hex(mac.doFinal((config.accessId + token + timestamp + nonce + toSign)
            .toByteArray(Charsets.UTF_8))).uppercase(Locale.ROOT)
        val conn = URL(config.endpoint + path).openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("client_id", config.accessId)
            conn.setRequestProperty("t", timestamp)
            conn.setRequestProperty("nonce", nonce)
            conn.setRequestProperty("sign_method", "HMAC-SHA256")
            conn.setRequestProperty("sign", signature)
            if (token.isNotEmpty()) conn.setRequestProperty("access_token", token)
            if (method == "POST") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val http = conn.responseCode
            if (http !in 200..299) throw TuyaApiException(http)
            val result = conn.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
            if (!result.optBoolean("success")) throw TuyaApiException(result.optInt("code", -1))
            return result
        } finally {
            conn.disconnect()
        }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") {
        String.format(Locale.ROOT, "%02x", it.toInt() and 0xff)
    }
}

/** Runs only on the sharing host. Uses Android playback state, never the microphone. */
internal class AmplifierPower(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val prefs = TuyaAmplifierSettings.prefs(context)
    private val worker = Executors.newSingleThreadExecutor()
    private var settings: TuyaAmplifierConfig? = null
    private var client: TuyaAmplifierClient? = null
    private var registered = false
    private var wake: PowerManager.WakeLock? = null
    private var silenceSince: Long? = null
    private var confirmed: Boolean? = null
    private var inFlight = false
    private var retryAt = 0L
    private var failure = ""
    private var closed = false
    private var started = false
    private data class Plan(val client: TuyaAmplifierClient, val on: Boolean)
    @Volatile private var plan: Plan? = null

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            sample()
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (closed || client == null) return
            sample()
            main.postDelayed(this, 1000L)
        }
    }
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.post { if (!closed) reload() }
    }

    fun start() {
        if (started || closed) return
        started = true
        prefs.registerOnSharedPreferenceChangeListener(changes)
        reload()
    }

    private fun reload() {
        val next = try {
            if (prefs.getBoolean("enabled", false))
                checkNotNull(TuyaAmplifierSettings.read(context)) else null
        } catch (_: Exception) {
            detach()
            status = "Tuya: błąd konfiguracji. Otwórz ustawienia."
            return
        }
        if (next == settings) {
            if (next == null) status = "Tuya: automatyka wyłączona."
            return
        }
        detach()
        if (next == null) {
            status = "Tuya: automatyka wyłączona."
            return
        }
        try {
            settings = next
            client = TuyaAmplifierClient(next)
            audio.registerAudioPlaybackCallback(callback, main)
            registered = true
            // Keep the 15-minute timeout running even when the display is off.
            wake = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MCC:TuyaAmplifier").apply {
                    setReferenceCounted(false)
                }
            main.post(tick)
        } catch (_: Exception) {
            detach()
            status = "Tuya: nie można uruchomić automatyki."
        }
    }

    private fun detach() {
        plan = null
        client = null
        settings = null
        silenceSince = null
        confirmed = null
        retryAt = 0L
        failure = ""
        main.removeCallbacks(tick)
        if (registered) runCatching { audio.unregisterAudioPlaybackCallback(callback) }
        registered = false
        wake?.let { runCatching { if (it.isHeld) it.release() } }
        wake = null
    }

    private fun setTarget(on: Boolean) {
        val api = client ?: return
        if (plan?.on == on) return
        plan = Plan(api, on)
        confirmed = null
        retryAt = 0L
        failure = ""
    }

    private fun sample() {
        if (closed || client == null) return
        val now = SystemClock.elapsedRealtime()
        val active = runCatching { audio.isMusicActive }.getOrNull()
        if (active == null) {
            // Unknown playback state must never count as uninterrupted silence.
            silenceSince = null
            plan = null
            confirmed = null
            updateWake(false)
            status = "Tuya: stan audio niedostępny."
            return
        }
        if (active) {
            silenceSince = null
            setTarget(true)
        } else {
            val since = silenceSince ?: now.also { silenceSince = it }
            if (now - since >= IDLE_MS) setTarget(false)
        }
        updateWake(confirmed != false)
        val current = plan
        if (current != null && confirmed != current.on && !inFlight && now >= retryAt) {
            inFlight = true
            worker.execute {
                var error = ""
                val ok = try {
                    current.client.ensurePower(current.on) {
                        plan === current && (current.on || runCatching { !audio.isMusicActive }.getOrDefault(false))
                    }
                } catch (e: TuyaApiException) {
                    error = "API ${e.code}"
                    false
                } catch (_: Exception) {
                    error = "połączenie lub kod przełącznika"
                    false
                }
                main.post {
                    inFlight = false
                    if (!closed && plan === current) {
                        if (ok) { confirmed = current.on; failure = "" }
                        else {
                            failure = error.ifEmpty { "brak potwierdzenia stanu" }
                            retryAt = SystemClock.elapsedRealtime() + RETRY_MS
                        }
                    }
                    if (!closed && client != null) sample()
                }
            }
        }
        val phase = when {
            active -> if (confirmed == true) "włączony · odtwarzanie" else "włączanie"
            confirmed == false -> "wyłączony"
            silenceSince != null && now - silenceSince!! < IDLE_MS -> {
                val seconds = ((IDLE_MS - (now - silenceSince!!) + 999L) / 1000L).coerceAtLeast(0)
                String.format(Locale.ROOT, "cisza · wyłączenie za %02d:%02d", seconds / 60, seconds % 60)
            }
            else -> "wyłączanie"
        }
        status = "Tuya: $phase" + if (failure.isEmpty()) "" else " · $failure (ponawianie)"
    }

    private fun updateWake(needed: Boolean) {
        wake?.let { lock ->
            runCatching {
                if (needed && !lock.isHeld) lock.acquire()
                else if (!needed && lock.isHeld) lock.release()
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        prefs.unregisterOnSharedPreferenceChangeListener(changes)
        detach()
        worker.shutdownNow()
        status = "Tuya: automat działa po udostępnieniu odtwarzacza."
    }

    companion object {
        private const val IDLE_MS = 15 * 60 * 1000L
        private const val RETRY_MS = 30_000L
        @Volatile var status = "Tuya: automat działa po udostępnieniu odtwarzacza."
            private set
    }
}
