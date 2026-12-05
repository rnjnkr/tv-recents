package dev.ranjan.tvrecents

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class LocalAdbAuthorizationRequiredException :
    IOException("The TV has not authorized the Recents ADB key.")

/** Blocking client for the TV's own classic TCP debugging port. */
internal class LocalAdbClient(
    private val keyFile: File,
    private val socketFactory: () -> Socket = { Socket() },
) {
    fun keyFingerprint(): String {
        // Android's approval dialog hashes the ADB public-key struct, not the APK certificate.
        val digest = MessageDigest.getInstance("MD5").digest(adbPublicKey(loadKey()))
        return digest.joinToString(":") { String.format(Locale.ROOT, "%02X", it.toInt() and 255) }
    }

    fun verify(allowAuthorization: Boolean = false) {
        connect(allowAuthorization) { }
    }

    fun forceStop(packageName: String) {
        require(packageName.length <= 255 && packagePattern.matches(packageName)) { "Invalid package name" }
        connect(false) { connection ->
            connection.shell(2, "am force-stop --user current $packageName")
        }
    }

    private fun connect(allowAuthorization: Boolean, action: (Connection) -> Unit) {
        try {
            socketFactory().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", 5555), 2500)
                val key = loadKey()
                // SO_TIMEOUT only covers reads. Closing the socket also interrupts a stalled write.
                val maxDuration = 5 * IO_TIMEOUT_MS + if (allowAuthorization) APPROVAL_TIMEOUT_MS else 0
                val timeout = socketCloser.schedule({ socket.close() }, maxDuration.toLong(), TimeUnit.MILLISECONDS)
                try {
                    val connection = Connection(socket)
                    connection.authenticate(key, allowAuthorization)
                    val identity = connection.shell(1, "id").trim().substringBefore(' ')
                    if (identity != "uid=2000(shell)") throw IOException("ADB is not running as the shell user.")
                    action(connection)
                } finally {
                    timeout.cancel(false)
                }
            }
        } catch (error: GeneralSecurityException) {
            throw IOException("Unable to use the Recents ADB key.", error)
        }
    }

    private fun loadKey(): RSAPrivateKey = synchronized(keyLock) {
        if (keyFile.exists()) {
            val spec = PKCS8EncodedKeySpec(keyFile.readBytes())
            return@synchronized KeyFactory.getInstance("RSA").generatePrivate(spec) as RSAPrivateKey
        }
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        val key = generator.generateKeyPair().private as RSAPrivateKey
        val parent = keyFile.absoluteFile.parentFile ?: throw IOException("ADB key file has no parent directory.")
        val temp = Files.createTempFile(parent.toPath(), "adb-key-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { out ->
                out.write(key.encoded)
                out.fd.sync()
            }
            Files.move(temp, keyFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temp)
        }
        key
    }

    private companion object {
        val keyLock = Any() // The service and setup activity share one app process.
        val socketCloser = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "local-adb-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)*")
    }
}

private const val CNXN = 0x4e584e43
private const val AUTH = 0x48545541
private const val OPEN = 0x4e45504f
private const val OKAY = 0x59414b4f
private const val WRTE = 0x45545257
private const val CLSE = 0x45534c43
private const val VERSION = 0x01000000 // Original transport with checksums and 4 KiB packets.
private const val MAX_PAYLOAD = 4096
private const val IO_TIMEOUT_MS = 5000
private const val APPROVAL_TIMEOUT_MS = 60000
private const val MAX_SHELL_BYTES = 16384

private data class Packet(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)
private data class StreamIds(val local: Int, val remote: Int)

private class Connection(private val socket: Socket) {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private var lastClosedStream: StreamIds? = null

