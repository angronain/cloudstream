package com.lagradost.cloudstream3.desktopsync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.sync.SyncAddress
import com.lagradost.cloudstream4.sync.SyncProtocol
import com.lagradost.cloudstream4.sync.isHome
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** A computer on the network that syncs with phones. Its name can be anything, only pairing shows who it really is. */
data class FoundDesktop(val name: String, val address: SyncAddress)

object DesktopFinder {
    /** Computers as they are found, until it is cancelled. Uses the system's own search, which needs no permission. */
    fun find(context: Context): Flow<FoundDesktop> = channelFlow {
        val manager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return@channelFlow
        val services = Channel<NsdServiceInfo>(Channel.BUFFERED)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(service: NsdServiceInfo) {
                services.trySend(service)
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                services.close()
            }

            override fun onServiceLost(service: NsdServiceInfo?) = Unit
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
        }
        try {
            manager.discoverServices(SyncProtocol.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            logError(e)
            return@channelFlow
        }
        try {
            // Older versions of Android only resolve one at a time
            for (service in services) {
                val resolved = withTimeoutOrNull(5_000) { manager.resolve(service) } ?: continue
                @Suppress("DEPRECATION") val host = resolved.host ?: continue
                if (!host.isHome) continue
                val name = resolved.attributes?.get("name")?.toString(Charsets.UTF_8)?.filterNot { it.isISOControl() }?.take(60)
                send(FoundDesktop(name?.ifBlank { null } ?: host.hostAddress.orEmpty(), SyncAddress(host.hostAddress ?: continue, resolved.port)))
            }
        } finally {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    private suspend fun NsdManager.resolve(service: NsdServiceInfo): NsdServiceInfo? = suspendCancellableCoroutine { result ->
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(service: NsdServiceInfo?, errorCode: Int) {
                if (result.isActive) result.resume(null)
            }

            override fun onServiceResolved(service: NsdServiceInfo?) {
                if (result.isActive) result.resume(service)
            }
        }
        try {
            @Suppress("DEPRECATION") resolveService(service, listener)
        } catch (e: Exception) {
            logError(e)
            if (result.isActive) result.resume(null)
        }
    }
}
