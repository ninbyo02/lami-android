package io.github.ninbyo02.lami.api.ssh

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import javax.net.SocketFactory

/** OkHttp exchanges use SSH channels directly, with no port listening on Android. */
internal object SshSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = ForwardedSocket()
    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Nothing = throw SocketException("SSHソケットの接続方法が無効です")
}

private class ForwardedSocket : Socket() {
    @Volatile private var forwarded: SshChannel? = null
    @Volatile private var target: InetSocketAddress? = null
    @Volatile private var closed = false
    private var timeoutMs = 0

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val address = endpoint as? InetSocketAddress ?: throw SocketException("SSH転送先が無効です")
        if (!isSshServerHost(address.hostString) || address.address?.isLoopbackAddress != true) {
            throw SocketException("SSH転送先が無効です")
        }
        if (closed || forwarded != null) throw SocketException("SSHソケットを接続できません")
        val channel = SshTunnels.forward(address.hostString, address.port, timeout)
        synchronized(this) {
            if (closed) {
                channel.channel.disconnect()
                throw SocketException("SSHソケットが閉じられました")
            }
            target = address
            forwarded = channel
        }
    }

    override fun getInputStream(): InputStream = stream().input
    override fun getOutputStream(): OutputStream = stream().output
    override fun getInetAddress(): InetAddress? = target?.address
    override fun getPort(): Int = target?.port ?: 0
    override fun getRemoteSocketAddress(): SocketAddress? = target
    override fun isConnected(): Boolean = forwarded != null
    override fun isClosed(): Boolean = closed
    override fun isInputShutdown(): Boolean = closed
    override fun isOutputShutdown(): Boolean = closed
    override fun setSoTimeout(timeout: Int) { timeoutMs = timeout }
    override fun getSoTimeout(): Int = timeoutMs

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        forwarded?.channel?.disconnect()
    }

    private fun stream(): SshChannel =
        forwarded?.takeUnless { closed } ?: throw SocketException("SSHソケットが閉じられました")
}
