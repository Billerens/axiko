package app.axiko.core

import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Base64
import app.axiko.App
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * The hub over HTTPS, on the same port as plain HTTP: the first byte of a connection tells which
 * of the two the browser speaks.
 *
 * The phone is its own authority. Its root certificate ([Certs.root]) is made once; the key of it
 * lives in Android's keystore and cannot be read out, not even by this app, so a copy of the
 * app's files gives nobody the means to sign. The owner adds the root to a computer's trusted
 * ones, once. The server's certificate is made in memory for the addresses the phone has at the
 * moment and made anew when a browser comes by an address it does not name.
 */
object LanTls {
    private const val ALIAS = "axiko-lan-root"
    private const val DAY = 86_400_000L
    private const val ROOT_DAYS = 3650L
    private const val SERVER_DAYS = 90L
    private val MODES = setOf("off", "on", "only")
    private val random = SecureRandom()

    /** `off`, `on` — beside plain HTTP, or `only` — plain HTTP is sent on to HTTPS. */
    val mode: String get() = App.prefs.getString("lan.https", null)?.takeIf { it in MODES } ?: "on"

    fun setMode(wanted: String) {
        require(wanted in MODES) { I18n.t("Защищённое соединение — off, on или only") }
        App.prefs.edit().putString("lan.https", wanted).commit()
    }

    // ---- the root -----------------------------------------------------------------------------

    private class Root(val certificate: X509Certificate, val key: PrivateKey)

    private var root: Root? = null

    private fun parse(bytes: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate

    private fun signer(key: PrivateKey): (ByteArray) -> ByteArray = { bytes ->
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(bytes)
            sign()
        }
    }

    /** The root as it is kept: the certificate in the settings, its key in the keystore. Null when either is gone. */
    private fun kept(): Root? {
        return runCatching {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey(ALIAS, null) as? PrivateKey ?: return null
            val certificate = parse(Base64.decode(App.prefs.getString("lan.root", null) ?: return null, Base64.DEFAULT))
            // Settings restored from another phone would bring a certificate this phone holds no key of.
            if (!certificate.publicKey.encoded.contentEquals(store.getCertificate(ALIAS).publicKey.encoded)) return null
            certificate.checkValidity(java.util.Date(System.currentTimeMillis() + 30 * DAY))
            Root(certificate, key)
        }.getOrNull()
    }

    private fun make(): Root {
        val pair = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
        }.generateKeyPair()
        val now = System.currentTimeMillis()
        val bytes = Certs.root(
            "Axiko " + android.os.Build.MODEL, pair.public, Certs.serial(random),
            now - DAY, now + ROOT_DAYS * DAY, signer(pair.private),
        )
        App.prefs.edit().putString("lan.root", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
        return Root(parse(bytes), pair.private)
    }

    @Synchronized
    private fun root(): Root = root ?: (kept() ?: make()).also { root = it }

    /** The root's certificate, as a computer takes it. */
    fun certificate(): ByteArray = root().certificate.encoded

    /**
     * A new root in place of the old one: every computer that trusted the old one has to be given
     * the new. For when the old one got where it should not be trusted any more.
     */
    @Synchronized
    fun renew() {
        root = null
        server = null
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
        App.prefs.edit().remove("lan.root").commit()
        root()
    }

    /** `{name, sha256, sha1, until}` of the root, or null when the phone could not make one. */
    fun status(): JSONObject? = runCatching {
        val certificate = root().certificate
        val name = Regex("CN=([^,]+)").find(certificate.subjectX500Principal.name)?.groupValues?.get(1).orEmpty()
        JSONObject().put("name", name)
            .put("sha256", Certs.print(certificate.encoded, "SHA-256"))
            .put("sha1", Certs.print(certificate.encoded, "SHA-1"))
            .put("until", certificate.notAfter.time)
    }.getOrNull()

    // ---- the server's certificate ---------------------------------------------------------------

    private class Server(val context: SSLContext, val names: Set<String>, val until: Long)

    private var server: Server? = null

    private fun addresses(): List<Inet4Address> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
    }.getOrDefault(emptyList())

    /**
     * What to answer a browser with, when it came by the phone's address [local] and the phone is
     * called [host] on the network. The certificate at hand is kept while it names both.
     */
    @Synchronized
    private fun context(local: InetAddress?, host: String): SSLContext {
        val now = System.currentTimeMillis()
        val wanted = setOfNotNull("$host.local", (local as? Inet4Address)?.takeIf { Certs.home(it.address) }?.hostAddress)
        server?.takeIf { it.names.containsAll(wanted) && it.until - now > DAY }?.let { return it.context }

        val root = root()
        val ips = (addresses() + listOfNotNull(local as? Inet4Address, InetAddress.getByName("127.0.0.1") as Inet4Address))
            .filter { Certs.home(it.address) }.distinctBy { it.hostAddress }
        val dns = listOf("$host.local", "localhost")
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val until = minOf(now + SERVER_DAYS * DAY, root.certificate.notAfter.time)
        val certificate = parse(
            Certs.server(
                "$host.local", pair.public, Certs.Names(dns, ips.map { it.address }), Certs.serial(random),
                now - DAY, until, root.certificate.subjectX500Principal.encoded, root.certificate.publicKey, signer(root.key),
            ),
        )
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setKeyEntry("lan", pair.private, CharArray(0), arrayOf(certificate, root.certificate))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        server = Server(context, (dns + ips.map { it.hostAddress.orEmpty() }).toSet(), until)
        return context
    }

    // ---- a connection ---------------------------------------------------------------------------

    private const val HANDSHAKE = 0x16

    /**
     * Looks at the first byte a browser sent without taking it: a TLS handshake begins with 0x16,
     * and no HTTP request does. Waits for that byte no longer than [waitMs].
     */
    fun speaksTls(socket: Socket, waitMs: Int): Boolean {
        val descriptor = ParcelFileDescriptor.fromSocket(socket)
        try {
            val poll = StructPollfd().apply {
                fd = descriptor.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            if (Os.poll(arrayOf(poll), waitMs) <= 0) return false
            val first = ByteArray(1)
            val got = Os.recvfrom(descriptor.fileDescriptor, first, 0, 1, OsConstants.MSG_PEEK, null)
            return got == 1 && first[0].toInt() == HANDSHAKE
        } finally {
            descriptor.close()
        }
    }

    /** The same connection, encrypted: the handshake is done here, so a failed one costs the caller nothing. */
    fun wrap(socket: Socket, host: String): Socket {
        val factory = context(socket.localAddress, host).socketFactory
        val secure = factory.createSocket(socket, socket.inetAddress?.hostAddress, socket.port, true) as SSLSocket
        secure.useClientMode = false
        secure.startHandshake()
        return secure
    }
}
