package pl.morpheconnect.companion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class PlayerDiscovery(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val instanceName = Regex("^(.+) \\[([A-Za-z0-9_-]{16})](?: \\(\\d+\\))?$")

    data class Player(val id: String, val name: String, val info: NsdServiceInfo)

    @Synchronized
    fun scan(target: String? = null): List<Player> {
        val found = ConcurrentHashMap<String, Player>()
        val done = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val error = AtomicReference<String>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit

            override fun onServiceFound(info: NsdServiceInfo) {
                val parts = instanceName.matchEntire(info.serviceName) ?: return
                val id = parts.groupValues[2]
                found[id] = Player(id, parts.groupValues[1], info)
                if (target == id) done.countDown()
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                found.entries.removeIf { it.value.info.serviceName == info.serviceName }
            }

            override fun onStartDiscoveryFailed(type: String, errorCode: Int) {
                error.set("Wyszukiwanie mDNS nie powiodło się ($errorCode).")
                done.countDown()
            }

            override fun onStopDiscoveryFailed(type: String, errorCode: Int) = stopped.countDown()
            override fun onDiscoveryStopped(type: String) = stopped.countDown()
        }
        val multicast = context.multicastLock("MorpheConnectDiscovery")
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(2500, TimeUnit.MILLISECONDS)
            error.get()?.let { throw IllegalStateException(it) }
            return found.values.sortedBy { it.name }
        } finally {
            try {
                if (runCatching { nsd.stopServiceDiscovery(listener) }.isSuccess) {
                    stopped.await(500, TimeUnit.MILLISECONDS)
                }
            } finally {
                multicast.release()
            }
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized
    fun resolve(player: Player): NsdServiceInfo {
        val done = CountDownLatch(1)
        val resolved = AtomicReference<NsdServiceInfo>()
        nsd.resolveService(player.info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done.countDown()

            override fun onServiceResolved(info: NsdServiceInfo) {
                if (info.attributes["id"]?.toString(Charsets.UTF_8) == player.id) resolved.set(info)
                done.countDown()
            }
        })
        done.await(3500, TimeUnit.MILLISECONDS)
        return checkNotNull(resolved.get()) { "Nie udało się ustalić adresu odtwarzacza w Wi-Fi." }
    }
}
