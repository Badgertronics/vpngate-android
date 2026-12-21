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
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin MS-SSTP client ([MS-SSTP] + PPP LCP/PAP/MS-CHAPv2/IPCP).
 * Compatible with VPN Gate / SoftEther SSTP servers using Android VpnService.
 */
class SstpEngine : ProtocolEngine {

    override val protocol: Protocol = Protocol.SSTP
    private val isRunning = AtomicBoolean(false)
    @Volatile
    private var sslSocket: SSLSocket? = null
    private val writeLock = Any()

    companion object {
        private const val SSTP_VERSION = 0x10
        private const val SSTP_URI = "/sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/"

        // [MS-SSTP] 2.2.4 Message Types
        private const val SSTP_MSG_CALL_CONNECT_REQUEST = 0x0001
        private const val SSTP_MSG_CALL_CONNECT_ACK = 0x0002
        private const val SSTP_MSG_CALL_CONNECT_NAK = 0x0003
        private const val SSTP_MSG_CALL_CONNECTED = 0x0004
        private const val SSTP_MSG_CALL_ABORT = 0x0005
        private const val SSTP_MSG_CALL_DISCONNECT = 0x0006
        private const val SSTP_MSG_CALL_DISCONNECT_ACK = 0x0007
        private const val SSTP_MSG_ECHO_REQUEST = 0x0008
        private const val SSTP_MSG_ECHO_RESPONSE = 0x0009

        // [MS-SSTP] 2.2.5 Attribute IDs
        private const val SSTP_ATTRIB_ENCAPSULATED_PROTOCOL_ID = 0x01
        private const val SSTP_ATTRIB_CRYPTO_BINDING = 0x03
        private const val SSTP_ATTRIB_CRYPTO_BINDING_REQ = 0x04

        private const val CERT_HASH_PROTOCOL_SHA1 = 0x01
        private const val CERT_HASH_PROTOCOL_SHA256 = 0x02

        // PPP Protocol Numbers
        private const val PPP_IP = 0x0021
        private const val PPP_IPCP = 0x8021
        private const val PPP_IPV6CP = 0x8057
        private const val PPP_CCP = 0x80FD
        private const val PPP_LCP = 0xC021
        private const val PPP_PAP = 0xC023
        private const val PPP_CHAP = 0xC223

        // PPP Codes (LCP / IPCP)
        private const val CODE_CONF_REQ = 1
        private const val CODE_CONF_ACK = 2
        private const val CODE_CONF_NAK = 3
        private const val CODE_CONF_REJ = 4
        private const val CODE_TERM_REQ = 5
        private const val CODE_TERM_ACK = 6
        private const val CODE_CODE_REJ = 7
        private const val CODE_PROTO_REJ = 8
        private const val CODE_ECHO_REQ = 9
        private const val CODE_ECHO_REPLY = 10

        // CHAP Codes
        private const val CHAP_CHALLENGE = 1
        private const val CHAP_RESPONSE = 2
        private const val CHAP_SUCCESS = 3
        private const val CHAP_FAILURE = 4

        // LCP Option Types
        private const val LCP_OPT_MRU = 1
        private const val LCP_OPT_AUTH = 3
        private const val LCP_OPT_MAGIC = 5

        // IPCP Option Types
        private const val IPCP_OPT_IP = 3
        private const val IPCP_OPT_DNS1 = 129
        private const val IPCP_OPT_DNS2 = 131

        private const val DEFAULT_MRU = 1400
    }

