package io.github.ninbyo02.lami.api.ssh

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private const val SETUP_TIMEOUT_MS = 10_000
private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
private const val MAX_SETUP_BYTES = 64 * 1024

internal object SshTunnels {
    @Volatile private var registry: SshRegistry? = null

    @Synchronized
    fun initialize(context: Context) {
        if (registry == null) registry = SshRegistry(context.applicationContext)
    }

    fun register(pairing: SshPairing): SshServices = requireRegistry().computer(pairing.pc.host).register(pairing)

    fun forward(host: String, port: Int, timeout: Int): SshChannel = try {
        requireRegistry().computer(host).forward(port, timeout)
    } catch (failure: IOException) {
        throw failure
    } catch (failure: Exception) {
        throw IOException("PCのSSH転送を開始できませんでした", failure)
    }

    fun remove(host: String) {
        if (isSshServerHost(host)) registry?.computer(host)?.remove()
    }

    fun addressLabel(host: String): String? = if (isSshServerHost(host)) {
        registry?.computer(host)?.addressLabel()
    } else null

    fun codexSourceUrl(bridgeUrl: String, provider: RemoteProvider, sourceUrl: String): String {
        val source = sourceUrl.toHttpUrlOrNull() ?: return sourceUrl
        if (!isSshServerHost(source.host)) return sourceUrl
        require(bridgeUrl.toHttpUrlOrNull()?.host == source.host) { "推論サービスとPC作業のSSH接続先を揃えてください" }
        return requireRegistry().computer(source.host).codexAlias(provider, source.port)
            ?: throw IllegalArgumentException("この推論サービスはPCのCodexブリッジに登録されていません")
    }

    private fun requireRegistry(): SshRegistry = registry ?: throw IOException("SSH 接続を初期化できませんでした")
}

private class SshRegistry(context: Context) {
    private val storage by lazy { SshKeyStorage(context) }
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val computers = ConcurrentHashMap<String, SshComputer>()

    fun computer(host: String): SshComputer = computers.computeIfAbsent(host) {
        SshComputer(host, storage) { connectivity?.activeNetwork }
    }
}

private class SshComputer(
    private val host: String,
    private val storage: SshKeyStorage,
    private val activeNetwork: () -> Network?,
) {
    private var saved: StoredSshPc? = null
    private var active: ConnectedSsh? = null

    @Synchronized
    fun register(pairing: SshPairing): SshServices {
        val previous = saved ?: storage.read(host)
        val candidate = StoredSshPc(pairing.pc, previous?.identity ?: generateIdentity())
        if (previous == null) {
            // Keep the same key if the reply is lost after the PC has consumed the pairing code.
            storage.write(candidate)
            saved = candidate
        }
        val network = activeNetwork()
        val current = active
        val sameAddress = previous?.pc?.let { it.address == pairing.pc.address && it.port == pairing.pc.port } == true
        val reuse = current != null && sameAddress && current.network == network && current.session.isConnected
        val session = if (reuse) {
            requireNotNull(current).session
        } else {
            active?.session?.disconnect()
            active = null
            try {
                if (previous == null) connect(candidate, SETUP_TIMEOUT_MS, pairing.code)
                else connect(candidate, SETUP_TIMEOUT_MS)
            } catch (failure: JSchException) {
                if (previous == null || !failure.message.orEmpty().startsWith("Auth fail")) throw failure
                connect(candidate, SETUP_TIMEOUT_MS, pairing.code)
            }
        }
        try {
            val services = fetchSetup(session, candidate)
            val registered = candidate.withServices(services)
            storage.write(registered)
            saved = registered
            active = ConnectedSsh(session, network)
            return services
        } catch (failure: Exception) {
            session.disconnect()
            active = null
            throw failure
        }
    }

    fun forward(port: Int, timeout: Int): SshChannel {
        val budget = timeout.takeIf { it > 0 } ?: DEFAULT_CONNECT_TIMEOUT_MS
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget.toLong())
        var failure: JSchException? = null
        repeat(2) { attempt ->
            val session = sessionFor(port, deadline)
            var channel: Channel? = null
            try {
                val forward = session.getStreamForwarder("127.0.0.1", port)
                channel = forward
                return SshChannel(forward, forward.inputStream, forward.outputStream).also {
                    val remaining = timeLeft(deadline)
                    val channelTimeout = if (attempt == 0) (remaining / 2).coerceAtLeast(1) else remaining
                    forward.connect(channelTimeout)
                }
            } catch (error: JSchException) {
                val rejected = (channel?.exitStatus ?: -1) > 0
                channel?.disconnect()
                if (rejected) throw IOException("PC側のサービスにSSH転送できませんでした", error)
                // Reopen the channel before an HTTP request has been sent.
                invalidate(session)
                failure = error
            } catch (error: Exception) {
                channel?.disconnect()
                throw error
            }
        }
        throw IOException("SSHのポート転送を開始できませんでした", failure)
    }

    @Synchronized
    private fun sessionFor(port: Int, deadline: Long): Session {
        val config = saved ?: storage.read(host)?.also { saved = it }
            ?: throw IOException("このPCのSSH登録が必要です")
        if (port !in config.ports) throw IOException("このSSH転送先は登録されていません")
        val network = activeNetwork()
        active?.let {
            if (it.network == network && it.session.isConnected) return it.session
            it.session.disconnect()
            active = null
        }
        return try {
            connect(config, timeLeft(deadline)).also { active = ConnectedSsh(it, network) }
        } catch (error: JSchException) {
            throw IOException("PCとSSH接続できませんでした", error)
        }
    }

    @Synchronized
    private fun invalidate(session: Session) {
        if (active?.session === session) {
            active = null
            session.disconnect()
        }
    }

    @Synchronized
    fun remove() {
        active?.session?.disconnect()
        active = null
        saved = null
        storage.remove(host)
    }

    @Synchronized
    fun addressLabel(): String? = (saved ?: storage.read(host))?.pc?.let {
        val address = if (':' in it.address) "[${it.address}]" else it.address
        "$address:${it.port} (SSH)"
    }

    @Synchronized
    fun codexAlias(provider: RemoteProvider, port: Int): String? =
        (saved ?: storage.read(host)?.also { saved = it })?.aliases?.get(provider.storageValue to port)
}

