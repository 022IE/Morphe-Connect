package pl.morpheconnect.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import org.json.JSONObject

internal const val SERVICE_TYPE = "_morpheconnect._tcp."
internal const val MAX_REQUEST = 32768
internal const val MAX_RESPONSE = 768 * 1024
internal val playbackOps = setOf("PLAY", "SEEK", "SKIP_NEXT", "SKIP_PREVIOUS")
private const val KEY_ALIAS = "morphe-connect-player-ec"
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
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(KEY_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_SIGN
                    ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .build()
                )
            }.generateKeyPair()
        }
        val prefs = context.getSharedPreferences("lan_host", Context.MODE_PRIVATE)
        val token = prefs.getString("token", null) ?: base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)).also { check(prefs.edit().putString("token", it).commit()) }
        val code = PlayerCode(pin(store.getCertificate(KEY_ALIAS) as X509Certificate), token)
        val key = store.getKey(KEY_ALIAS, null) as PrivateKey
        val chain = arrayOf(store.getCertificate(KEY_ALIAS) as X509Certificate)
        val manager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(type: String?, issuers: Array<Principal>?) = null
            override fun chooseClientAlias(types: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = null
            override fun getServerAliases(type: String?, issuers: Array<Principal>?): Array<String>? =
                if (type == "EC") arrayOf(KEY_ALIAS) else null
            override fun chooseServerAlias(type: String?, issuers: Array<Principal>?, socket: Socket?): String? =
                getServerAliases(type, issuers)?.firstOrNull()
            override fun chooseEngineServerAlias(
                type: String?, issuers: Array<Principal>?, engine: SSLEngine?
            ): String? = getServerAliases(type, issuers)?.firstOrNull()
            override fun getCertificateChain(alias: String?) = if (alias == KEY_ALIAS) chain.clone() else null
            override fun getPrivateKey(alias: String?) = if (alias == KEY_ALIAS) key else null
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(manager), null, null) } to code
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