    override suspend fun connect(
        server: VpnServer,
        vpnService: VpnService,
        onTunnelReady: (TunnelConfig) -> FileDescriptor?,
        emitLog: (String, Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        val host = server.sstpHost.ifEmpty { server.ip.ifEmpty { server.hostname } }
        val port = server.sstpPort ?: 443
        val connectAddr = server.ip.ifEmpty { host }
        val username = Config.VPN_USERNAME
        val password = Config.VPN_PASSWORD
        val random = SecureRandom()

        emitLog("Connecting MS-SSTP to $host:$port ($connectAddr)...", false)
        isRunning.set(true)

        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, trustAll, random)

        var tunFd: FileDescriptor?
        var outgoingThread: Thread? = null

        try {
            val rawSocket = Socket()
            rawSocket.bind(null)
            rawSocket.tcpNoDelay = true
            val protected = vpnService.protect(rawSocket)
            emitLog("Socket protect()=$protected (connecting to $connectAddr:$port...)", false)
            if (!protected) {
                emitLog("Warning: VpnService.protect() returned false; continuing (check if another VPN or Lockdown VPN is active)", true)
            }
            rawSocket.connect(InetSocketAddress(connectAddr, port), 15000)
            rawSocket.soTimeout = 15000

            val ssl = sslContext.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            if (!isIpv4Literal(host)) {
                try {
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(host))
                    ssl.sslParameters = params
                } catch (_: Exception) {}
            }
            sslSocket = ssl
            ssl.startHandshake()
            val serverCertDer = ssl.session.peerCertificates.firstOrNull()?.encoded
                ?: throw IllegalStateException("Server did not present a TLS certificate")
            emitLog("✓ TLS connected (${ssl.session.protocol} / ${ssl.session.cipherSuite})", false)

            val dataIn = DataInputStream(ssl.getInputStream())
            val dataOut = DataOutputStream(ssl.getOutputStream())

            // 1. HTTP SSTP_DUPLEX_POST handshake
            val correlationId = UUID.randomUUID().toString()
            val httpReq = (
                "SSTP_DUPLEX_POST $SSTP_URI HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "Content-Length: 18446744073709551615\r\n" +
                    "SSTPCORRELATIONID: {$correlationId}\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
            synchronized(writeLock) {
                dataOut.write(httpReq)
                dataOut.flush()
            }

            val httpResp = readHttpHeaders(dataIn)
            val statusLine = httpResp.lineSequence().firstOrNull().orEmpty()
            emitLog("SSTP HTTP response: $statusLine", false)
            if (!statusLine.contains(" 200 ")) {
                throw IllegalStateException("SSTP HTTP handshake rejected: $statusLine")
            }

            // 2. SSTP_MSG_CALL_CONNECT_REQUEST
            sendSstpControl(
                dataOut,
                SSTP_MSG_CALL_CONNECT_REQUEST,
                buildCallConnectRequestAttrs()
            )
            emitLog("Sent SSTP_MSG_CALL_CONNECT_REQUEST", false)

            // Wait for CALL_CONNECT_ACK
            var nonce = ByteArray(32)
            var hashProtocol = CERT_HASH_PROTOCOL_SHA256
            var gotAck = false
            while (isRunning.get() && isActive && !gotAck) {
                val pkt = readSstpPacket(dataIn) ?: throw IllegalStateException("SSTP stream closed waiting for CALL_CONNECT_ACK")
                if (!pkt.isControl) continue
                val msgType = readU16(pkt.payload, 0)
                when (msgType) {
                    SSTP_MSG_CALL_CONNECT_ACK -> {
                        val attrs = parseControlAttributes(pkt.payload)
                        val cryptoReq = attrs[SSTP_ATTRIB_CRYPTO_BINDING_REQ]
                            ?: throw IllegalStateException("Missing Crypto Binding Request in CALL_CONNECT_ACK")
                        if (cryptoReq.size < 36) {
                            throw IllegalStateException("Malformed Crypto Binding Request (${cryptoReq.size} bytes)")
                        }
                        val bitmask = cryptoReq[3].toInt() and 0xFF
                        hashProtocol = if ((bitmask and CERT_HASH_PROTOCOL_SHA256) != 0) {
                            CERT_HASH_PROTOCOL_SHA256
                        } else {
                            CERT_HASH_PROTOCOL_SHA1
                        }
                        nonce = cryptoReq.copyOfRange(4, 36)
                        gotAck = true
                        emitLog("✓ SSTP_MSG_CALL_CONNECT_ACK received (hash=${if (hashProtocol == 2) "SHA-256" else "SHA-1"})", false)
                    }
                    SSTP_MSG_CALL_CONNECT_NAK -> {
                        throw IllegalStateException("Server sent SSTP_MSG_CALL_CONNECT_NAK")
                    }
                    SSTP_MSG_CALL_ABORT, SSTP_MSG_CALL_DISCONNECT -> {
                        throw IllegalStateException("Server aborted SSTP handshake (msgType=0x${msgType.toString(16)})")
                    }
                    SSTP_MSG_ECHO_REQUEST -> {
                        sendSstpControl(dataOut, SSTP_MSG_ECHO_RESPONSE, byteArrayOf())
                    }
                }
            }

            // 3. PPP Negotiation (LCP -> Auth -> SSTP CALL_CONNECTED -> IPCP)
            var localLcpDone = false
            var peerLcpDone = false
            var negotiatedMru = DEFAULT_MRU
            var authProto = PPP_PAP // default preference; follows server's LCP Auth-Proto
            var authDone = false
            var callConnectedSent = false
            var hlak = ByteArray(32) // All zeros for PAP per [MS-SSTP] 3.2.5.2

            var localIpcpDone = false
            var peerIpcpDone = false
            var assignedIp = byteArrayOf(0, 0, 0, 0)
            var dns1 = byteArrayOf(0, 0, 0, 0)
            var dns2 = byteArrayOf(0, 0, 0, 0)

            val localMagic = ByteArray(4).apply { random.nextBytes(this) }
            var includeMru = true
            var includeMagic = false
            var lcpId = 1
            var authId = 1
            var ipcpId = 1

            fun sendLcpConfReq() {
                val opts = ByteArrayOutputStream()
                if (includeMru) {
                    opts.write(LCP_OPT_MRU); opts.write(4)
                    opts.write((negotiatedMru ushr 8) and 0xFF); opts.write(negotiatedMru and 0xFF)
                }
                if (includeMagic) {
                    opts.write(LCP_OPT_MAGIC); opts.write(6); opts.write(localMagic)
                }
                emitLog("LCP -> Conf-Req (id=$lcpId, mru=$includeMru, magic=$includeMagic)", false)
                sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_CONF_REQ, lcpId++, opts.toByteArray()))
            }

