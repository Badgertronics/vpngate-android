package com.vpngate.client.protocol

import android.net.VpnService
import com.vpngate.client.data.Config
import com.vpngate.client.data.Protocol
import com.vpngate.client.data.TrafficStats
import com.vpngate.client.data.VpnServer
import com.vpngate.client.util.EventBus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

class L2tpEngine : ProtocolEngine {

    override val protocol: Protocol = Protocol.L2TP
    private val isRunning = AtomicBoolean(false)
    private var udpSocket: DatagramSocket? = null

    companion object {
        private const val L2TP_PORT = 1701
        private const val L2TP_MSG_SCCRQ = 1
        private const val L2TP_MSG_SCCRP = 2
        private const val L2TP_MSG_SCCN = 3
        private const val L2TP_MSG_ICRQ = 10
        private const val L2TP_MSG_ICRP = 11
        private const val L2TP_MSG_ICCN = 12
    }

    override suspend fun connect(
        server: VpnServer,
        vpnService: VpnService,
        onTunnelReady: (TunnelConfig) -> FileDescriptor?,
        emitLog: (String, Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        emitLog("L2TP/IPsec (IKEv1 + ESP + L2TPv2 + PPP) is not supported without a native IPsec engine on Android 12+. Please use MS-SSTP on Android for live VPN Gate connections.", true)
        throw UnsupportedOperationException("L2TP/IPsec native engine is not yet bundled in this build; use MS-SSTP.")
    }

    override fun disconnect() {
        isRunning.set(false)
        try {
            udpSocket?.close()
        } catch (_: Exception) {}
        udpSocket = null
    }
}
