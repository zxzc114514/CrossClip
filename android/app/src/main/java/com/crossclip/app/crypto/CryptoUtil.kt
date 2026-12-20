package com.crossclip.app.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object CryptoUtil {

    val HKDF_SALT: ByteArray = "CrossClip-v2-HKDF-Salt".toByteArray(Charsets.UTF_8)
    val DOMAIN_AUTH: ByteArray = "crossclip-v2-auth".toByteArray(Charsets.UTF_8)
    val DOMAIN_CLIP: ByteArray = "crossclip-v2-clip".toByteArray(Charsets.UTF_8)
    val DOMAIN_RESP: ByteArray = "crossclip-v2-resp".toByteArray(Charsets.UTF_8)

    /** 端点绑定 AAD，彻底阻断 /heartbeat、/auth、/events 跨端点重放 */
    val AAD_AUTH_HANDSHAKE: ByteArray = "crossclip:v2:auth:POST:/auth".toByteArray(Charsets.UTF_8)
    val AAD_AUTH_HEARTBEAT: ByteArray = "crossclip:v2:auth:POST:/heartbeat".toByteArray(Charsets.UTF_8)
    val AAD_AUTH_EVENTS: ByteArray = "crossclip:v2:auth:GET:/events".toByteArray(Charsets.UTF_8)
    val AAD_RESP: ByteArray = "crossclip:v2:resp".toByteArray(Charsets.UTF_8)

    private val secureRandom = SecureRandom()

    fun clipAad(senderId: String): ByteArray =
        "crossclip:v2:clip:${senderId.trim()}".toByteArray(Charsets.UTF_8)

    /** 下行 SSE 帧将 seq 绑定入 AAD，杜绝外层 seq 篡改锁死客户端 */
    fun sseClipAad(senderId: String, seq: Long): ByteArray =
        "crossclip:v2:sse:${senderId.trim()}:$seq".toByteArray(Charsets.UTF_8)

    fun computeHash(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(text.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }

    fun generateIpcToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    /** 严格校验 43 字符无填充 Base64URL（对应精确 32 字节），与 Rust 行为 100% 对齐 */
    fun decodeMasterKey(keyB64Url: String): ByteArray {
        val trimmed = keyB64Url.trim()
        require(trimmed.length == 43) { "Master key must be 43-char base64url" }
        val decoded = decodeBase64UrlNoPadStrict(trimmed)
        require(decoded.size == 32) { "Master key must be 32 bytes, got ${decoded.size}" }
        return decoded
    }

    fun isValidMasterKey(keyB64Url: String?): Boolean {
        if (keyB64Url.isNullOrBlank()) return false
        return try {
            decodeMasterKey(keyB64Url)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun keyFingerprint(keyB64Url: String): String {
        return try {
            val bytes = decodeMasterKey(keyB64Url)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            "%02X%02X-%02X".format(digest[0], digest[1], digest[2])
        } catch (_: Exception) {
            "INVALID"
        }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun hkdfSha25632(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val expandInput = ByteArray(info.size + 1)
        System.arraycopy(info, 0, expandInput, 0, info.size)
        expandInput[info.size] = 0x01
        return hmacSha256(prk, expandInput)
    }

    fun deriveSubkey(masterKeyB64Url: String, domainInfo: ByteArray): ByteArray {
        val master = decodeMasterKey(masterKeyB64Url)
        return hkdfSha25632(master, HKDF_SALT, domainInfo)
    }

    fun encryptWithDomain(
        plaintext: String,
        masterKeyB64Url: String,
        domainInfo: ByteArray,
        aad: ByteArray
    ): String {
        val subkey = deriveSubkey(masterKeyB64Url, domainInfo)
        val secretKey = SecretKeySpec(subkey, "AES")
        val iv = ByteArray(12)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, spec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }

        val ciphertextAndTag = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val payload = ByteArray(iv.size + ciphertextAndTag.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(ciphertextAndTag, 0, payload, iv.size, ciphertextAndTag.size)

        return encodeBase64Standard(payload)
    }

    fun decryptWithDomain(
        encryptedB64: String,
        masterKeyB64Url: String,
        domainInfo: ByteArray,
        aad: ByteArray
    ): String {
        val payload = decodeBase64Standard(encryptedB64.trim())
        if (payload.size < 28) {
            throw IllegalArgumentException("Ciphertext too short")
        }

        val iv = payload.copyOfRange(0, 12)
        val ciphertextAndTag = payload.copyOfRange(12, payload.size)

        val subkey = deriveSubkey(masterKeyB64Url, domainInfo)
        val secretKey = SecretKeySpec(subkey, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }

        val decrypted = cipher.doFinal(ciphertextAndTag)
        return String(decrypted, Charsets.UTF_8)
    }

    private const val STD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encodeBase64Standard(input: ByteArray): String = encodeBase64(input, STD_ALPHABET, pad = true)

    fun encodeBase64UrlNoPad(input: ByteArray): String = encodeBase64(input, URL_ALPHABET, pad = false)

    fun decodeBase64Standard(input: String): ByteArray = decodeBase64(input.filter { !it.isWhitespace() }, urlSafe = false, allowPad = true)

    fun decodeBase64UrlNoPadStrict(input: String): ByteArray {
        require(!input.contains('=') && input.none { it.isWhitespace() }) { "Strict base64url no padding required" }
        return decodeBase64(input, urlSafe = true, allowPad = false)
    }

    private fun encodeBase64(data: ByteArray, alphabet: String, pad: Boolean): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0

            out.append(alphabet[b0 ushr 2])
            out.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (has1) {
                out.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            } else if (pad) {
                out.append('=')
            }
            if (has2) {
                out.append(alphabet[b2 and 0x3F])
            } else if (pad) {
                out.append('=')
            }
            i += 3
        }
        return out.toString()
    }

    private fun decodeBase64(raw: String, urlSafe: Boolean, allowPad: Boolean): ByteArray {
        val withoutPad = if (allowPad) raw.trimEnd('=') else raw
        if (withoutPad.length % 4 == 1) {
            throw IllegalArgumentException("Invalid base64 length")
        }
        val out = ByteArray((withoutPad.length * 3) / 4)
        var outIdx = 0
        var i = 0
        while (i < withoutPad.length) {
            val c0 = decodeChar(withoutPad[i], urlSafe)
            val c1 = decodeChar(withoutPad[i + 1], urlSafe)
            val has2 = i + 2 < withoutPad.length
            val has3 = i + 3 < withoutPad.length
            val c2 = if (has2) decodeChar(withoutPad[i + 2], urlSafe) else 0
            val c3 = if (has3) decodeChar(withoutPad[i + 3], urlSafe) else 0

            out[outIdx++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (has2) {
                out[outIdx++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
            }
            if (has3) {
                out[outIdx++] = (((c2 and 0x03) shl 6) or c3).toByte()
            }
            i += 4
        }
        return if (outIdx == out.size) out else out.copyOf(outIdx)
    }

    private fun decodeChar(ch: Char, urlSafe: Boolean): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> if (!urlSafe) 62 else throw IllegalArgumentException("Unexpected '+' in base64url")
        '/' -> if (!urlSafe) 63 else throw IllegalArgumentException("Unexpected '/' in base64url")
        '-' -> if (urlSafe) 62 else throw IllegalArgumentException("Unexpected '-' in base64")
        '_' -> if (urlSafe) 63 else throw IllegalArgumentException("Unexpected '_' in base64")
        else -> throw IllegalArgumentException("Invalid base64 char: $ch")
    }
}
