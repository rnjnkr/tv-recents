package dev.ranjan.tvrecents

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.HexFormat

class LocalAdbClientTest {
    @get:Rule val folder = TemporaryFolder()
    private val keyFile get() = File(folder.root, "identity")
    private val token = MessageDigest.getInstance("SHA-1").digest("challenge".toByteArray())
    private val challenge = packet("AUTH", 1, 0, token)
    private val connected = packet("CNXN", 0x01000001, 1048576, "device::ro.product.name=tv;features=shell_v2,cmd;".toByteArray())
    private val identity = frame(1, "uid=2000(shell) gid=2000(shell)\n".toByteArray())
    private val success = frame(3, byteArrayOf(0))

    @Test fun enrollmentPublishesAdbPublicKeyAndReconnectSignsWithTheSameIdentity() {
        val setup = Peer(challenge + challenge + connected + stream(1, identity + success))
        val fingerprint = LocalAdbClient(keyFile) { error("Fingerprint should not connect") }.keyFingerprint()
        LocalAdbClient(keyFile) { setup }.verify(true)
        val publicPacket = setup.sent().single { it.name == "AUTH" && it.arg0 == 3 }
        assertTrue(publicPacket.data.toString(Charsets.US_ASCII).endsWith(" recents@tv\u0000"))
        val raw = Base64.getDecoder().decode(publicPacket.data.toString(Charsets.US_ASCII).substringBefore(' '))
        val expectedFingerprint = HexFormat.ofDelimiter(":").withUpperCase()
            .formatHex(MessageDigest.getInstance("MD5").digest(raw))
        assertEquals(expectedFingerprint, fingerprint)
        assertEquals(524, raw.size)
        val struct = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, struct.int)
        val inverse = struct.int
        fun number() = BigInteger(1, ByteArray(256).also { struct.get(it) }.reversedArray())
        val modulus = number()
        assertEquals(modulus.modInverse(BigInteger.ONE.shiftLeft(32)).negate().toInt(), inverse)
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(modulus), number())
        assertEquals(65537, struct.int)
        val spec = RSAPublicKeySpec(modulus, BigInteger.valueOf(65537))
        val verifier = Signature.getInstance("SHA1withRSA")
        val reconnect = Peer(challenge + connected + stream(1, identity + success))
        LocalAdbClient(keyFile) { reconnect }.verify()
        assertFalse(reconnect.sent().any { it.name == "AUTH" && it.arg0 == 3 })
        for (peer in listOf(setup, reconnect)) {
            verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(spec))
            verifier.update("challenge".toByteArray())
            assertTrue(verifier.verify(peer.sent().single { it.name == "AUTH" && it.arg0 == 2 }.data))
        }
    }

    @Test fun silentVerifyAndForceStopNeverPublishAnUnapprovedKey() {
        val operations = listOf<(LocalAdbClient) -> Unit>({ it.verify() }, { it.forceStop("example.app") })
        for (operation in operations) {
            val peer = Peer(challenge + challenge)
            assertThrows(LocalAdbAuthorizationRequiredException::class.java) {
                operation(LocalAdbClient(keyFile) { peer })
            }
            assertEquals(listOf("CNXN", "AUTH"), peer.sent().map { it.name })
            assertEquals(2, peer.sent().last().arg0)
        }
    }

    @Test fun forceStopUsesCurrentUserAndRequiresShellExitSuccess() {
        for (status in listOf(0, 1, null)) {
            val result = status?.let { frame(3, byteArrayOf(it.toByte())) } ?: byteArrayOf()
            val peer = Peer(challenge + connected + stream(1, identity + success) + stream(2, result))
            val client = LocalAdbClient(keyFile) { peer }
            if (status == 0) client.forceStop("com.example.app")
            else assertThrows(IOException::class.java) { client.forceStop("com.example.app") }
            val services = peer.sent().filter { it.name == "OPEN" }.map { it.data.toString(Charsets.UTF_8) }
            assertEquals(listOf("shell,v2,raw:id\u0000", "shell,v2,raw:am force-stop --user current com.example.app\u0000"), services)
        }
    }

    @Test fun duplicateClosesFromCompletedShellDoNotInterruptForceStop() {
        val lateCloses = packet("CLSE", 11, 1) + packet("CLSE", 0, 1)
        val secondShell = stream(2, success)
        val openReply = secondShell.copyOfRange(0, 24)
        val shellOutput = secondShell.copyOfRange(24, secondShell.size)
        val peer = Peer(challenge + connected + stream(1, identity + success) +
            lateCloses + openReply + lateCloses + shellOutput)
        LocalAdbClient(keyFile) { peer }.forceStop("com.example.app")
        assertEquals(2, peer.sent().count { it.name == "OPEN" })
    }

    @Test fun unexpectedUidStopsBeforeForceStopAndInvalidPackageStopsBeforeConnection() {
        val wrongId = frame(1, "uid=0(root) gid=0(root)".toByteArray())
        val peer = Peer(challenge + connected + stream(1, wrongId + success))
        assertThrows(IOException::class.java) { LocalAdbClient(keyFile) { peer }.forceStop("example.app") }
        assertEquals(1, peer.sent().count { it.name == "OPEN" })
        val client = LocalAdbClient(keyFile) { error("should never connect") }
        assertThrows(IllegalArgumentException::class.java) { client.forceStop("example.app;id") }
    }

    @Test fun brokenChecksumAndTruncatedFrameFailVerification() {
        val corrupt = challenge.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        for (reply in listOf(corrupt, challenge + connected + stream(1, identity + success.copyOf(5)))) {
            assertThrows(IOException::class.java) { LocalAdbClient(keyFile) { Peer(reply) }.verify() }
        }
    }

    private fun stream(id: Int, data: ByteArray): ByteArray {
        // Split the first shell frame's header across two ADB writes.
        val split = minOf(3, data.size)
        return packet("OKAY", 11, id) + packet("WRTE", 11, id, data.copyOfRange(0, split)) +
            packet("WRTE", 11, id, data.copyOfRange(split, data.size)) + packet("CLSE", 11, id)
    }

    private fun frame(id: Int, bytes: ByteArray): ByteArray = ByteBuffer.allocate(5 + bytes.size)
        .order(ByteOrder.LITTLE_ENDIAN).put(id.toByte()).putInt(bytes.size).put(bytes).array()

    private data class Sent(val name: String, val arg0: Int, val data: ByteArray)

    private class Peer(reply: ByteArray) : Socket() {
        private val input = reply.inputStream()
        private val output = ByteArrayOutputStream()
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            assertEquals(InetSocketAddress("127.0.0.1", 5555), endpoint)
            assertTrue(timeout > 0)
        }
        override fun setSoTimeout(timeout: Int) = assertTrue(timeout > 0)
        override fun getInputStream() = input
        override fun getOutputStream() = output

        fun sent(): List<Sent> {
            val stream = ByteBuffer.wrap(output.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            return buildList {
                while (stream.hasRemaining()) {
                    val name = ByteArray(4).also { stream.get(it) }
                    val arg0 = stream.int
                    stream.int // arg1
                    val length = stream.int
                    val checksum = stream.int
                    val magic = ByteArray(4).also { stream.get(it) }
                    assertArrayEquals(name.map { it.toInt().inv().toByte() }.toByteArray(), magic)
                    val data = ByteArray(length).also { stream.get(it) }
                    assertEquals(data.sumOf { it.toInt() and 255 }, checksum)
                    add(Sent(name.toString(Charsets.US_ASCII), arg0, data))
                }
            }
        }
    }

    private fun packet(name: String, arg0: Int, arg1: Int, data: ByteArray = byteArrayOf()): ByteArray {
        val command = name.toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(command).putInt(arg0).putInt(arg1).putInt(data.size).putInt(data.sumOf { it.toInt() and 255 })
            .put(command.map { it.toInt().inv().toByte() }.toByteArray()).put(data).array()
    }
}