            fun sendIpcpConfReq() {
                val opts = ByteArrayOutputStream()
                opts.write(IPCP_OPT_IP); opts.write(6); opts.write(assignedIp)
                opts.write(IPCP_OPT_DNS1); opts.write(6); opts.write(dns1)
                opts.write(IPCP_OPT_DNS2); opts.write(6); opts.write(dns2)
                sendPppFrame(dataOut, PPP_IPCP, buildPppControl(CODE_CONF_REQ, ipcpId++, opts.toByteArray()))
            }

            fun maybeSendCallConnectedAndIpcp() {
                if (!callConnectedSent && authDone) {
                    val callConnectedPayload = buildCallConnectedMsg(hashProtocol, nonce, serverCertDer, hlak)
                    synchronized(writeLock) {
                        dataOut.write(callConnectedPayload)
                        dataOut.flush()
                    }
                    callConnectedSent = true
                    emitLog("✓ Sent SSTP_MSG_CALL_CONNECTED with Crypto Binding", false)
                    sendIpcpConfReq()
                }
            }

            // Kick off LCP
            sendLcpConfReq()
            emitLog("Starting PPP LCP negotiation...", false)

            var handshakeAttempts = 0
            while (isRunning.get() && isActive && !(localIpcpDone && peerIpcpDone && !assignedIp.all { it == 0.toByte() })) {
                val pkt = try {
                    readSstpPacket(dataIn)
                } catch (_: SocketTimeoutException) {
                    handshakeAttempts++
                    if (handshakeAttempts >= 3) {
                        throw IllegalStateException("PPP negotiation timed out")
                    }
                    if (!localLcpDone) sendLcpConfReq()
                    else if (callConnectedSent && !localIpcpDone) sendIpcpConfReq()
                    continue
                } ?: throw IllegalStateException("SSTP stream closed during PPP negotiation")

                if (pkt.isControl) {
                    val msgType = readU16(pkt.payload, 0)
                    when (msgType) {
                        SSTP_MSG_ECHO_REQUEST -> sendSstpControl(dataOut, SSTP_MSG_ECHO_RESPONSE, byteArrayOf())
                        SSTP_MSG_CALL_ABORT, SSTP_MSG_CALL_DISCONNECT -> {
                            throw IllegalStateException("Server terminated SSTP during negotiation (msgType=0x${msgType.toString(16)})")
                        }
                    }
                    continue
                }

                val frame = parsePppFrame(pkt.payload) ?: continue
                when (frame.proto) {
                    PPP_LCP -> {
                        val code = frame.data[0].toInt() and 0xFF
                        val id = frame.data[1].toInt() and 0xFF
                        val len = readU16(frame.data, 2)
                        val body = frame.data.copyOfRange(4, minOf(len, frame.data.size))
                        when (code) {
                            CODE_CONF_REQ -> {
                                val ackOpts = ByteArrayOutputStream()
                                val rejOpts = ByteArrayOutputStream()
                                val nakOpts = ByteArrayOutputStream()
                                var pos = 0
                                while (pos + 2 <= body.size) {
                                    val optType = body[pos].toInt() and 0xFF
                                    val optLen = body[pos + 1].toInt() and 0xFF
                                    if (optLen < 2 || pos + optLen > body.size) break
                                    val opt = body.copyOfRange(pos, pos + optLen)
                                    when (optType) {
                                        LCP_OPT_MRU -> {
                                            if (optLen == 4) {
                                                val peerMru = readU16(opt, 2)
                                                negotiatedMru = peerMru.coerceIn(1200, DEFAULT_MRU)
                                            }
                                            ackOpts.write(opt)
                                        }
                                        LCP_OPT_MAGIC -> ackOpts.write(opt)
                                        LCP_OPT_AUTH -> {
                                            val reqAuth = if (optLen >= 4) readU16(opt, 2) else 0
                                            if (reqAuth == PPP_PAP) {
                                                authProto = PPP_PAP
                                                ackOpts.write(opt)
                                            } else if (reqAuth == PPP_CHAP && optLen >= 5 && (opt[4].toInt() and 0xFF) == 0x81) {
                                                authProto = PPP_CHAP
                                                ackOpts.write(opt)
                                            } else {
                                                // Ask server to use MS-CHAPv2 or PAP
                                                nakOpts.write(byteArrayOf(LCP_OPT_AUTH.toByte(), 4, 0xC0.toByte(), 0x23.toByte()))
                                            }
                                        }
                                        else -> rejOpts.write(opt)
                                    }
                                    pos += optLen
                                }
                                when {
                                    rejOpts.size() > 0 -> {
                                        emitLog("LCP -> Conf-Reject (id=$id, len=${rejOpts.size()})", false)
                                        sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_CONF_REJ, id, rejOpts.toByteArray()))
                                    }
                                    nakOpts.size() > 0 -> {
                                        emitLog("LCP -> Conf-Nak (id=$id, len=${nakOpts.size()})", false)
                                        sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_CONF_NAK, id, nakOpts.toByteArray()))
                                    }
                                    else -> {
                                        emitLog("LCP -> Conf-Ack (id=$id, auth=0x${authProto.toString(16)})", false)
                                        sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_CONF_ACK, id, ackOpts.toByteArray()))
                                        peerLcpDone = true
                                    }
                                }
                            }
                            CODE_CONF_ACK -> {
                                localLcpDone = true
                                emitLog("LCP <- Conf-Ack (localLcpDone=true, peerLcpDone=$peerLcpDone, auth=0x${authProto.toString(16)})", false)
                            }
                            CODE_CONF_REJ -> {
                                var pos = 0
                                while (pos + 2 <= body.size) {
                                    val optType = body[pos].toInt() and 0xFF
                                    val optLen = body[pos + 1].toInt() and 0xFF
                                    if (optLen < 2 || pos + optLen > body.size) break
                                    when (optType) {
                                        LCP_OPT_MRU -> includeMru = false
                                        LCP_OPT_MAGIC -> includeMagic = false
                                    }
                                    emitLog("LCP <- Conf-Reject opt=$optType", false)
                                    pos += optLen
                                }
                                sendLcpConfReq()
                            }
                            CODE_CONF_NAK -> {
                                var pos = 0
                                while (pos + 2 <= body.size) {
                                    val optType = body[pos].toInt() and 0xFF
                                    val optLen = body[pos + 1].toInt() and 0xFF
                                    if (optLen < 2 || pos + optLen > body.size) break
                                    if (optType == LCP_OPT_MRU && optLen == 4) {
                                        negotiatedMru = readU16(body, pos + 2).coerceIn(1200, DEFAULT_MRU)
                                    }
                                    pos += optLen
                                }
                                sendLcpConfReq()
                            }
                            CODE_ECHO_REQ -> {
                                val reply = ByteArray(maxOf(4, body.size))
                                System.arraycopy(localMagic, 0, reply, 0, 4)
                                if (body.size > 4) System.arraycopy(body, 4, reply, 4, body.size - 4)
                                sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_ECHO_REPLY, id, reply))
                            }
                            CODE_TERM_REQ -> {
                                sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_TERM_ACK, id, byteArrayOf()))
                                throw IllegalStateException("Server sent LCP Terminate-Request")
                            }
                        }

                        if (localLcpDone && peerLcpDone && !authDone && authProto == PPP_PAP) {
                            emitLog("Authenticating via PAP (user=$username)...", false)
                            val userBytes = username.toByteArray(Charsets.UTF_8)
                            val passBytes = password.toByteArray(Charsets.UTF_8)
                            val papPayload = ByteArrayOutputStream().apply {
                                write(userBytes.size); write(userBytes)
                                write(passBytes.size); write(passBytes)
                            }.toByteArray()
                            sendPppFrame(dataOut, PPP_PAP, buildPppControl(1, authId++, papPayload))
                        }
                    }

                    PPP_PAP -> {
                        val code = frame.data[0].toInt() and 0xFF
                        if (code == 2) { // Authenticate-Ack
                            authDone = true
                            hlak = ByteArray(32)
                            emitLog("✓ PAP authentication succeeded", false)
                            maybeSendCallConnectedAndIpcp()
                        } else if (code == 3) { // Authenticate-Nak
                            throw IllegalStateException("PAP authentication rejected by server")
                        }
                    }

                    PPP_CHAP -> {
                        val code = frame.data[0].toInt() and 0xFF
                        val id = frame.data[1].toInt() and 0xFF
                        val len = readU16(frame.data, 2)
                        val body = frame.data.copyOfRange(4, minOf(len, frame.data.size))
                        when (code) {
                            CHAP_CHALLENGE -> {
                                if (body.isEmpty()) continue
                                val valSize = body[0].toInt() and 0xFF
                                if (valSize < 16 || body.size < 1 + valSize) continue
                                val authChallenge = body.copyOfRange(1, 1 + valSize)
                                val peerChallenge = ByteArray(16).apply { random.nextBytes(this) }
                                val res = MsChapV2.generateNtResponseAndHlak(authChallenge, peerChallenge, username, password)
                                hlak = res.hlak
                                val value = ByteArray(49)
                                System.arraycopy(peerChallenge, 0, value, 0, 16)
                                System.arraycopy(res.ntResponse, 0, value, 24, 24)
                                val nameBytes = username.toByteArray(Charsets.UTF_8)
                                val chapResp = ByteArrayOutputStream().apply {
                                    write(value.size)
                                    write(value)
                                    write(nameBytes)
                                }.toByteArray()
                                sendPppFrame(dataOut, PPP_CHAP, buildPppControl(CHAP_RESPONSE, id, chapResp))
                                emitLog("Authenticating via MS-CHAPv2 (user=$username)...", false)
                            }
                            CHAP_SUCCESS -> {
                                authDone = true
                                emitLog("✓ MS-CHAPv2 authentication succeeded", false)
                                maybeSendCallConnectedAndIpcp()
                            }
                            CHAP_FAILURE -> {
                                val msg = body.toString(Charsets.UTF_8)
                                throw IllegalStateException("MS-CHAPv2 authentication failed: $msg")
                            }
                        }
                    }

                    PPP_IPCP -> {
                        val code = frame.data[0].toInt() and 0xFF
                        val id = frame.data[1].toInt() and 0xFF
                        val len = readU16(frame.data, 2)
                        val body = frame.data.copyOfRange(4, minOf(len, frame.data.size))
                        when (code) {
                            CODE_CONF_REQ -> {
                                // Ack peer IPCP request (server's gateway IP)
                                sendPppFrame(dataOut, PPP_IPCP, buildPppControl(CODE_CONF_ACK, id, body))
                                peerIpcpDone = true
                            }
                            CODE_CONF_NAK -> {
                                var pos = 0
                                while (pos + 2 <= body.size) {
                                    val optType = body[pos].toInt() and 0xFF
                                    val optLen = body[pos + 1].toInt() and 0xFF
                                    if (optLen < 2 || pos + optLen > body.size) break
                                    if (optLen == 6) {
                                        val ipBytes = body.copyOfRange(pos + 2, pos + 6)
                                        when (optType) {
                                            IPCP_OPT_IP -> assignedIp = ipBytes
                                            IPCP_OPT_DNS1 -> dns1 = ipBytes
                                            IPCP_OPT_DNS2 -> dns2 = ipBytes
                                        }
                                    }
                                    pos += optLen
                                }
                                sendIpcpConfReq()
                            }
                            CODE_CONF_REJ -> {
                                // Retry with IP only
                                val opts = ByteArrayOutputStream()
                                opts.write(IPCP_OPT_IP); opts.write(6); opts.write(assignedIp)
                                sendPppFrame(dataOut, PPP_IPCP, buildPppControl(CODE_CONF_REQ, ipcpId++, opts.toByteArray()))
                            }
                            CODE_CONF_ACK -> {
                                var pos = 0
                                while (pos + 2 <= body.size) {
                                    val optType = body[pos].toInt() and 0xFF
                                    val optLen = body[pos + 1].toInt() and 0xFF
                                    if (optLen < 2 || pos + optLen > body.size) break
                                    if (optLen == 6) {
                                        val ipBytes = body.copyOfRange(pos + 2, pos + 6)
                                        when (optType) {
                                            IPCP_OPT_IP -> assignedIp = ipBytes
                                            IPCP_OPT_DNS1 -> dns1 = ipBytes
                                            IPCP_OPT_DNS2 -> dns2 = ipBytes
                                        }
                                    }
                                    pos += optLen
                                }
                                localIpcpDone = true
                            }
                        }
                    }

                    PPP_IPV6CP, PPP_CCP -> {
                        // Reject unsupported NCP protocols cleanly so server does not stall
                        val rejPayload = ByteArray(2 + frame.data.size)
                        rejPayload[0] = ((frame.proto ushr 8) and 0xFF).toByte()
                        rejPayload[1] = (frame.proto and 0xFF).toByte()
                        System.arraycopy(frame.data, 0, rejPayload, 2, frame.data.size)
                        sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_PROTO_REJ, lcpId++, rejPayload))
                    }
                }
            }

            val ipStr = formatIpv4(assignedIp)
            val dnsList = buildList {
                if (dns1.any { it != 0.toByte() }) add(formatIpv4(dns1))
                if (dns2.any { it != 0.toByte() }) add(formatIpv4(dns2))
                if (isEmpty()) {
                    add("8.8.8.8")
                    add("1.1.1.1")
                }
            }
            emitLog("✓ IPCP assigned IP=$ipStr DNS=${dnsList.joinToString(", ")} MTU=$negotiatedMru", false)

            // 4. Establish Android TUN interface with real assigned IP/DNS/MTU
            val tunnelConfig = TunnelConfig(
                localIpv4 = ipStr,
                prefixLength = 32,
                dnsServers = dnsList,
                mtu = negotiatedMru
            )
            tunFd = onTunnelReady(tunnelConfig)
                ?: throw IllegalStateException("Android VpnService failed to establish TUN interface")

            // 5. Bidirectional IPv4 packet forwarding
            val tunInput = FileInputStream(tunFd)
            val tunOutput = FileOutputStream(tunFd)
            var rxBytes = 0L
            var txBytes = 0L
            var lastRx = 0L
            var lastTx = 0L
            val startTime = System.currentTimeMillis()
            var lastStatTime = startTime

            outgoingThread = Thread({
                val buf = ByteArray(32767)
                try {
                    while (isRunning.get() && !Thread.interrupted()) {
                        val len = tunInput.read(buf)
                        if (len <= 0) continue
                        // Drop non-IPv4 packets (e.g. IPv6) cleanly
                        if (((buf[0].toInt() and 0xF0) ushr 4) != 4) continue
                        sendPppFrame(dataOut, PPP_IP, buf, 0, len)
                        txBytes += len
                    }
                } catch (_: Exception) {}
            }, "sstp-tun-out").apply {
                isDaemon = true
                start()
            }

            ssl.soTimeout = 30000
            while (isRunning.get() && isActive) {
                val pkt = try {
                    readSstpPacket(dataIn)
                } catch (_: SocketTimeoutException) {
                    sendSstpControl(dataOut, SSTP_MSG_ECHO_REQUEST, byteArrayOf())
                    continue
                } ?: break

                if (pkt.isControl) {
                    val msgType = readU16(pkt.payload, 0)
                    when (msgType) {
                        SSTP_MSG_ECHO_REQUEST -> sendSstpControl(dataOut, SSTP_MSG_ECHO_RESPONSE, byteArrayOf())
                        SSTP_MSG_CALL_DISCONNECT -> {
                            sendSstpControl(dataOut, SSTP_MSG_CALL_DISCONNECT_ACK, byteArrayOf())
                            emitLog("Server requested SSTP disconnect", false)
                            break
                        }
                        SSTP_MSG_CALL_ABORT -> {
                            emitLog("Server aborted SSTP tunnel", true)
                            break
                        }
                    }
                } else {
                    val frame = parsePppFrame(pkt.payload) ?: continue
                    when (frame.proto) {
                        PPP_IP -> {
                            tunOutput.write(frame.data)
                            rxBytes += frame.data.size
                        }
                        PPP_LCP -> {
                            val code = frame.data[0].toInt() and 0xFF
                            val id = frame.data[1].toInt() and 0xFF
                            if (code == CODE_ECHO_REQ) {
                                val reply = ByteArray(maxOf(4, frame.data.size - 4))
                                System.arraycopy(localMagic, 0, reply, 0, 4)
                                if (frame.data.size > 8) {
                                    System.arraycopy(frame.data, 8, reply, 4, frame.data.size - 8)
                                }
                                sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_ECHO_REPLY, id, reply))
                            } else if (code == CODE_TERM_REQ) {
                                sendPppFrame(dataOut, PPP_LCP, buildPppControl(CODE_TERM_ACK, id, byteArrayOf()))
                                emitLog("Server sent LCP Terminate-Request", false)
                                break
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastStatTime >= 500L) {
                    val dt = ((now - lastStatTime) / 1000.0).coerceAtLeast(0.5)
                    EventBus.updateTrafficStats(
                        TrafficStats(
                            rxBytes = rxBytes,
                            txBytes = txBytes,
                            rxSpeedBps = ((rxBytes - lastRx) / dt).toLong(),
                            txSpeedBps = ((txBytes - lastTx) / dt).toLong(),
                            connectedSeconds = (now - startTime) / 1000L
                        )
                    )
                    lastRx = rxBytes
                    lastTx = txBytes
                    lastStatTime = now
                }
            }
        } catch (e: CancellationException) {
            emitLog("MS-SSTP cancelled by user.", false)
            throw e
        } catch (e: Exception) {
            if (isRunning.get()) {
                emitLog("MS-SSTP error: ${e.message}", true)
                throw e
            }
        } finally {
            outgoingThread?.interrupt()
            disconnect()
        }
    }

    override fun disconnect() {
        isRunning.set(false)
        try {
            sslSocket?.close()
        } catch (_: Exception) {}
        sslSocket = null
    }

    // ---- Low-level SSTP & PPP helpers ------------------------------------

    private class SstpPacket(val isControl: Boolean, val payload: ByteArray)
    private class PppFrame(val proto: Int, val data: ByteArray)

    private fun readHttpHeaders(dataIn: DataInputStream): String {
        val sb = StringBuilder()
        while (sb.length < 16384) {
            val b = dataIn.read()
            if (b == -1) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        return sb.toString()
    }

    private fun readSstpPacket(dataIn: DataInputStream): SstpPacket? {
        val b0 = dataIn.read()
        if (b0 == -1) return null
        if (b0 != SSTP_VERSION) {
            throw IllegalStateException("Unexpected SSTP version byte: 0x${b0.toString(16)}")
        }
        val b1 = dataIn.readUnsignedByte()
        val lenHi = dataIn.readUnsignedByte() and 0x0F
        val lenLo = dataIn.readUnsignedByte()
        val totalLen = (lenHi shl 8) or lenLo
        if (totalLen < 4 || totalLen > 4096) {
            throw IllegalStateException("Invalid SSTP packet length: $totalLen")
        }
        val payload = ByteArray(totalLen - 4)
        dataIn.readFully(payload)
        return SstpPacket(isControl = (b1 and 0x01) != 0, payload = payload)
    }

    private fun sendSstpControl(dataOut: DataOutputStream, msgType: Int, attrs: ByteArray) {
        val totalLen = 8 + attrs.size
        val numAttrs = if (attrs.isEmpty()) 0 else 1
        val pkt = ByteArray(totalLen)
        pkt[0] = SSTP_VERSION.toByte()
        pkt[1] = 0x01
        pkt[2] = ((totalLen ushr 8) and 0x0F).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[4] = ((msgType ushr 8) and 0xFF).toByte()
        pkt[5] = (msgType and 0xFF).toByte()
        pkt[6] = ((numAttrs ushr 8) and 0xFF).toByte()
        pkt[7] = (numAttrs and 0xFF).toByte()
        if (attrs.isNotEmpty()) {
            System.arraycopy(attrs, 0, pkt, 8, attrs.size)
        }
        synchronized(writeLock) {
            dataOut.write(pkt)
            dataOut.flush()
        }
    }

    private fun buildCallConnectRequestAttrs(): ByteArray {
        return byteArrayOf(
            0x00,                                        // Reserved
            SSTP_ATTRIB_ENCAPSULATED_PROTOCOL_ID.toByte(),
            0x00, 0x06,                                  // Length = 6
            0x00, 0x01                                   // PPP = 0x0001
        )
    }

    private fun buildCallConnectedMsg(
        hashProtocol: Int,
        nonce: ByteArray,
        serverCertDer: ByteArray,
        hlak: ByteArray
    ): ByteArray {
        // Total length: 8 (header) + 104 (Crypto Binding attribute) = 112 bytes
        val msg = ByteArray(112)
        msg[0] = SSTP_VERSION.toByte()
        msg[1] = 0x01
        msg[2] = 0x00
        msg[3] = 112.toByte()
        msg[4] = 0x00
        msg[5] = SSTP_MSG_CALL_CONNECTED.toByte()
        msg[6] = 0x00
        msg[7] = 0x01 // 1 attribute

        // Crypto Binding Attribute (offset 8, length 104)
        msg[8] = 0x00 // Reserved
        msg[9] = SSTP_ATTRIB_CRYPTO_BINDING.toByte()
        msg[10] = 0x00
        msg[11] = 104.toByte()
        msg[15] = hashProtocol.toByte() // Byte 3 of reserved+hashProto
        // Nonce (32 bytes at offset 16..47)
        System.arraycopy(nonce, 0, msg, 16, minOf(32, nonce.size))

        val digestAlg = if (hashProtocol == CERT_HASH_PROTOCOL_SHA256) "SHA-256" else "SHA-1"
        val hmacAlg = if (hashProtocol == CERT_HASH_PROTOCOL_SHA256) "HmacSHA256" else "HmacSHA1"
        val certHash = MessageDigest.getInstance(digestAlg).digest(serverCertDer)
        // Cert hash field (32 bytes zero-padded at offset 48..79)
        System.arraycopy(certHash, 0, msg, 48, minOf(32, certHash.size))

        // CompoundMAC (32 bytes at offset 80..111) is zeroed during computation
        val cmkSeed = "SSTP inner method derived CMK".toByteArray(Charsets.US_ASCII)
        val cmkInput = ByteArray(cmkSeed.size + 3)
        System.arraycopy(cmkSeed, 0, cmkInput, 0, cmkSeed.size)
        val digestLen = if (hashProtocol == CERT_HASH_PROTOCOL_SHA256) 32 else 20
        cmkInput[cmkSeed.size] = digestLen.toByte()
        cmkInput[cmkSeed.size + 1] = 0x00
        cmkInput[cmkSeed.size + 2] = 0x01

        val cmkMac = Mac.getInstance(hmacAlg)
        cmkMac.init(SecretKeySpec(hlak, hmacAlg))
        val cmk = cmkMac.doFinal(cmkInput)

        val compoundMac = Mac.getInstance(hmacAlg)
        compoundMac.init(SecretKeySpec(cmk, hmacAlg))
        val compound = compoundMac.doFinal(msg)
        System.arraycopy(compound, 0, msg, 80, minOf(32, compound.size))
        return msg
    }

    private fun parseControlAttributes(payload: ByteArray): Map<Int, ByteArray> {
        val result = mutableMapOf<Int, ByteArray>()
        if (payload.size < 4) return result
        val numAttrs = readU16(payload, 2)
        var pos = 4
        for (i in 0 until numAttrs) {
            if (pos + 4 > payload.size) break
            val attrId = payload[pos + 1].toInt() and 0xFF
            val attrLen = readU16(payload, pos + 2)
            if (attrLen < 4 || pos + attrLen > payload.size) break
            result[attrId] = payload.copyOfRange(pos + 4, pos + attrLen)
            pos += attrLen
        }
        return result
    }

    private fun sendPppFrame(
        dataOut: DataOutputStream,
        proto: Int,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size
    ) {
        val pppLen = 4 + length // FF 03 + 2-byte proto + data
        val totalLen = 4 + pppLen
        val pkt = ByteArray(totalLen)
        pkt[0] = SSTP_VERSION.toByte()
        pkt[1] = 0x00
        pkt[2] = ((totalLen ushr 8) and 0x0F).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[4] = 0xFF.toByte()
        pkt[5] = 0x03
        pkt[6] = ((proto ushr 8) and 0xFF).toByte()
        pkt[7] = (proto and 0xFF).toByte()
        System.arraycopy(data, offset, pkt, 8, length)
        synchronized(writeLock) {
            dataOut.write(pkt)
            dataOut.flush()
        }
    }

    private fun parsePppFrame(payload: ByteArray): PppFrame? {
        if (payload.isEmpty()) return null
        var pos = 0
        if (payload.size >= 2 && payload[0] == 0xFF.toByte() && payload[1] == 0x03.toByte()) {
            pos = 2
        }
        if (pos >= payload.size) return null
        val proto: Int
        if ((payload[pos].toInt() and 0x01) != 0) {
            // 1-byte compressed protocol
            proto = payload[pos].toInt() and 0xFF
            pos += 1
        } else {
            if (pos + 2 > payload.size) return null
            proto = readU16(payload, pos)
            pos += 2
        }
        return PppFrame(proto, payload.copyOfRange(pos, payload.size))
    }

    private fun buildPppControl(code: Int, id: Int, body: ByteArray): ByteArray {
        val len = 4 + body.size
        val out = ByteArray(len)
        out[0] = code.toByte()
        out[1] = id.toByte()
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        if (body.isNotEmpty()) {
            System.arraycopy(body, 0, out, 4, body.size)
        }
        return out
    }

    private fun readU16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun formatIpv4(bytes: ByteArray): String {
        return bytes.joinToString(".") { (it.toInt() and 0xFF).toString() }
    }

    private fun isIpv4Literal(host: String): Boolean {
        val parts = host.split(".")
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }
}
