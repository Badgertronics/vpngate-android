package com.vpngate.client.protocol

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin RFC 2759 (MS-CHAPv2) and RFC 3079 (MPPE key derivation) helper.
 * Used by [SstpEngine] to authenticate against VPN Gate / SoftEther SSTP servers
 * and derive the 32-byte HLAK for the SSTP Crypto Binding attribute.
 */
object MsChapV2 {

    data class ChallengeResult(
        val ntResponse: ByteArray,
        val hlak: ByteArray
    )

    private val MAGIC1 = byteArrayOf(
        0x54, 0x68, 0x69, 0x73, 0x20, 0x69, 0x73, 0x20, 0x74,
        0x68, 0x65, 0x20, 0x4D, 0x50, 0x50, 0x45, 0x20, 0x4D,
        0x61, 0x73, 0x74, 0x65, 0x72, 0x20, 0x4B, 0x65, 0x79
    )

    private val MAGIC2 = byteArrayOf(
        0x4F, 0x6E, 0x20, 0x74, 0x68, 0x65, 0x20, 0x63, 0x6C, 0x69,
        0x65, 0x6E, 0x74, 0x20, 0x73, 0x69, 0x64, 0x65, 0x2C, 0x20,
        0x74, 0x68, 0x69, 0x73, 0x20, 0x69, 0x73, 0x20, 0x74, 0x68,
        0x65, 0x20, 0x73, 0x65, 0x6E, 0x64, 0x20, 0x6B, 0x65, 0x79,
        0x3B, 0x20, 0x6F, 0x6E, 0x20, 0x74, 0x68, 0x65, 0x20, 0x73,
        0x65, 0x72, 0x76, 0x65, 0x72, 0x20, 0x73, 0x69, 0x64, 0x65,
        0x2C, 0x20, 0x69, 0x74, 0x20, 0x69, 0x73, 0x20, 0x74, 0x68,
        0x65, 0x20, 0x72, 0x65, 0x63, 0x65, 0x69, 0x76, 0x65, 0x20,
        0x6B, 0x65, 0x79, 0x2E
    )

    private val MAGIC3 = byteArrayOf(
        0x4F, 0x6E, 0x20, 0x74, 0x68, 0x65, 0x20, 0x63, 0x6C, 0x69,
        0x65, 0x6E, 0x74, 0x20, 0x73, 0x69, 0x64, 0x65, 0x2C, 0x20,
        0x74, 0x68, 0x69, 0x73, 0x20, 0x69, 0x73, 0x20, 0x74, 0x68,
        0x65, 0x20, 0x72, 0x65, 0x63, 0x65, 0x69, 0x76, 0x65, 0x20,
        0x6B, 0x65, 0x79, 0x3B, 0x20, 0x6F, 0x6E, 0x20, 0x74, 0x68,
        0x65, 0x20, 0x73, 0x65, 0x72, 0x76, 0x65, 0x72, 0x20, 0x73,
        0x69, 0x64, 0x65, 0x2C, 0x20, 0x69, 0x74, 0x20, 0x69, 0x73,
        0x20, 0x74, 0x68, 0x65, 0x20, 0x73, 0x65, 0x6E, 0x64, 0x20,
        0x6B, 0x65, 0x79, 0x2E
    )

    private val SHSPAD1 = ByteArray(40) { 0x00 }
    private val SHSPAD2 = ByteArray(40) { 0xF2.toByte() }

    fun generateNtResponseAndHlak(
        authenticatorChallenge: ByteArray,
        peerChallenge: ByteArray,
        userName: String,
        password: String
    ): ChallengeResult {
        val challenge = challengeHash(peerChallenge, authenticatorChallenge, userName)
        val passwordHash = ntPasswordHash(password)
        val ntResponse = challengeResponse(challenge, passwordHash)

        // RFC 3079 + MS-SSTP 3.2.5.2 HLAK = (MPPE-Send-Key || MPPE-Recv-Key)
        val passwordHashHash = md4(passwordHash)
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(passwordHashHash)
        sha1.update(ntResponse)
        sha1.update(MAGIC1)
        val masterKey = sha1.digest().copyOf(16)

        val sendKey = getAsymmetricStartKey(masterKey, isSend = true)
        val recvKey = getAsymmetricStartKey(masterKey, isSend = false)
        // Server side perspective in MS-SSTP CompoundMAC uses (serverSend || serverRecv) = (clientRecv || clientSend)
        val hlak = ByteArray(32)
        System.arraycopy(recvKey, 0, hlak, 0, 16)
        System.arraycopy(sendKey, 0, hlak, 16, 16)

        return ChallengeResult(ntResponse = ntResponse, hlak = hlak)
    }

