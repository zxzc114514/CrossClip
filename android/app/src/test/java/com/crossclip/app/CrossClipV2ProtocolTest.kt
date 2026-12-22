package com.crossclip.app

import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import com.crossclip.app.storage.PairingUriParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CrossClipV2ProtocolTest {

    @Test
    fun rejectsLegacySixDigitPinAndNonStrictBase64Url() {
        assertFalse(CryptoUtil.isValidMasterKey("523451"))
        assertFalse(CryptoUtil.isValidMasterKey("123456"))
        assertFalse(CryptoUtil.isValidMasterKey(""))
        // 带 '=' 填充的应拒绝，严格对齐 Rust URL_SAFE_NO_PAD
        assertFalse(CryptoUtil.isValidMasterKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="))
    }

    @Test
    fun matchesRfc5869AndRustCrossPlatformVector() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = byteArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c
        )
        val info = byteArrayOf(
            0xf0.toByte(), 0xf1.toByte(), 0xf2.toByte(), 0xf3.toByte(), 0xf4.toByte(),
            0xf5.toByte(), 0xf6.toByte(), 0xf7.toByte(), 0xf8.toByte(), 0xf9.toByte()
        )
        val okm = CryptoUtil.hkdfSha25632(ikm, salt, info)
        val hex = okm.joinToString("") { "%02x".format(it) }
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", hex)

        val rawKey = ByteArray(32) { it.toByte() }
        val b64Url = CryptoUtil.encodeBase64UrlNoPad(rawKey)
        assertEquals("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8", b64Url)
        assertTrue(CryptoUtil.isValidMasterKey(b64Url))
        assertEquals("630D-CD", CryptoUtil.keyFingerprint(b64Url))
    }

    @Test
    fun enforcesDomainSeparationEndpointAadAndSseSeqAad() {
        val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

        // 端点 AAD 隔离：/heartbeat 挑战不可用于 /events 或 /auth
        val (hbCipher, _) = HttpUploader.buildAuthCipher(key, CryptoUtil.AAD_AUTH_HEARTBEAT, "dev1", "Phone")
        CryptoUtil.decryptWithDomain(hbCipher, key, CryptoUtil.DOMAIN_AUTH, CryptoUtil.AAD_AUTH_HEARTBEAT)
        try {
            CryptoUtil.decryptWithDomain(hbCipher, key, CryptoUtil.DOMAIN_AUTH, CryptoUtil.AAD_AUTH_EVENTS)
            fail("Cross-endpoint replay must fail")
        } catch (_: Exception) {}

        // SSE 下行 seq AAD 绑定：篡改 seq 必失败
        val sseCipher = CryptoUtil.encryptWithDomain(
            "{\"text\":\"hello\",\"seq\":7}",
            key,
            CryptoUtil.DOMAIN_CLIP,
            CryptoUtil.sseClipAad("win_1", 7L)
        )
        val plain = CryptoUtil.decryptWithDomain(
            sseCipher,
            key,
            CryptoUtil.DOMAIN_CLIP,
            CryptoUtil.sseClipAad("win_1", 7L)
        )
        assertTrue(plain.contains("hello"))
        try {
            CryptoUtil.decryptWithDomain(
                sseCipher,
                key,
                CryptoUtil.DOMAIN_CLIP,
                CryptoUtil.sseClipAad("win_1", 9999L)
            )
            fail("Tampered seq must fail")
        } catch (_: Exception) {}
    }

    @Test
    fun parsesV2PairingUriWithTrailingTextAndEnforcesHttpsRemote() {
        val key = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        val uriWithNotes = "请扫码 crossclip://pair?v=2&k=$key&d=win_7e30&n=%E6%88%91%E7%9A%84%E7%94%B5%E8%84%91&p=18236&r=https%3A%2F%2Fclip.example.com&l=10.0.0.50%2C172.16.3.139 这是我的电脑"
        val parsed = PairingUriParser.parse(uriWithNotes)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.version)
        assertEquals(key, parsed.secretKey)
        assertEquals("win_7e30", parsed.deviceId)
        assertEquals("我的电脑", parsed.deviceName)
        assertEquals(18236, parsed.httpPort)
        assertEquals("https://clip.example.com", parsed.remoteUrl)
        assertEquals(listOf("10.0.0.50", "172.16.3.139"), parsed.lanIps)

        // 拒绝明文 http:// 公网域名
        val insecureUri = "crossclip://pair?v=2&k=$key&d=win_1&n=PC&p=18236&r=http%3A%2F%2Finsecure.example.com"
        val parsedInsecure = PairingUriParser.parse(insecureUri)
        assertNotNull(parsedInsecure)
        assertEquals("", parsedInsecure!!.remoteUrl)

        // 拒绝弱 6 位 PIN
        assertNull(PairingUriParser.parse("crossclip://pair?v=2&k=523451&d=win_1&n=PC&p=18236"))
    }

    @Test
    fun classifiesTailnetAndLanIpv4BoundariesStrictly() {
        // Tailnet 100.64.0.0/10 边界命中，但不扩大 isPrivateLanIpv4
        assertTrue(HttpUploader.isTailnetIp("100.64.0.0"))
        assertTrue(HttpUploader.isTailnetIp("100.64.0.1"))
        assertTrue(HttpUploader.isTailnetIp("100.100.100.200"))
        assertTrue(HttpUploader.isTailnetIp("100.127.255.255"))
        assertFalse(HttpUploader.isPrivateLanIpv4("100.64.0.1"))
        assertTrue(HttpUploader.isLanOrTailnetIpv4("100.64.0.1"))
        assertTrue(HttpUploader.isLanOrTailnetIpv4("100.127.255.254"))

        // 越界与非法格式全部拒绝
        assertFalse(HttpUploader.isTailnetIp("100.63.255.255"))
        assertFalse(HttpUploader.isTailnetIp("100.128.0.0"))
        assertFalse(HttpUploader.isTailnetIp("100.64.0.256"))
        assertFalse(HttpUploader.isTailnetIp("100.064.0.1"))
        assertFalse(HttpUploader.isTailnetIp("100.+64.0.1"))
        assertFalse(HttpUploader.isTailnetIp("100.64.0"))
        assertFalse(HttpUploader.isTailnetIp("100.64.0.1.2"))
        assertFalse(HttpUploader.isTailnetIp("example.com"))
        assertFalse(HttpUploader.isTailnetIp(""))

        // RFC1918 私网保持原语义
        assertTrue(HttpUploader.isPrivateLanIpv4("10.0.0.1"))
        assertTrue(HttpUploader.isPrivateLanIpv4("172.16.0.1"))
        assertTrue(HttpUploader.isPrivateLanIpv4("172.31.255.254"))
        assertTrue(HttpUploader.isPrivateLanIpv4("192.168.1.1"))
        assertFalse(HttpUploader.isTailnetIp("192.168.1.1"))
        assertTrue(HttpUploader.isLanOrTailnetIpv4("192.168.1.1"))
        assertFalse(HttpUploader.isLanOrTailnetIpv4("172.15.255.255"))
        assertFalse(HttpUploader.isLanOrTailnetIpv4("172.32.0.1"))
        assertFalse(HttpUploader.isLanOrTailnetIpv4("8.8.8.8"))

        // URL 规范化：Tailnet 允许 http://，公网与越界地址拒绝明文 http://
        assertEquals("http://100.64.1.2:18236", HttpUploader.normalizeBaseUrl("100.64.1.2"))
        assertEquals("http://100.64.1.2:19000", HttpUploader.normalizeBaseUrl("100.64.1.2:19000"))
        assertEquals("http://100.127.0.5:18236", HttpUploader.normalizeBaseUrl("http://100.127.0.5:18236"))
        assertEquals("", HttpUploader.normalizeBaseUrl("http://100.128.0.5:18236"))
        assertEquals("", HttpUploader.normalizeRemoteHttpsUrl("100.64.1.2"))
        assertEquals("https://clip.example.com", HttpUploader.normalizeRemoteHttpsUrl("https://clip.example.com"))
    }
}
