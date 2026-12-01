package ir.solina.files.core.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import ir.solina.files.core.net.Subnet
import ir.solina.files.core.remote.RemoteProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** A file server found on the local network. */
data class DiscoveredServer(
    val name: String,
    val host: String,
    val port: Int,
    val protocol: RemoteProtocol,
    val announced: Boolean,
) {
    val key: String get() = "${protocol.name}:$host:$port"
}

/**
 * Batch A2: LAN server discovery. Two sources, merged and deduplicated:
 * mDNS (NsdManager) for servers that announce themselves, and a short
 * port sweep of the local /24 subnet for servers that do not announce.
 * No dependency beyond the platform; the sweep only opens TCP sockets
 * on the LAN and never sends credentials.
 */
object LanDiscovery {

    private val ANNOUNCED_TYPES = listOf(
        "_smb._tcp." to RemoteProtocol.SMB,
        "_ftp._tcp." to RemoteProtocol.FTP,
        "_sftp-ssh._tcp." to RemoteProtocol.SFTP,
        "_webdav._tcp." to RemoteProtocol.WEBDAV,
        "_http._tcp." to RemoteProtocol.WEBDAV,
    )

    private val SWEEP_PORTS = listOf(
        445 to RemoteProtocol.SMB,
        21 to RemoteProtocol.FTP,
        22 to RemoteProtocol.SFTP,
        80 to RemoteProtocol.WEBDAV,
        443 to RemoteProtocol.WEBDAVS,
    )

    /** Local IPv4 subnets worth sweeping (only /24 or smaller). */
    fun localSubnets(): List<Subnet> {
        val out = ArrayList<Subnet>()
        runCatching {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val inet = addr.address
                    if (inet is Inet4Address && !inet.isLoopbackAddress && inet.isSiteLocalAddress) {
                        if (addr.networkPrefixLength >= 24) {
                            Subnet.of(inet.hostAddress ?: continue, addr.networkPrefixLength.toInt())?.let { out += it }
                        }
                    }
                }
            }
        }
        return out.distinctBy { it.toString() }
    }

    /**
     * Discovers servers for [durationMs], calling [onFound] for each new
     * server (announced first, then sweep hits). Returns when the window
     * ends or the caller cancels the coroutine.
     */
    suspend fun discover(context: Context, durationMs: Long = 12_000, onFound: (DiscoveredServer) -> Unit) {
        val seen = LinkedHashSet<String>()
        fun emit(server: DiscoveredServer) {
            if (seen.add(server.key)) onFound(server)
        }
        coroutineScope {
            val nsdJob = launch { discoverAnnounced(context, durationMs, ::emit) }
            val sweepJob = async { sweepSubnets(::emit) }
            sweepJob.await()
            nsdJob.join()
        }
    }

    private suspend fun discoverAnnounced(context: Context, durationMs: Long, emit: (DiscoveredServer) -> Unit) {
        val nsd = runCatching { context.getSystemService(Context.NSD_SERVICE) as NsdManager }.getOrNull() ?: return
        val wifi = runCatching { context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager }.getOrNull()
        val lock = wifi?.createMulticastLock("solina-discovery")?.apply { setReferenceCounted(false) }
        val listeners = ArrayList<NsdManager.DiscoveryListener>()
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            withContext(Dispatchers.Main) { runCatching { lock?.acquire() } }
            val jobs = ANNOUNCED_TYPES.map { (type, protocol) ->
                scope.launch(Dispatchers.Main) {
                    val resolveListener = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = serviceInfo.host?.hostAddress ?: return
                            emit(DiscoveredServer(serviceInfo.serviceName, host, serviceInfo.port, protocol, announced = true))
                        }
                    }
                    val listener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(serviceType: String) = Unit
                        override fun onDiscoveryStopped(serviceType: String) = Unit
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                            runCatching { nsd.resolveService(serviceInfo, resolveListener) }
                        }
                        override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
                    }
                    listeners += listener
                    runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
                }
            }
            kotlinx.coroutines.delay(durationMs)
            jobs.forEach { it.join() }
        } finally {
            withContext(Dispatchers.Main) {
                listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
                runCatching { if (lock?.isHeld == true) lock.release() }
            }
        }
    }

    private suspend fun sweepSubnets(emit: (DiscoveredServer) -> Unit) = coroutineScope {
        val subnets = withContext(Dispatchers.IO) { localSubnets() }
        val gate = Semaphore(48)
        val jobs = ArrayList<kotlinx.coroutines.Deferred<Unit>>()
        for (subnet in subnets) {
            val hosts = runCatching { subnet.hosts(cap = 256) }.getOrNull() ?: continue
            for (host in hosts) {
                jobs += async(Dispatchers.IO) {
                    gate.withPermit {
                        for ((port, protocol) in SWEEP_PORTS) {
                            if (isOpen(host, port, timeoutMs = 350)) {
                                emit(DiscoveredServer(host, host, port, protocol, announced = false))
                            }
                        }
                    }
                }
            }
        }
        jobs.awaitAll()
    }

    private fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        runCatching { Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs); true } }.getOrDefault(false)
}