    private fun getAsymmetricStartKey(masterKey: ByteArray, isSend: Boolean): ByteArray {
        val magic = if (isSend) MAGIC2 else MAGIC3
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(masterKey)
        sha1.update(SHSPAD1)
        sha1.update(magic)
        sha1.update(SHSPAD2)
        return sha1.digest().copyOf(16)
    }

    private fun challengeHash(
        peerChallenge: ByteArray,
        authenticatorChallenge: ByteArray,
        userName: String
    ): ByteArray {
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(peerChallenge)
        sha1.update(authenticatorChallenge)
        sha1.update(userName.toByteArray(Charsets.UTF_8))
        return sha1.digest().copyOf(8)
    }

    private fun ntPasswordHash(password: String): ByteArray {
        val utf16le = password.toByteArray(Charsets.UTF_16LE)
        return md4(utf16le)
    }

    private fun challengeResponse(challenge: ByteArray, passwordHash: ByteArray): ByteArray {
        val padded = ByteArray(21)
        System.arraycopy(passwordHash, 0, padded, 0, minOf(16, passwordHash.size))

        val out = ByteArray(24)
        System.arraycopy(desEncrypt(challenge, expandDesKey(padded, 0)), 0, out, 0, 8)
        System.arraycopy(desEncrypt(challenge, expandDesKey(padded, 7)), 0, out, 8, 8)
        System.arraycopy(desEncrypt(challenge, expandDesKey(padded, 14)), 0, out, 16, 8)
        return out
    }

    private fun expandDesKey(input: ByteArray, offset: Int): ByteArray {
        val k = ByteArray(8)
        k[0] = (input[offset].toInt() and 0xFE).toByte()
        k[1] = (((input[offset].toInt() shl 7) and 0x80) or ((input[offset + 1].toInt() and 0xFF) ushr 1)).toByte()
        k[2] = (((input[offset + 1].toInt() shl 6) and 0xC0) or ((input[offset + 2].toInt() and 0xFF) ushr 2)).toByte()
        k[3] = (((input[offset + 2].toInt() shl 5) and 0xE0) or ((input[offset + 3].toInt() and 0xFF) ushr 3)).toByte()
        k[4] = (((input[offset + 3].toInt() shl 4) and 0xF0) or ((input[offset + 4].toInt() and 0xFF) ushr 4)).toByte()
        k[5] = (((input[offset + 4].toInt() shl 3) and 0xF8) or ((input[offset + 5].toInt() and 0xFF) ushr 5)).toByte()
        k[6] = (((input[offset + 5].toInt() shl 2) and 0xFC) or ((input[offset + 6].toInt() and 0xFF) ushr 6)).toByte()
        k[7] = ((input[offset + 6].toInt() shl 1) and 0xFE).toByte()
        for (i in 0 until 8) {
            var b = k[i].toInt() and 0xFE
            if (Integer.bitCount(b) % 2 == 0) b = b or 1
            k[i] = b.toByte()
        }
        return k
    }

