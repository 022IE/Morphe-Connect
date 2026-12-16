package pl.morpheconnect.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject

internal const val SERVICE_TYPE = "_morpheconnect._tcp."
internal const val MAX_REQUEST = 100 * 1024
internal const val MAX_RESPONSE = 768 * 1024
internal val youtubeVideoId = Regex("[A-Za-z0-9_-]{11}")
internal val playbackOps = setOf("PLAY", "SEEK", "SKIP_NEXT", "SKIP_PREVIOUS", "ADD", "PLAY_NEXT", "REMOVE", "MOVE", "PLAY_ENDPOINT")
private val base64 = Base64.getUrlEncoder().withoutPadding()
private val proofFormat = Regex("[A-Za-z0-9_-]{43}")

internal data class PlayerCode(val pin: String, val token: String) {
    val playerId: String get() = pin.take(16)

    override fun toString() = "mc1.$pin.$token"

    companion object {
        fun parse(text: String): PlayerCode {
            val parts = text.trim().split('.')
            require(parts.size == 3 && parts[0] == "mc1" &&
                proofFormat.matches(parts[1]) && proofFormat.matches(parts[2])) {
                "Nieprawidłowy kod odtwarzacza."
            }
            return PlayerCode(parts[1], parts[2])
        }
    }
}

internal object PlayerIdentity {
    private fun pin(certificate: X509Certificate): String =
        base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))

    @Synchronized
    fun server(context: Context): Pair<SSLContext, PlayerCode> {
        // A software identity avoids relying on TLS signing support in hardware-backed keys
        // on older Android builds. The PEM stays in private, non-backed-up app storage.
        val prefs = context.getSharedPreferences("lan_host", Context.MODE_PRIVATE)
        val saved = prefs.getString("identity", null)
        val identity = saved?.let(HeldCertificate::decode) ?: HeldCertificate.Builder()
            .ecdsa256()
            .commonName("Morphe Connect")
            .duration(3650, java.util.concurrent.TimeUnit.DAYS)
            .build()
        val token = prefs.getString("token", null)
            ?: base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        if (saved == null || !prefs.contains("token")) {
            val pem = identity.certificatePem() + identity.privateKeyPkcs8Pem()
            check(prefs.edit().putString("identity", pem).putString("token", token).commit())
        }
        val tls = HandshakeCertificates.Builder().heldCertificate(identity).build().sslContext()
        return tls to PlayerCode(pin(identity.certificate), token)
    }

    fun client(expectedPin: String): SSLContext {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates are not used")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val certificate = chain.firstOrNull() ?: throw CertificateException("No server certificate")
                certificate.checkValidity()
                if (!sameSecret(expectedPin, pin(certificate))) {
                    throw CertificateException("Player certificate does not match pairing code")
                }
            }
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trust), null)
        }
    }
}

internal fun sameSecret(expected: String, actual: String): Boolean =
    MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))

@Suppress("DEPRECATION")
internal fun Context.wifiNetwork(): Network? {
    val manager = getSystemService(ConnectivityManager::class.java)
    return manager.allNetworks.firstOrNull {
        manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
}

internal fun Context.multicastLock(tag: String): WifiManager.MulticastLock =
    applicationContext.getSystemService(WifiManager::class.java).createMulticastLock(tag).apply {
        setReferenceCounted(false)
        acquire()
    }

internal fun DataInputStream.readJson(limit: Int): JSONObject {
    val size = readInt()
    require(size in 1..limit) { "Invalid message length" }
    val bytes = ByteArray(size)
    readFully(bytes)
    return JSONObject(String(bytes, Charsets.UTF_8))
}

internal fun DataOutputStream.writeJson(json: JSONObject, limit: Int) {
    val bytes = json.toString().toByteArray(Charsets.UTF_8)
    require(bytes.size in 1..limit) { "Invalid message length" }
    writeInt(bytes.size)
    write(bytes)
    flush()
}

internal fun playerError(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)
