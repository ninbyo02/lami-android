// SPDX-License-Identifier: Apache-2.0
// Wireless debugging pairing and ADB framing adapted from RikkaApps/Shizuku v13.6.0.
package io.github.ninbyo02.lami.sva.adb

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.conscrypt.Conscrypt

/** The local ADB client is limited to pairing and launching the app's DSP shell service. */
object LocalAdb {
    private const val HOST = "127.0.0.1"
    private const val PEER_INFO_SIZE = 8192
    private const val A_CNXN = 0x4e584e43
    private const val A_STLS = 0x534c5453
    private const val A_OPEN = 0x4e45504f
    private const val A_OKAY = 0x59414b4f
    private const val A_WRTE = 0x45545257
    private const val A_CLSE = 0x45534c43
    private const val A_VERSION = 0x01000000

    fun paired(context: Context): Boolean = AdbIdentity.paired(context)

    suspend fun pair(context: Context, port: Int, code: String) = withContext(Dispatchers.IO) {
        require(code.length == 6 && code.all { it in '0'..'9' }) { "Invalid ADB pairing code" }
        val identity = AdbIdentity.load(context, allowCreate = true)
        connect(port).use { socket ->
            tls(socket, port, identity).use { ssl ->
                val input = DataInputStream(ssl.inputStream)
                val output = DataOutputStream(ssl.outputStream)
                val keyMaterial = Conscrypt.exportKeyingMaterial(ssl, "adb-label\u0000", null, 64)
                val codeBytes = code.toByteArray(Charsets.US_ASCII)
                val password = codeBytes + keyMaterial
                val pairing = try { PairingCrypto(password) } finally {
                    codeBytes.fill(0)
                    keyMaterial.fill(0)
                    password.fill(0)
                }
                pairing.use {
                    writePairingPacket(output, 0, pairing.message())
                    val peerMessage = readPairingPacket(input, 0)
                    require(peerMessage.size == 32) { "Invalid ADB pairing public key" }
                    val key = checkNotNull(pairing.deriveKey(peerMessage)) { "ADB pairing key exchange failed" }
                    try {
                        val peerInfo = ByteArray(PEER_INFO_SIZE)
                        identity.adbPublicKey.copyInto(peerInfo, 1)
                        writePairingPacket(output, 1, encryptPeerInfo(Cipher.ENCRYPT_MODE, key, peerInfo))
                        val response = encryptPeerInfo(Cipher.DECRYPT_MODE, key, readPairingPacket(input, 1))
                        check(response.size == PEER_INFO_SIZE && response[0] == 1.toByte()) { "Invalid ADB pairing response" }
                    } finally {
                        key.fill(0)
                    }
                }
            }
        }
        AdbIdentity.markPaired(context)
    }

    suspend fun startService(context: Context, port: Int, token: String) = withContext(Dispatchers.IO) {
        require(token.matches(Regex("[a-f0-9]{32}")))
        val appInfo = context.applicationInfo
        val classPath = (listOf(appInfo.sourceDir) + appInfo.splitSourceDirs.orEmpty()).joinToString(":")
        // Let the child establish its own session before adbd closes the parent shell.
        val command = "trap '' HUP; CLASSPATH=${quote(classPath)} /system/bin/setsid -d /system/bin/app_process /system/bin " +
            "--nice-name=${quote("${context.packageName}:sva_local_shell")} " +
            "io.github.ninbyo02.lami.asr.platform.sva.SvaShellStarter " +
            "${quote(context.packageName)} ${appInfo.uid} $token </dev/null >/dev/null 2>&1 & sleep 0.5"
        val identity = AdbIdentity.load(context, allowCreate = false)
        useStartSocket(port) { socket ->
            val plainInput = DataInputStream(socket.inputStream)
            val plainOutput = DataOutputStream(socket.outputStream)
            writeMessage(plainOutput, A_CNXN, A_VERSION, 4096, "host::\u0000".toByteArray())
            check(readMessage(plainInput).command == A_STLS) { "Wireless debugging requires TLS" }
            writeMessage(plainOutput, A_STLS, A_VERSION, 0)
            tls(socket, port, identity).use { ssl ->
                val input = DataInputStream(ssl.inputStream)
                val output = DataOutputStream(ssl.outputStream)
                check(readMessage(input).command == A_CNXN) { "ADB authentication failed" }
                writeMessage(output, A_OPEN, 1, 0, "shell:$command\u0000".toByteArray())
                val ready = readMessage(input)
                check(ready.command == A_OKAY && ready.arg1 == 1) { "Could not start DSP shell service" }
                val remoteId = ready.arg0
                while (true) {
                    val reply = readMessage(input)
                    check(reply.arg0 == remoteId && reply.arg1 == 1) { "Unexpected ADB stream" }
                    when (reply.command) {
                        A_WRTE -> writeMessage(output, A_OKAY, 1, remoteId)
                        A_CLSE -> {
                            writeMessage(output, A_CLSE, 1, remoteId)
                            break
                        }
                        else -> error("Unexpected ADB shell response")
                    }
                }
            }
        }
    }

