package com.vpngate.client.protocol

import android.content.Context
import android.content.Intent
import android.util.Base64
import com.vpngate.client.data.ConnectionState
import com.vpngate.client.data.TrafficStats
import com.vpngate.client.data.VpnServer
import com.vpngate.client.ui.MainActivity
import com.vpngate.client.util.EventBus
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.LogItem
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Integrates the real native OpenVPN engine from :vpnLib (ics-openvpn v0.7.69)
 * with VPN Gate's EventBus and Compose UI.
 */
object OpenVpnManager : VpnStatus.StateListener, VpnStatus.ByteCountListener, VpnStatus.LogListener {

    private val registered = AtomicBoolean(false)
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var isActiveSession = false
    @Volatile
    private var connectedAtMs = 0L

    fun ensureListeners(context: Context) {
        appContext = context.applicationContext
        if (registered.compareAndSet(false, true)) {
            OpenVPNService.setNotificationActivityClass(MainActivity::class.java)
            VpnStatus.addStateListener(this)
            VpnStatus.addByteCountListener(this)
            VpnStatus.addLogListener(this)
        }
    }

    fun connect(context: Context, server: VpnServer): Boolean {
        ensureListeners(context)
        if (server.openVpnConfigBase64.isBlank()) {
            EventBus.log("OpenVPN", "This server does not provide an OpenVPN configuration.", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            return false
        }

        val configText = try {
            String(Base64.decode(server.openVpnConfigBase64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            EventBus.log("OpenVPN", "Failed to decode OpenVPN config: ${e.message}", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            return false
        }

        val profile: VpnProfile = try {
            val parser = ConfigParser()
            parser.parseConfig(InputStreamReader(ByteArrayInputStream(configText.toByteArray(Charsets.UTF_8))))
            parser.convertProfile().apply {
                mName = "${server.country.ifEmpty { "VPN Gate" }} - ${server.hostname.ifEmpty { server.ip }}"
                // Compatibility with VPN Gate OpenVPN 2.4 servers (AES-128-CBC / SHA1)
                mCompatMode = 20400
                mUsername = "vpn"
                mPassword = "vpn"
            }
        } catch (e: Exception) {
            EventBus.log("OpenVPN", "Failed to parse OpenVPN config: ${e.message}", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            return false
        }

        return try {
            isActiveSession = true
            connectedAtMs = 0L
            EventBus.setConnectionState(ConnectionState.CONNECTING)
            EventBus.log("OpenVPN", "Starting native OpenVPN to ${server.country} (${server.hostname.ifEmpty { server.ip }})...")
            ProfileManager.setTemporaryProfile(context.applicationContext, profile)
            VPNLaunchHelper.startOpenVpn(profile, context.applicationContext, null, true)
            true
        } catch (e: Exception) {
            isActiveSession = false
            EventBus.log("OpenVPN", "Failed to launch OpenVPN service: ${e.message}", isError = true)
            EventBus.setConnectionState(ConnectionState.ERROR)
            false
        }
    }

    fun disconnect(context: Context) {
        isActiveSession = false
        connectedAtMs = 0L
        try {
            val intent = Intent(context, OpenVPNService::class.java).apply {
                action = OpenVPNService.DISCONNECT_VPN
            }
            context.startService(intent)
        } catch (_: Exception) {}
        EventBus.setConnectionState(ConnectionState.IDLE)
        EventBus.updateTrafficStats(TrafficStats())
        EventBus.log("OpenVPN", "OpenVPN disconnect requested.")
    }

    override fun updateState(
        state: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        if (!isActiveSession && level != ConnectionStatus.LEVEL_CONNECTED) return
        val mapped = when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> {
                if (connectedAtMs == 0L) connectedAtMs = System.currentTimeMillis()
                ConnectionState.CONNECTED
            }
            ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED,
            ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET,
            ConnectionStatus.LEVEL_START,
            ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT -> ConnectionState.CONNECTING
            ConnectionStatus.LEVEL_AUTH_FAILED -> {
                isActiveSession = false
                connectedAtMs = 0L
                ConnectionState.ERROR
            }
            ConnectionStatus.LEVEL_NOTCONNECTED -> {
                isActiveSession = false
                connectedAtMs = 0L
                ConnectionState.IDLE
            }
            else -> return
        }
        EventBus.setConnectionState(mapped)
        val detail = logmessage?.takeIf { it.isNotBlank() } ?: state.orEmpty()
        if (detail.isNotBlank()) {
            EventBus.log("OpenVPN", "State: $state ($detail)", isError = mapped == ConnectionState.ERROR)
        }
    }

    override fun setConnectedVPN(uuid: String?) {}

    override fun updateByteCount(`in`: Long, out: Long, diffIn: Long, diffOut: Long) {
        if (!isActiveSession && EventBus.connectionState.value != ConnectionState.CONNECTED) return
        val elapsedSec = if (connectedAtMs > 0L) (System.currentTimeMillis() - connectedAtMs) / 1000L else 0L
        EventBus.updateTrafficStats(
            TrafficStats(
                rxBytes = `in`,
                txBytes = out,
                rxSpeedBps = (diffIn / 2L).coerceAtLeast(0L),
                txSpeedBps = (diffOut / 2L).coerceAtLeast(0L),
                connectedSeconds = elapsedSec
            )
        )
    }

    override fun newLog(logItem: LogItem?) {
        if (logItem == null) return
        val ctx = appContext ?: return
        val msg = try {
            logItem.getString(ctx)
        } catch (_: Exception) {
            return
        }
        if (msg.isNotBlank()) {
            val isErr = logItem.logLevel == VpnStatus.LogLevel.ERROR
            EventBus.log("OpenVPN", msg, isError = isErr)
        }
    }
}
