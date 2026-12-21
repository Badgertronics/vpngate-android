package com.vpngate.client.protocol

import android.net.VpnService
import com.vpngate.client.data.Protocol
import com.vpngate.client.data.VpnServer
import java.io.FileDescriptor

data class TunnelConfig(
    val localIpv4: String,
    val prefixLength: Int = 32,
    val dnsServers: List<String> = listOf("8.8.8.8", "1.1.1.1"),
    val mtu: Int = 1400,
    val routes: List<Pair<String, Int>> = listOf("0.0.0.0" to 0)
)

interface ProtocolEngine {
    val protocol: Protocol

    /**
     * Connect to the remote server, complete protocol handshake & authentication,
     * invoke [onTunnelReady] with the real server-assigned [TunnelConfig] to establish
     * the Android TUN interface, and then forward IP packets until disconnected.
     */
    suspend fun connect(
        server: VpnServer,
        vpnService: VpnService,
        onTunnelReady: (TunnelConfig) -> FileDescriptor?,
        emitLog: (String, Boolean) -> Unit
    )

    /**
     * Stop and terminate any active tunnel connections immediately.
     */
    fun disconnect()
}
