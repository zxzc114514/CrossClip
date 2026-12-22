package com.crossclip.app

import com.crossclip.app.shizuku.ClipShellDaemon
import com.crossclip.app.shizuku.DaemonAuthInfo
import com.crossclip.app.shizuku.DaemonFrame
import com.crossclip.app.shizuku.DaemonFrameCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DaemonFrameCodecTest {

    private val testToken = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val wrongToken = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"

    @Test
    fun roundTripsMultipleFrameTypesAndBackToBackStream() {
        val out = ByteArrayOutputStream()
        val utf8Payload = "CrossClip 二进制帧 🚀 换行\r\n测试".toByteArray(Charsets.UTF_8)
        val largePayload = ByteArray(65_536) { (it and 0xFF).toByte() }

        DaemonFrameCodec.writeFrame(out, DaemonFrameCodec.OP_PING, 0)
        DaemonFrameCodec.writeFrame(out, DaemonFrameCodec.OP_CLIP_PUSH, 42, utf8Payload)
        DaemonFrameCodec.writeFrame(out, DaemonFrameCodec.OP_CLIP_WRITE_ACK, Int.MAX_VALUE, byteArrayOf(1))
        DaemonFrameCodec.writeFrame(out, DaemonFrameCodec.OP_CLIP_READ_RESP, -7, largePayload)
        DaemonFrameCodec.writeFrame(out, DaemonFrameCodec.OP_GRACEFUL_SHUTDOWN, 99)

        val input = ByteArrayInputStream(out.toByteArray())

        assertEquals(
            DaemonFrame(DaemonFrameCodec.OP_PING, 0, DaemonFrameCodec.EMPTY_BYTES),
            DaemonFrameCodec.readFrame(input)
        )
        val f2 = DaemonFrameCodec.readFrame(input)
        assertNotNull(f2)
        assertEquals(DaemonFrameCodec.OP_CLIP_PUSH, f2!!.op)
        assertEquals(42, f2.reqId)
        assertEquals("CrossClip 二进制帧 🚀 换行\r\n测试", String(f2.payload, Charsets.UTF_8))

        val f3 = DaemonFrameCodec.readFrame(input)
        assertEquals(DaemonFrame(DaemonFrameCodec.OP_CLIP_WRITE_ACK, Int.MAX_VALUE, byteArrayOf(1)), f3)

        val f4 = DaemonFrameCodec.readFrame(input)
        assertNotNull(f4)
        assertEquals(DaemonFrameCodec.OP_CLIP_READ_RESP, f4!!.op)
        assertEquals(-7, f4.reqId)
        assertArrayEquals(largePayload, f4.payload)

        assertEquals(
            DaemonFrame(DaemonFrameCodec.OP_GRACEFUL_SHUTDOWN, 99, DaemonFrameCodec.EMPTY_BYTES),
            DaemonFrameCodec.readFrame(input)
        )
        // 流末尾优雅 EOF 返回 null
        assertNull(DaemonFrameCodec.readFrame(input))
    }

    @Test
    fun rejectsOversizedNegativeAndTruncatedFrames() {
        // 超过 2MB 编码拒绝
        val oversized = ByteArray(DaemonFrameCodec.MAX_FRAME_PAYLOAD_BYTES + 1)
        try {
            DaemonFrameCodec.encodeFrame(DaemonFrameCodec.OP_CLIP_WRITE, 1, oversized)
            fail("Must reject payload exceeding 2MB")
        } catch (_: IllegalArgumentException) {}

        // 超过 2MB 解码拒绝
        val headerOver = byteArrayOf(
            DaemonFrameCodec.OP_CLIP_WRITE,
            0x00, 0x00, 0x00, 0x01,
            0x00, 0x20, 0x00, 0x01 // 2MB + 1
        )
        try {
            DaemonFrameCodec.readFrame(ByteArrayInputStream(headerOver))
            fail("Must reject decoded payloadLen > 2MB")
        } catch (_: IllegalArgumentException) {}

        // 负 payloadLen 解码拒绝
        val headerNeg = byteArrayOf(
            DaemonFrameCodec.OP_CLIP_WRITE,
            0x00, 0x00, 0x00, 0x01,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
        )
        try {
            DaemonFrameCodec.readFrame(ByteArrayInputStream(headerNeg))
            fail("Must reject negative payloadLen")
        } catch (_: IllegalArgumentException) {}

        // 半截帧头抛 EOFException
        try {
            DaemonFrameCodec.readFrame(ByteArrayInputStream(byteArrayOf(0x01, 0x00, 0x00, 0x00)))
            fail("Must throw EOFException on truncated header")
        } catch (_: EOFException) {}

        // 半截载荷抛 EOFException
        val truncatedPayload = byteArrayOf(
            DaemonFrameCodec.OP_CLIP_PUSH,
            0x00, 0x00, 0x00, 0x05,
            0x00, 0x00, 0x00, 0x0A,
            0x41, 0x42, 0x43
        )
        try {
            DaemonFrameCodec.readFrame(ByteArrayInputStream(truncatedPayload))
            fail("Must throw EOFException on truncated payload")
        } catch (_: EOFException) {}
    }

    @Test
    fun mutualHmacHandshakeSucceedsWithoutTransmittingPlaintextToken() {
        val c2sIn = PipedInputStream(4096)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(4096)
        val s2cOut = PipedOutputStream(s2cIn)

        val capturedC2S = ByteArrayOutputStream()
        val capturedS2C = ByteArrayOutputStream()
        val teeC2S = TeeOutputStream(c2sOut, capturedC2S)
        val teeS2C = TeeOutputStream(s2cOut, capturedS2C)

        val exec = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = exec.submit(Callable {
                DaemonFrameCodec.performServerHandshake(
                    input = c2sIn,
                    output = teeS2C,
                    ipcToken = testToken,
                    version = DaemonFrameCodec.DAEMON_VERSION,
                    uid = 2000,
                    pid = 12345,
                    random = SecureRandom()
                )
            })

            val authInfo = DaemonFrameCodec.performClientHandshake(
                input = s2cIn,
                output = teeC2S,
                ipcToken = testToken,
                random = SecureRandom()
            )

            assertTrue(serverFuture.get(3, TimeUnit.SECONDS))
            assertEquals(DaemonAuthInfo(DaemonFrameCodec.DAEMON_VERSION, 2000, 12345), authInfo)

            // 双向在线字节流中绝不可出现明文 ipcToken
            val allWireBytes = capturedC2S.toByteArray() + capturedS2C.toByteArray()
            val tokenBytes = testToken.toByteArray(Charsets.UTF_8)
            assertFalse("Wire bytes must never contain plaintext ipcToken", containsSubarray(allWireBytes, tokenBytes))
        } finally {
            c2sOut.close()
            s2cOut.close()
            c2sIn.close()
            s2cIn.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun clientRejectsRogueDaemonBeforeSendingAuth() {
        val c2sIn = PipedInputStream(4096)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(4096)
        val s2cOut = PipedOutputStream(s2cIn)

        val rogueReceivedAuth = java.util.concurrent.atomic.AtomicBoolean(false)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val rogueFuture = exec.submit {
                val hello = DaemonFrameCodec.readFrame(c2sIn)
                assertNotNull(hello)
                assertEquals(DaemonFrameCodec.OP_HELLO, hello!!.op)
                // 冒充者使用错误 Token 伪造 CHALLENGE
                val fakeChallenge = DaemonFrameCodec.buildChallengePayload(
                    wrongToken,
                    hello.payload,
                    DaemonFrameCodec.generateNonce()
                )
                DaemonFrameCodec.writeFrame(s2cOut, DaemonFrameCodec.OP_CHALLENGE, 0, fakeChallenge)
                // 等待客户端关闭流，确认客户端不会发任何 OP_AUTH
                val next = DaemonFrameCodec.readFrame(c2sIn)
                if (next != null) {
                    rogueReceivedAuth.set(true)
                }
            }

            try {
                DaemonFrameCodec.performClientHandshake(s2cIn, c2sOut, testToken)
                fail("Client must reject forged daemon challenge")
            } catch (_: SecurityException) {
                c2sOut.close()
            }

            rogueFuture.get(3, TimeUnit.SECONDS)
            assertFalse("Client must never send OP_AUTH to unverified daemon", rogueReceivedAuth.get())
        } finally {
            try { c2sOut.close() } catch (_: Exception) {}
            try { s2cOut.close() } catch (_: Exception) {}
            try { c2sIn.close() } catch (_: Exception) {}
            try { s2cIn.close() } catch (_: Exception) {}
            exec.shutdownNow()
        }
    }

    @Test
    fun serverRejectsUnauthorizedClientAndDomainCrossReplay() {
        val appNonce = DaemonFrameCodec.generateNonce()
        val daemonNonce = DaemonFrameCodec.generateNonce()

        // 域分离校验：daemon 域证明不可复用为 app 域证明
        val daemonProofForDaemonNonce = DaemonFrameCodec.computeDaemonProof(testToken, daemonNonce)
        assertFalse(DaemonFrameCodec.verifyAppAuth(testToken, daemonNonce, daemonProofForDaemonNonce))
        val validAppProof = DaemonFrameCodec.computeAppProof(testToken, daemonNonce)
        assertTrue(DaemonFrameCodec.verifyAppAuth(testToken, daemonNonce, validAppProof))

        // 冒充 App 发送错误 AUTH：服务端必须返回 false 且不发出 AUTH_OK
        val c2sIn = PipedInputStream(4096)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(4096)
        val s2cOut = PipedOutputStream(s2cIn)
        val exec = Executors.newSingleThreadExecutor()
        try {
            val serverFuture = exec.submit(Callable {
                val ok = DaemonFrameCodec.performServerHandshake(
                    c2sIn, s2cOut, testToken, DaemonFrameCodec.DAEMON_VERSION, 2000, 8888
                )
                s2cOut.close()
                ok
            })

            DaemonFrameCodec.writeFrame(c2sOut, DaemonFrameCodec.OP_HELLO, 0, appNonce)
            val challenge = DaemonFrameCodec.readFrame(s2cIn)
            assertNotNull(challenge)
            assertEquals(DaemonFrameCodec.OP_CHALLENGE, challenge!!.op)
            val extractedDaemonNonce = DaemonFrameCodec.verifyChallengeAndExtractDaemonNonce(
                testToken, appNonce, challenge.payload
            )
            assertNotNull(extractedDaemonNonce)

            // 故意发送错误 Token 的 AUTH
            val forgedAuth = DaemonFrameCodec.computeAppProof(wrongToken, extractedDaemonNonce!!)
            DaemonFrameCodec.writeFrame(c2sOut, DaemonFrameCodec.OP_AUTH, 0, forgedAuth)

            assertFalse(serverFuture.get(3, TimeUnit.SECONDS))
            // 确认服务端未发送 AUTH_OK，直接关闭流
            assertNull(DaemonFrameCodec.readFrame(s2cIn))
        } finally {
            try { c2sOut.close() } catch (_: Exception) {}
            try { s2cOut.close() } catch (_: Exception) {}
            try { c2sIn.close() } catch (_: Exception) {}
            try { s2cIn.close() } catch (_: Exception) {}
            exec.shutdownNow()
        }
    }

    @Test
    fun detectsApkRemovalOnClassPathForOverwriteUninstallSelfExit() {
        val tempApk = File.createTempFile("crossclip_base_", ".apk")
        try {
            assertTrue(ClipShellDaemon.checkClassPathApkExists(tempApk.absolutePath))
            assertTrue(tempApk.delete())
            assertFalse(ClipShellDaemon.checkClassPathApkExists(tempApk.absolutePath))
            assertTrue(ClipShellDaemon.checkClassPathApkExists(""))
            assertTrue(ClipShellDaemon.checkClassPathApkExists(null))
        } finally {
            if (tempApk.exists()) tempApk.delete()
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private class TeeOutputStream(
        private val primary: OutputStream,
        private val mirror: OutputStream
    ) : OutputStream() {
        override fun write(b: Int) {
            primary.write(b)
            mirror.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            primary.write(b, off, len)
            mirror.write(b, off, len)
        }

        override fun flush() {
            primary.flush()
            mirror.flush()
        }
    }
}
