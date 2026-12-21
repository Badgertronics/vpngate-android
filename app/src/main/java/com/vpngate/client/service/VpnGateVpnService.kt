package com.vpngate.client.service

import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.ServiceCompat
import com.vpngate.client.VpnGateApplication
import com.vpngate.client.data.ConnectionState
import com.vpngate.client.data.PreferencesManager
import com.vpngate.client.data.Protocol
import com.vpngate.client.data.TrafficStats
import com.vpngate.client.data.VpnServer
import com.vpngate.client.protocol.L2tpEngine
import com.vpngate.client.protocol.OpenVpnEngine
import com.vpngate.client.protocol.ProtocolEngine
import com.vpngate.client.protocol.SoftEtherEngine
import com.vpngate.client.protocol.SstpEngine
import com.vpngate.client.protocol.TunnelConfig
import com.vpngate.client.util.EventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VpnGateVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectionJob: Job? = null
    private var reconnectJob: Job? = null
    private var statsJob: Job? = null
    private var tunInterface: ParcelFileDescriptor? = null
    private var currentEngine: ProtocolEngine? = null
    private var watchdog: WatchdogService? = null

    private lateinit var prefs: PreferencesManager
    private var activeServer: VpnServer? = null
    private var selectedProtocol: Protocol = Protocol.SSTP
    private var autoReconnectAttempts = 0
    private val manualDisconnectRequested = AtomicBoolean(false)
    private val tunnelEstablished = AtomicBoolean(false)
    private val attemptCounter = AtomicInteger(0)

    companion object {
        const val ACTION_CONNECT = "com.vpngate.client.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.vpngate.client.ACTION_DISCONNECT"
        const val EXTRA_PROTOCOL = "extra_protocol"

        var isServiceRunning = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createNotificationChannel(this)
        prefs = (application as VpnGateApplication).preferencesManager
        watchdog = WatchdogService(prefs) {
            handleConnectivityLost()
        }
        isServiceRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_DISCONNECT) {
            manualDisconnectRequested.set(true)
            disconnect(userInitiated = true)
            return START_NOT_STICKY
        }

        if (action == ACTION_CONNECT) {
            manualDisconnectRequested.set(false)
            autoReconnectAttempts = 0
            reconnectJob?.cancel()
            reconnectJob = null
            val protoCode = intent.getStringExtra(EXTRA_PROTOCOL)
            val protocol = protoCode?.let { Protocol.fromCode(it) } ?: prefs.defaultProtocol.value
            selectedProtocol = protocol

            val server = EventBus.activeServer.value
            if (server != null) {
                activeServer = server
                startVpnTunnel(server, protocol)
            } else {
                EventBus.log("Service", "Connect requested but no active server set.", isError = true)
                EventBus.setConnectionState(ConnectionState.ERROR)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun establishTun(server: VpnServer, config: TunnelConfig): FileDescriptor? {
        try {
            tunInterface?.close()
        } catch (_: Exception) {}
        tunInterface = null

        val builder = Builder()
            .setSession("${server.country.ifEmpty { "VPN Gate" }} - ${server.hostname.ifEmpty { server.ip }}")
            .addAddress(config.localIpv4, config.prefixLength)
            .setMtu(config.mtu)

        for ((routeAddr, prefix) in config.routes) {
            builder.addRoute(routeAddr, prefix)
        }
        for (dns in config.dnsServers) {
            try {
                builder.addDnsServer(dns)
            } catch (_: Exception) {}
        }

        val pfd = builder.establish() ?: return null
        tunInterface = pfd
        return pfd.fileDescriptor
    }

    private fun startVpnTunnel(server: VpnServer, protocol: Protocol) {
        val attemptId = attemptCounter.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        connectionJob?.cancel()
        currentEngine?.disconnect()
        tunnelEstablished.set(false)

        connectionJob = serviceScope.launch {
            EventBus.setConnectionState(ConnectionState.CONNECTING)
            updateNotification(ConnectionState.CONNECTING, TrafficStats())
            EventBus.log(
                "Service",
                "Connecting to ${server.country} (${server.hostname.ifEmpty { server.ip }}) via ${protocol.label}..."
            )

            try {
                val engine: ProtocolEngine = when (protocol) {
                    Protocol.SSLVP -> SoftEtherEngine()
                    Protocol.SSTP -> SstpEngine()
                    Protocol.L2TP -> L2tpEngine()
                    Protocol.OPENVPN -> OpenVpnEngine()
                }
                currentEngine = engine

                engine.connect(
                    server = server,
                    vpnService = this@VpnGateVpnService,
                    onTunnelReady = { tunnelConfig ->
                        if (attemptId != attemptCounter.get() || manualDisconnectRequested.get()) {
                            return@connect null
                        }
                        val fd = establishTun(server, tunnelConfig)
                        if (fd != null) {
                            tunnelEstablished.set(true)
                            EventBus.setConnectionState(ConnectionState.CONNECTED)
                            updateNotification(ConnectionState.CONNECTED, TrafficStats())
                            EventBus.log(
                                "Service",
                                "✓ Connected via ${protocol.shortLabel} (IP=${tunnelConfig.localIpv4}, DNS=${tunnelConfig.dnsServers.joinToString(",")}, MTU=${tunnelConfig.mtu})"
                            )
                            startStatsUpdater(attemptId)
                            watchdog?.start(serviceScope)
                        }
                        fd
                    },
                    emitLog = { msg, isErr ->
                        if (attemptId == attemptCounter.get()) {
                            EventBus.log(protocol.shortLabel, msg, isErr)
                        }
                    }
                )

                if (attemptId == attemptCounter.get()) {
                    handleTunnelEnded(wasEstablished = tunnelEstablished.get())
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attemptId == attemptCounter.get() && !manualDisconnectRequested.get()) {
                    EventBus.log("Service", "Tunnel error: ${e.message}", isError = true)
                    handleTunnelEnded(wasEstablished = tunnelEstablished.get())
                }
            }
        }
    }

    private fun handleConnectivityLost() {
        EventBus.log("Service", "Watchdog triggered connectivity loss. Reconnecting tunnel...", isError = true)
        currentEngine?.disconnect()
    }

    private fun handleTunnelEnded(wasEstablished: Boolean) {
        if (manualDisconnectRequested.get()) {
            disconnect(userInitiated = true)
            return
        }

        // Only auto-reconnect after an established tunnel dropped (avoid infinite loop on unsupported/failed dials).
        if (wasEstablished && prefs.autoReconnect.value && autoReconnectAttempts < prefs.autoReconnectRetries.value) {
            autoReconnectAttempts++
            val delaySec = prefs.autoReconnectDelay.value.coerceAtLeast(2)
            EventBus.setConnectionState(ConnectionState.RECONNECTING)
            updateNotification(ConnectionState.RECONNECTING, TrafficStats())
            EventBus.log(
                "Service",
                "Tunnel dropped. Auto-reconnecting in $delaySec seconds (attempt $autoReconnectAttempts/${prefs.autoReconnectRetries.value})...",
                isError = true
            )
            reconnectJob?.cancel()
            reconnectJob = serviceScope.launch {
                delay(delaySec * 1000L)
                val server = activeServer
                if (server != null && !manualDisconnectRequested.get()) {
                    startVpnTunnel(server, selectedProtocol)
                }
            }
        } else {
            val nextState = if (wasEstablished) ConnectionState.IDLE else ConnectionState.ERROR
            EventBus.setConnectionState(nextState)
            EventBus.log(
                "Service",
                if (wasEstablished) "VPN Tunnel disconnected." else "VPN connection failed.",
                isError = !wasEstablished
            )
            cleanupResources()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startStatsUpdater(attemptId: Int) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive && attemptId == attemptCounter.get() && EventBus.connectionState.value == ConnectionState.CONNECTED) {
                delay(1000L)
                updateNotification(ConnectionState.CONNECTED, EventBus.trafficStats.value)
            }
        }
    }

    private fun updateNotification(state: ConnectionState, stats: TrafficStats) {
        try {
            val notification = NotificationHelper.buildNotification(
                this,
                state,
                activeServer,
                selectedProtocol,
                stats
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NotificationHelper.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NotificationHelper.NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            EventBus.log("Service", "Foreground notification warning: ${e.message}", isError = false)
        }
    }

    private fun cleanupResources() {
        watchdog?.stop()
        statsJob?.cancel()
        statsJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        connectionJob?.cancel()
        connectionJob = null

        currentEngine?.disconnect()
        currentEngine = null

        try {
            tunInterface?.close()
        } catch (_: Exception) {}
        tunInterface = null
        tunnelEstablished.set(false)
        EventBus.updateTrafficStats(TrafficStats())
    }

    private fun disconnect(userInitiated: Boolean) {
        manualDisconnectRequested.set(userInitiated)
        attemptCounter.incrementAndGet()
        cleanupResources()
        EventBus.setConnectionState(ConnectionState.IDLE)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        cleanupResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onRevoke() {
        EventBus.log("Service", "VPN permission revoked by system.", isError = true)
        disconnect(userInitiated = true)
        super.onRevoke()
    }
}
