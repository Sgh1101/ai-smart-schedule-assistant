package com.aischedule.assistant.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet6Address
import kotlin.coroutines.resume

data class DiscoveredBackupPc(
    val name: String,
    val baseUrl: String
)

object LocalBackupDiscovery {
    const val SERVICE_TYPE = "_aischedule-backup._tcp."

    suspend fun discover(context: Context): DiscoveredBackupPc? = suspendCancellableCoroutine { continuation ->
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }

        var stopped = false
        var discoveryListener: NsdManager.DiscoveryListener? = null

        fun stopDiscovery() {
            if (stopped) return
            stopped = true
            discoveryListener?.let {
                try {
                    nsd.stopServiceDiscovery(it)
                } catch (_: Exception) {
                }
            }
        }

        fun finish(result: DiscoveredBackupPc?) {
            stopDiscovery()
            if (continuation.isActive) continuation.resume(result)
        }

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host ?: return
                val hostAddress = host.hostAddress ?: return
                val renderedHost = if (host is Inet6Address || hostAddress.contains(":")) {
                    "[$hostAddress]"
                } else {
                    hostAddress
                }
                finish(
                    DiscoveredBackupPc(
                        name = serviceInfo.serviceName,
                        baseUrl = "http://$renderedHost:${serviceInfo.port}/"
                    )
                )
            }
        }

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType.contains("_aischedule-backup")) {
                    try {
                        nsd.resolveService(serviceInfo, resolveListener)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) {
                if (continuation.isActive) continuation.resume(null)
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopDiscovery()
                if (continuation.isActive) continuation.resume(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (continuation.isActive) continuation.resume(null)
            }
        }

        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (_: Exception) {
            finish(null)
        }

        continuation.invokeOnCancellation { stopDiscovery() }
    }
}