private class ConnectedSsh(val session: Session, val network: Network?)

internal class SshChannel(val channel: Channel, val input: InputStream, val output: OutputStream)

private fun generateIdentity(): SshIdentity {
    val key = KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256)
    try {
        val privateKey = ByteArrayOutputStream().also { key.writePrivateKey(it) }.toByteArray()
        val publicKey = ByteArrayOutputStream().also { key.writePublicKey(it, "LAMI") }.toByteArray()
        return SshIdentity(privateKey, publicKey)
    } finally {
        key.dispose()
    }
}

private fun connect(config: StoredSshPc, timeout: Int, code: String? = null): Session {
    val jsch = JSch()
    if (code == null) {
        jsch.addIdentity("LAMI", config.identity.privateKey.copyOf(), config.identity.publicKey, null)
    }
    val session = jsch.getSession(if (code == null) "lami" else "enroll", config.pc.address, config.pc.port)
    session.setHostKeyRepository(PinnedHostKey(config.pc.hostKey))
    session.setConfig("StrictHostKeyChecking", "yes")
    session.setConfig("server_host_key", SSH_HOST_KEY_ALGORITHM)
    session.setConfig("PreferredAuthentications", if (code == null) "publickey" else "password")
    session.setConfig("max_input_buffer_size", "262144")
    code?.toByteArray()?.let { password ->
        try {
            session.setPassword(password)
        } finally {
            password.fill(0)
        }
    }
    try {
        session.connect(timeout)
        session.serverAliveInterval = 10_000
        session.setServerAliveCountMax(2)
        return session
    } catch (failure: Exception) {
        session.disconnect()
        throw failure
    } finally {
        jsch.removeAllIdentity()
    }
}

private class PinnedHostKey(private val expected: ByteArray) : HostKeyRepository {
    override fun check(host: String, key: ByteArray): Int =
        if (MessageDigest.isEqual(expected, key)) HostKeyRepository.OK else HostKeyRepository.CHANGED
    override fun add(hostkey: HostKey?, userInfo: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "LAMI PC registration"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

private fun fetchSetup(session: Session, config: StoredSshPc): SshServices {
    val channel = session.openChannel("exec") as ChannelExec
    channel.setCommand("lami-setup-v1")
    channel.setInputStream(ByteArrayInputStream(config.identity.publicKey))
    try {
        val input = channel.inputStream
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETUP_TIMEOUT_MS.toLong())
        channel.connect(timeLeft(deadline))
        val reply = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            timeLeft(deadline)
            val available = input.available()
            if (available > 0) {
                val read = input.read(buffer, 0, minOf(available, buffer.size))
                if (read < 0) break
                if (reply.size() + read > MAX_SETUP_BYTES) throw IOException("SSH 登録情報が大きすぎます")
                reply.write(buffer, 0, read)
            } else if (channel.isClosed) {
                break
            } else {
                Thread.sleep(20)
            }
        }
        if (channel.exitStatus != 0) throw IllegalArgumentException("SSH 登録コードの期限が切れたか使用済みです")
        return parseSshServices(config.pc, JSONObject(reply.toString(Charsets.UTF_8.name())))
    } finally {
        channel.disconnect()
    }
}

private fun timeLeft(deadline: Long): Int {
    val left = deadline - System.nanoTime()
    if (left <= 0) throw SocketTimeoutException("SSH の接続に時間がかかっています")
    return TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(1).toInt()
}
