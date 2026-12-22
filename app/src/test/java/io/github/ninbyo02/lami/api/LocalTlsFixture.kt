package io.github.ninbyo02.lami.api

import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal data class LocalTlsFixture(val context: SSLContext, val trustManager: X509TrustManager)

internal fun createLocalTlsFixture(directory: File, subjectAltName: String = "IP:127.0.0.1"): LocalTlsFixture {
    val password = "local-fixture"
    val keyStoreFile = File(directory, "server.p12")
    val executableName = if (File.separatorChar == '\\') "keytool.exe" else "keytool"
    val keytool = File(System.getProperty("java.home"), "bin/$executableName")
    val process = ProcessBuilder(
        keytool.path, "-genkeypair", "-alias", "loopback", "-keyalg", "RSA", "-keysize", "2048",
        "-dname", "CN=localhost", "-ext", "SAN=$subjectAltName", "-validity", "2", "-storetype", "PKCS12",
        "-keystore", keyStoreFile.path, "-storepass", password, "-noprompt",
    ).redirectErrorStream(true).start()
    if (!process.waitFor(20, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        error("Generating the temporary TLS fixture timed out")
    }
    check(process.exitValue() == 0) { process.inputStream.bufferedReader().use { it.readText() } }
    val store = KeyStore.getInstance("PKCS12").apply {
        keyStoreFile.inputStream().use { load(it, password.toCharArray()) }
    }
    val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm(), "SunJSSE").apply {
        init(store, password.toCharArray())
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), "SunJSSE").apply { init(store) }
    val trustManager = trust.trustManagers.filterIsInstance<X509TrustManager>().single()
    val context = SSLContext.getInstance("TLS", "SunJSSE").apply { init(keys.keyManagers, arrayOf(trustManager), null) }
    return LocalTlsFixture(context, trustManager)
}
