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
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class SoftEtherEngine : ProtocolEngine {

    override val protocol: Protocol = Protocol.SSLVP
    private val isRunning = AtomicBoolean(false)
    private var sslSocket: SSLSocket? = null

    override suspend fun connect(
        server: VpnServer,
        vpnService: VpnService,
        onTunnelReady: (TunnelConfig) -> FileDescriptor?,
        emitLog: (String, Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        emitLog("SoftEther SSL-VPN binary protocol engine is not yet bundled in this build. Please use MS-SSTP on Android for live VPN Gate connections.", true)
        throw UnsupportedOperationException("SoftEther SSL-VPN engine is not yet implemented in this build; use MS-SSTP.")
    }

    override fun disconnect() {
        isRunning.set(false)
        try {
            sslSocket?.close()
        } catch (_: Exception) {}
        sslSocket = null
    }
}