    private fun desEncrypt(block8: ByteArray, key8: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key8, "DES"))
        return cipher.doFinal(block8, 0, 8)
    }

    /** Minimal RFC 1320 MD4 implementation (since Android/Conscrypt omits MD4). */
    fun md4(message: ByteArray): ByteArray {
        val msgLen = message.size
        val bitLen = msgLen.toLong() * 8L
        val padLen = ((56 - (msgLen + 1) % 64) + 64) % 64
        val buf = ByteArray(msgLen + 1 + padLen + 8)
        System.arraycopy(message, 0, buf, 0, msgLen)
        buf[msgLen] = 0x80.toByte()
        for (i in 0 until 8) {
            buf[buf.size - 8 + i] = ((bitLen ushr (i * 8)) and 0xFF).toByte()
        }

        var a = 0x67452301
        var b = 0xEFCDAB89.toInt()
        var c = 0x98BADCFE.toInt()
        var d = 0x10325476

        val x = IntArray(16)
        var offset = 0
        while (offset < buf.size) {
            for (i in 0 until 16) {
                val j = offset + i * 4
                x[i] = (buf[j].toInt() and 0xFF) or
                    ((buf[j + 1].toInt() and 0xFF) shl 8) or
                    ((buf[j + 2].toInt() and 0xFF) shl 16) or
                    ((buf[j + 3].toInt() and 0xFF) shl 24)
            }
            val aa = a; val bb = b; val cc = c; val dd = d

            fun ff(a: Int, b: Int, c: Int, d: Int, k: Int, s: Int) =
                Integer.rotateLeft(a + ((b and c) or (b.inv() and d)) + x[k], s)
            fun gg(a: Int, b: Int, c: Int, d: Int, k: Int, s: Int) =
                Integer.rotateLeft(a + ((b and c) or (b and d) or (c and d)) + x[k] + 0x5A827999, s)
            fun hh(a: Int, b: Int, c: Int, d: Int, k: Int, s: Int) =
                Integer.rotateLeft(a + (b xor c xor d) + x[k] + 0x6ED9EBA1, s)

            a = ff(a, b, c, d, 0, 3);  d = ff(d, a, b, c, 1, 7);  c = ff(c, d, a, b, 2, 11);  b = ff(b, c, d, a, 3, 19)
            a = ff(a, b, c, d, 4, 3);  d = ff(d, a, b, c, 5, 7);  c = ff(c, d, a, b, 6, 11);  b = ff(b, c, d, a, 7, 19)
            a = ff(a, b, c, d, 8, 3);  d = ff(d, a, b, c, 9, 7);  c = ff(c, d, a, b, 10, 11); b = ff(b, c, d, a, 11, 19)
            a = ff(a, b, c, d, 12, 3); d = ff(d, a, b, c, 13, 7); c = ff(c, d, a, b, 14, 11); b = ff(b, c, d, a, 15, 19)

            a = gg(a, b, c, d, 0, 3);  d = gg(d, a, b, c, 4, 5);  c = gg(c, d, a, b, 8, 9);   b = gg(b, c, d, a, 12, 13)
            a = gg(a, b, c, d, 1, 3);  d = gg(d, a, b, c, 5, 5);  c = gg(c, d, a, b, 9, 9);   b = gg(b, c, d, a, 13, 13)
            a = gg(a, b, c, d, 2, 3);  d = gg(d, a, b, c, 6, 5);  c = gg(c, d, a, b, 10, 9);  b = gg(b, c, d, a, 14, 13)
            a = gg(a, b, c, d, 3, 3);  d = gg(d, a, b, c, 7, 5);  c = gg(c, d, a, b, 11, 9);  b = gg(b, c, d, a, 15, 13)

            a = hh(a, b, c, d, 0, 3);  d = hh(d, a, b, c, 8, 9);  c = hh(c, d, a, b, 4, 11);  b = hh(b, c, d, a, 12, 15)
            a = hh(a, b, c, d, 2, 3);  d = hh(d, a, b, c, 10, 9); c = hh(c, d, a, b, 6, 11);  b = hh(b, c, d, a, 14, 15)
            a = hh(a, b, c, d, 1, 3);  d = hh(d, a, b, c, 9, 9);  c = hh(c, d, a, b, 5, 11);  b = hh(b, c, d, a, 13, 15)
            a = hh(a, b, c, d, 3, 3);  d = hh(d, a, b, c, 11, 9); c = hh(c, d, a, b, 7, 11);  b = hh(b, c, d, a, 15, 15)

            a += aa; b += bb; c += cc; d += dd
            offset += 64
        }

        val out = ByteArray(16)
        val words = intArrayOf(a, b, c, d)
        for (i in 0 until 4) {
            out[i * 4] = (words[i] and 0xFF).toByte()
            out[i * 4 + 1] = ((words[i] ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((words[i] ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((words[i] ushr 24) and 0xFF).toByte()
        }
        return out
    }
}
