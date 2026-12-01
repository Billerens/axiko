package app.axiko

import app.axiko.core.Certs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertPathValidator
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

class CertsTest {
    private val random = SecureRandom()
    private val day = 86_400_000L
    private val now = System.currentTimeMillis()

    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun signer(pair: KeyPair): (ByteArray) -> ByteArray = { bytes ->
        Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(bytes)
            sign()
        }
    }

    private fun parse(bytes: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate

    private val rootPair = pair()
    private val root = parse(Certs.root("Axiko test phone", rootPair.public, Certs.serial(random), now - day, now + 3650 * day, signer(rootPair)))

    private fun server(dns: List<String>, ips: List<String>): X509Certificate {
        val pair = pair()
        return parse(
            Certs.server(
                dns.firstOrNull() ?: "axiko.local", pair.public,
                Certs.Names(dns, ips.map { InetAddress.getByName(it).address }),
                Certs.serial(random), now - day, now + 90 * day,
                root.subjectX500Principal.encoded, rootPair.public, signer(rootPair),
            ),
        )
    }

    /** Checks the chain the way a browser does, the root's limits included. */
    private fun trusted(leaf: X509Certificate): Boolean {
        // Java reads no limits from what it is told to trust, so the root goes into the path as a
        // certificate under its own name and key, and its limits are read like anyone's.
        val anchor = TrustAnchor(root.subjectX500Principal, rootPair.public, null)
        val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(leaf, root))
        val rules = PKIXParameters(setOf(anchor)).apply { isRevocationEnabled = false }
        return try {
            CertPathValidator.getInstance("PKIX").validate(path, rules)
            true
        } catch (refused: CertPathValidatorException) {
            false
        }
    }

    @Test
    fun theRootSignsServersOnlyAndForSitesOnly() {
        root.verify(rootPair.public)
        root.checkValidity()
        assertEquals("A root signs servers and nothing below them", 0, root.basicConstraints)
        assertTrue("It signs certificates", root.keyUsage[5])
        assertFalse("It signs no handshake of its own", root.keyUsage[0])
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), root.extendedKeyUsage)
        assertTrue(root.criticalExtensionOIDs.containsAll(listOf("2.5.29.19", "2.5.29.15", "2.5.29.30")))
        assertEquals(root.subjectX500Principal, root.issuerX500Principal)
        assertTrue(root.subjectX500Principal.name.contains("CN=Axiko test phone"))
    }

    @Test
    fun aServerCertificateNamesItsAddressesAndIsTrustedThroughTheRoot() {
        val leaf = server(listOf("axiko.local", "localhost"), listOf("192.168.1.20", "10.0.2.15", "127.0.0.1"))
        leaf.verify(rootPair.public)
        leaf.checkValidity()
        assertEquals("Not an authority", -1, leaf.basicConstraints)
        assertTrue(leaf.keyUsage[0])
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), leaf.extendedKeyUsage)
        val names = leaf.subjectAlternativeNames.map { it[0] as Int to it[1] as String }
        assertEquals(
            listOf(2 to "axiko.local", 2 to "localhost", 7 to "192.168.1.20", 7 to "10.0.2.15", 7 to "127.0.0.1"),
            names,
        )
        assertEquals(root.subjectX500Principal, leaf.issuerX500Principal)
        assertNotNull(leaf.getExtensionValue("2.5.29.35"))
        assertTrue(trusted(leaf))
    }

    @Test
    fun theRootCannotVouchForTheInternet() {
        assertTrue(trusted(server(listOf("phone.local"), listOf("172.20.4.4"))))
        assertFalse("A site of the internet", trusted(server(listOf("example.com"), emptyList())))
        assertFalse("A name that only ends alike", trusted(server(listOf("notlocal"), emptyList())))
        assertFalse("An address of the internet", trusted(server(listOf("axiko.local"), listOf("8.8.8.8"))))
        assertFalse("Just outside a home network", trusted(server(emptyList(), listOf("172.32.0.1"))))
    }

    @Test
    fun homeAddressesAreToldFromOthers() {
        fun home(text: String) = Certs.home(InetAddress.getByName(text).address)
        assertTrue(home("10.1.2.3"))
        assertTrue(home("172.16.0.1"))
        assertTrue(home("172.31.255.254"))
        assertTrue(home("192.168.43.1"))
        assertTrue(home("127.0.0.1"))
        assertFalse(home("172.32.0.1"))
        assertFalse(home("192.169.0.1"))
        assertFalse(home("100.64.0.1"))
        assertFalse(home("8.8.8.8"))
        assertFalse("IPv6 is not vouched for", home("fe80::1"))
    }

    @Test
    fun serialsArePositiveAndFingerprintsReadable() {
        repeat(200) {
            val serial = Certs.serial(random)
            assertTrue(serial[0] in 1..127)
        }
        val print = Certs.print(root.encoded, "SHA-256")
        assertEquals(32 * 3 - 1, print.length)
        assertTrue(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(print))
        assertNull(root.subjectAlternativeNames)
        assertArrayEquals(root.encoded, parse(root.encoded).encoded)
    }
}
