package com.vpngate.client.protocol

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.vpngate.client.data.Config
import com.vpngate.client.data.ConnectionState
import com.vpngate.client.data.TrafficStats
import com.vpngate.client.data.VpnServer
import com.vpngate.client.ui.MainActivity
import com.vpngate.client.util.EventBus
import vn.unlimit.softether.SoftEtherTrafficSnapshot
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.model.AuthMethod
import vn.unlimit.softether.model.ConnectionConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integrates the native SoftEther SSL-VPN engine from :SoftEtherClient
 * with VPN Gate's EventBus and Compose UI.
 */
object SoftEtherManager : SoftEtherVpnService.StateListener, SoftEtherVpnService.TrafficListener {

    private val registered = AtomicBoolean(false)
    @Volatile
    private var isActiveSession = false
    @Volatile
    private var connectedAtMs = 0L

    fun ensureListeners() {
        if (registered.compareAndSet(false, true)) {
            SoftEtherVpnService.notificationTargetActivity = MainActivity::class.java
            SoftEtherVpnService.addStateListener(this)
            SoftEtherVpnService.addTrafficListener(this)
        }
    }

    fun connect(context: Context, server: VpnServer): Boolean {
        ensureListeners()
        val port = server.sslVpnPort ?: 443
        if (port <= 0) {
            EventBus.log("SSL-VPN", "This server does not expose a valid SoftEther SSL-VPN port.", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            return false
        }

        val config = ConnectionConfig(
            serverHost = server.ip,
            serverPort = port,
            username = Config.VPN_USERNAME,
            password = Config.VPN_PASSWORD,
            virtualHub = Config.SOFTETHER_HUB,
            sessionName = "${server.country.ifEmpty { "VPN Gate" }} - ${server.hostname.ifEmpty { server.ip }}",
            country = server.country,
            isL2TPSupport = server.l2tpSupported,
            isSSTPSupport = server.sstpPort != null,
            authMethod = AuthMethod.AUTO,
            useTcp = true,
            clientProductName = "VPN Gate Client",
            clientVersion = Config.VERSION,
            clientBuild = 5
        )

        return try {
            isActiveSession = true
            connectedAtMs = 0L
            EventBus.setConnectionState(ConnectionState.CONNECTING)
            EventBus.log("SSL-VPN", "Starting native SoftEther SSL-VPN to ${server.country} (${server.ip}:$port)...")
            val intent = Intent(context, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_CONNECT
                putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
            }
            ContextCompat.startForegroundService(context, intent)
            true
        } catch (e: Exception) {
            isActiveSession = false
            EventBus.log("SSL-VPN", "Failed to launch SoftEther service: ${e.message}", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            false
        }
    }

    fun disconnect(context: Context) {
        isActiveSession = false
        connectedAtMs = 0L
        try {
            val intent = Intent(context, SoftEtherVpnService::class.java).apply {
                action = SoftEtherVpnService.ACTION_DISCONNECT
            }
            context.startService(intent)
        } catch (_: Exception) {}
        EventBus.setConnectionState(ConnectionState.IDLE)
        EventBus.updateTrafficStats(TrafficStats())
        EventBus.log("SSL-VPN", "SoftEther SSL-VPN disconnect requested.")
    }

    override fun onSoftEtherStateChanged(state: String, assignedIp: String) {
        if (!isActiveSession && state != SoftEtherVpnService.STATE_CONNECTED) return
        val mapped = when (state) {
            SoftEtherVpnService.STATE_CONNECTED -> {
                if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                ConnectionState.CONNECTED
            }
            SoftEtherVpnService.STATE_CONNECTING,
            SoftEtherVpnService.STATE_TLS_HANDSHAKE,
            SoftEtherVpnService.STATE_PROTOCOL_HANDSHAKE,
            SoftEtherVpnService.STATE_AUTHENTICATING,
            SoftEtherVpnService.STATE_SESSION_SETUP -> ConnectionState.CONNECTING
            SoftEtherVpnService.STATE_DISCONNECTING -> ConnectionState.DISCONNECTING
            SoftEtherVpnService.STATE_ERROR -> {
                isActiveSession = false
                connectedAtMs = 0L
                ConnectionState.ERROR
            }
            SoftEtherVpnService.STATE_DISCONNECTED -> {
                isActiveSession = false
                connectedAtMs = 0L
                ConnectionState.IDLE
            }
            else -> return
        }
        EventBus.setConnectionState(mapped)
        val ipSuffix = if (assignedIp.isNotBlank()) " (IP: $assignedIp)" else ""
        EventBus.log("SSL-VPN", "State: $state$ipSuffix", isError = mapped == ConnectionState.ERROR)
    }

    override fun onSoftEtherTrafficUpdated(snapshot: SoftEtherTrafficSnapshot) {
        if (!isActiveSession && EventBus.connectionState.value != ConnectionState.CONNECTED) return
        val elapsedSec = if (connectedAtMs > 0L) (System.currentTimeMillis() - connectedAtMs) / 1000L else 0L
        EventBus.updateTrafficStats(
            TrafficStats(
                rxBytes = snapshot.inBytes,
                txBytes = snapshot.outBytes,
                rxSpeedBps = snapshot.inBytesPerSecond().coerceAtLeast(0L),
                txSpeedBps = snapshot.outBytesPerSecond().coerceAtLeast(0L),
                connectedSeconds = elapsedSec
            )
        )
    }
}