    fun authenticate(key: RSAPrivateKey, allowAuthorization: Boolean) {
        send(CNXN, VERSION, MAX_PAYLOAD, cString("host::features=shell_v2"))
        val challenge = read(deadline(IO_TIMEOUT_MS))
        checkToken(challenge)
        // adbd supplies a SHA-1 digest. NONEwithRSA signs its encoded DigestInfo without rehashing.
        val signature = Signature.getInstance("NONEwithRSA").apply {
            initSign(key)
            update(byteArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0, 0x04, 0x14))
            update(challenge.payload)
        }
        send(AUTH, 2, 0, signature.sign())
        var reply = read(deadline(IO_TIMEOUT_MS))
        if (reply.command == AUTH) {
            checkToken(reply)
            if (!allowAuthorization) throw LocalAdbAuthorizationRequiredException()
            val encodedKey = Base64.getEncoder().encodeToString(adbPublicKey(key))
            send(AUTH, 3, 0, cString("$encodedKey recents@tv"))
            reply = read(deadline(APPROVAL_TIMEOUT_MS))
        }
        if (reply.command != CNXN) throw IOException("TV did not accept ADB authorization.")
        val features = reply.payload.toString(Charsets.UTF_8).trimEnd('\u0000')
            .substringAfter("::", "").split(';')
            .firstOrNull { it.startsWith("features=") }?.removePrefix("features=")?.split(',')
        if (reply.arg0 < VERSION || reply.arg1 < MAX_PAYLOAD || features == null || "shell_v2" !in features) {
            throw IOException("TV does not support the required ADB shell protocol.")
        }
    }

    private fun checkToken(packet: Packet) {
        if (packet.command != AUTH || packet.arg0 != 1 || packet.arg1 != 0 || packet.payload.size != 20) {
            throw IOException("Expected an ADB authentication challenge.")
        }
    }

    fun shell(localId: Int, command: String): String {
        val end = deadline(IO_TIMEOUT_MS)
        send(OPEN, localId, 0, cString("shell,v2,raw:$command"))
        val opened = readShellPacket(end)
        if (opened.command != OKAY || opened.arg1 != localId || opened.arg0 == 0 || opened.payload.isNotEmpty()) {
            throw IOException("ADB could not open the shell stream.")
        }
        val remoteId = opened.arg0
        val bytes = ByteArrayOutputStream()
        repeat(128) {
            val packet = readShellPacket(end)
            // Classic ADB also allows CLSE(0, local-id).
            val anonymousClose = packet.command == CLSE && packet.arg0 == 0
            if (packet.arg1 != localId || (packet.arg0 != remoteId && !anonymousClose)) {
                throw IOException("Unexpected ADB stream ID.")
            }
            when (packet.command) {
                WRTE -> {
                    if (bytes.size() + packet.payload.size > MAX_SHELL_BYTES) throw IOException("ADB output too large.")
                    bytes.write(packet.payload)
                    send(OKAY, localId, remoteId)
                }
                CLSE -> {
                    send(CLSE, localId, remoteId)
                    lastClosedStream = StreamIds(localId, remoteId)
                    return shellResult(bytes.toByteArray())
                }
                else -> throw IOException("Unexpected ADB shell packet.")
            }
        }
        throw IOException("Too many ADB shell packets.")
    }

    private fun readShellPacket(end: Long): Packet {
        val closed = lastClosedStream ?: return read(end)
        while (true) {
            val packet = read(end)
            // adbd can repeat the previous stream's close after its last write is acknowledged.
            val duplicateClose = packet.command == CLSE && packet.payload.isEmpty() &&
                packet.arg1 == closed.local && (packet.arg0 == closed.remote || packet.arg0 == 0)
            if (!duplicateClose) return packet
        }
    }

    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray = byteArrayOf()) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(checksum(payload)).putInt(command.inv())
        output.write(header.array())
        output.write(payload)
        output.flush()
    }

    private fun read(end: Long): Packet {
        val header = ByteBuffer.wrap(readBytes(24, end)).order(ByteOrder.LITTLE_ENDIAN)
        val command = header.int
        val arg0 = header.int
        val arg1 = header.int
        val size = header.int
        val expected = header.int
        if (header.int != command.inv() || size !in 0..MAX_PAYLOAD) throw IOException("Invalid ADB packet header.")
        val payload = readBytes(size, end)
        if (checksum(payload) != expected) throw IOException("Invalid ADB packet checksum.")
        return Packet(command, arg0, arg1, payload)
    }

    private fun readBytes(size: Int, end: Long): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val remaining = end - System.nanoTime()
            if (remaining <= 0) throw SocketTimeoutException("ADB operation timed out.")
            socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).toInt().coerceAtLeast(1)
            val count = input.read(bytes, offset, size - offset)
            if (count < 0) throw EOFException("TV closed the ADB connection.")
            offset += count
        }
        return bytes
    }
}

private fun checksum(bytes: ByteArray) = bytes.sumOf { it.toInt() and 255 }

private fun deadline(ms: Int) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms.toLong())

private fun cString(value: String) = (value + '\u0000').toByteArray(Charsets.US_ASCII)

private fun adbPublicKey(key: RSAPrivateKey): ByteArray {
    // Android's RSAPublicKey wire struct, including the Montgomery reduction constants.
    val n = key.modulus
    val word = BigInteger.ONE.shiftLeft(32)
    val bytes = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
    bytes.putInt(64).putInt(n.modInverse(word).negate().toInt())
    for (number in listOf(n, BigInteger.ONE.shiftLeft(4096).mod(n))) {
        var words = number
        repeat(64) {
            bytes.putInt(words.toInt())
            words = words.shiftRight(32)
        }
    }
    bytes.putInt(RSAKeyGenParameterSpec.F4.toInt())
    return bytes.array()
}

private fun shellResult(bytes: ByteArray): String {
    // Shell frames may cross ADB packet boundaries. Parse the bounded stream after CLSE.
    val frames = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    var exitCode: Int? = null
    while (frames.hasRemaining()) {
        if (frames.remaining() < 5 || exitCode != null) throw IOException("Invalid ADB shell response.")
        val channel = frames.get().toInt()
        val length = frames.int
        if (length !in 0..frames.remaining()) throw IOException("Truncated ADB shell response.")
        when (channel) {
            1, 2 -> {
                val out = if (channel == 1) stdout else stderr
                out.write(bytes, frames.position(), length)
                frames.position(frames.position() + length)
            }
            3 -> {
                if (length != 1) throw IOException("Invalid ADB shell exit status.")
                exitCode = frames.get().toInt() and 255
            }
            else -> throw IOException("Unexpected ADB shell channel.")
        }
    }
    if (exitCode == null) throw IOException("ADB shell closed without an exit status.")
    if (exitCode != 0 || stderr.size() != 0) {
        val detail = stderr.toString("UTF-8").trim().take(200)
        throw IOException(detail.ifEmpty { "ADB shell exited with status $exitCode." })
    }
    return stdout.toString("UTF-8")
}