    private suspend fun useStartSocket(port: Int, block: (Socket) -> Unit) = coroutineScope {
        Socket().use { socket ->
            // A Wi-Fi loss can cancel the attempt during blocking ADB I/O.
            val closeOnCancel = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { socket.close() }
                }
            }
            try {
                connect(port, socket)
                block(socket)
            } finally {
                closeOnCancel.cancel()
            }
        }
    }

    private fun connect(port: Int, socket: Socket = Socket()): Socket {
        require(port in 1..65535)
        try {
            socket.connect(InetSocketAddress(HOST, port), 3_000)
            socket.soTimeout = 5_000
            socket.tcpNoDelay = true
            return socket
        } catch (failure: Exception) {
            socket.close()
            throw failure
        }
    }

    private fun tls(socket: Socket, port: Int, identity: AdbIdentity): SSLSocket {
        val ssl = identity.tlsContext.socketFactory.createSocket(socket, HOST, port, true) as SSLSocket
        try {
            ssl.startHandshake()
            return ssl
        } catch (failure: Exception) {
            ssl.close()
            throw failure
        }
    }

    private fun encryptPeerInfo(mode: Int, key: ByteArray, payload: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            // The pairing protocol starts each direction's sequence number at zero.
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
            doFinal(payload)
        }

    private fun writePairingPacket(output: DataOutputStream, type: Int, payload: ByteArray) {
        output.writeByte(1)
        output.writeByte(type)
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    private fun readPairingPacket(input: DataInputStream, type: Int): ByteArray {
        check(input.readUnsignedByte() == 1 && input.readUnsignedByte() == type) { "Invalid ADB pairing packet" }
        val size = input.readInt()
        check(size in 1..(PEER_INFO_SIZE * 2)) { "Invalid ADB pairing packet size" }
        return ByteArray(size).also(input::readFully)
    }

    private data class Message(val command: Int, val arg0: Int, val arg1: Int)

    private fun writeMessage(output: DataOutputStream, command: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
            .putInt(checksum(data)).putInt(command.inv())
        output.write(header.array())
        output.write(data)
        output.flush()
    }

    private fun readMessage(input: DataInputStream): Message {
        val header = ByteArray(24).also(input::readFully)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val length = buffer.int
        val expectedChecksum = buffer.int
        check(buffer.int == command.inv() && length in 0..1_048_576) { "Invalid ADB message" }
        val bytes = ByteArray(length).also(input::readFully)
        check(expectedChecksum == checksum(bytes)) { "Invalid ADB message checksum" }
        return Message(command, arg0, arg1)
    }

    private fun checksum(bytes: ByteArray): Int = bytes.sumOf { it.toInt() and 0xff }

    private fun quote(value: String): String = "'${value.replace("'", "'\\''")}'"
}
