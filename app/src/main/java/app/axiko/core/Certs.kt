package app.axiko.core

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Certificates for the hub's own HTTPS, written out byte by byte: Android issues none with the
 * names a browser checks, and a library that does would be a hundred times this file.
 *
 * There are two. The root is what the owner adds to a computer's trusted ones, once; it can vouch
 * only for sites, and only for those at home addresses or under `.local`, so trusting it lets
 * nobody pose as a site of the internet or sign a program. The other is the server's, issued by
 * the root for the addresses the phone has now and replaced whenever they change.
 *
 * Keys are elliptic (P-256) and signatures ECDSA with SHA-256; [sign] is given the bytes to sign
 * and answers with the signature, so the root's key can stay where it cannot be taken from.
 */
object Certs {
    /** What a certificate of the server is for: names such as `axiko.local` and IPv4 addresses. */
    class Names(val dns: List<String>, val ips: List<ByteArray>)

    /** Home networks and the machine itself: address and mask, as a name constraint wants them. */
    private val HOME = listOf(
        byteArrayOf(10, 0, 0, 0, 255.toByte(), 0, 0, 0),
        byteArrayOf(172.toByte(), 16, 0, 0, 255.toByte(), 240.toByte(), 0, 0),
        byteArrayOf(192.toByte(), 168.toByte(), 0, 0, 255.toByte(), 255.toByte(), 0, 0),
        byteArrayOf(127, 0, 0, 0, 255.toByte(), 0, 0, 0),
    )
    private val HOME_NAMES = listOf("local", "localhost")

    /** Whether the root may vouch for this address: a certificate naming any other is refused by browsers. */
    fun home(ip: ByteArray): Boolean = ip.size == 4 && HOME.any { net ->
        (0 until 4).all { (ip[it].toInt() and net[it + 4].toInt()) == net[it].toInt() }
    }

    // ---- DER ----------------------------------------------------------------------------------

    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val size = parts.sumOf { it.size }
        val out = ByteArrayOutputStream(size + 6)
        out.write(tag)
        when {
            size < 0x80 -> out.write(size)
            size < 0x100 -> { out.write(0x81); out.write(size) }
            size < 0x10000 -> { out.write(0x82); out.write(size shr 8); out.write(size and 0xff) }
            else -> { out.write(0x83); out.write(size shr 16); out.write((size shr 8) and 0xff); out.write(size and 0xff) }
        }
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun seq(vararg parts: ByteArray) = tlv(0x30, *parts)

    /** A whole number that is not negative, from its bytes. */
    private fun int(bytes: ByteArray): ByteArray {
        val kept = bytes.dropWhile { it.toInt() == 0 }.toByteArray()
        val trimmed = if (kept.isEmpty()) byteArrayOf(0) else kept
        return tlv(0x02, if (trimmed[0].toInt() < 0) byteArrayOf(0) + trimmed else trimmed)
    }

    private fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) {
            val groups = ArrayList<Int>()
            var rest = arc
            do {
                groups.add((rest and 0x7f).toInt())
                rest = rest shr 7
            } while (rest > 0)
            for (i in groups.indices.reversed()) out.write(groups[i] or if (i > 0) 0x80 else 0)
        }
        return tlv(0x06, out.toByteArray())
    }

    private fun octets(bytes: ByteArray) = tlv(0x04, bytes)
    private fun bits(bytes: ByteArray, unused: Int = 0) = tlv(0x03, byteArrayOf(unused.toByte()), bytes)

    /** A moment, the short way until 2050 and the long way after, as the standard has it. */
    private fun time(at: Long): ByteArray {
        val short = at < 2_524_608_000_000L
        val format = SimpleDateFormat(if (short) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return tlv(if (short) 0x17 else 0x18, format.format(Date(at)).toByteArray(Charsets.US_ASCII))
    }

    /** A name of one who holds or issues a certificate: an organisation and a common name. */
    fun name(common: String): ByteArray = seq(
        tlv(0x31, seq(oid("2.5.4.10"), tlv(0x0c, "Axiko".toByteArray()))),
        tlv(0x31, seq(oid("2.5.4.3"), tlv(0x0c, common.toByteArray()))),
    )

    private fun extension(id: String, critical: Boolean, value: ByteArray) =
        if (critical) seq(oid(id), tlv(0x01, byteArrayOf(0xff.toByte())), octets(value)) else seq(oid(id), octets(value))

    private fun keyId(key: PublicKey): ByteArray = MessageDigest.getInstance("SHA-256").digest(key.encoded).copyOf(20)

    private val ECDSA_SHA256 = seq(oid("1.2.840.10045.4.3.2"))
    private val FOR_SITES = seq(oid("1.3.6.1.5.5.7.3.1"))

    private fun certificate(
        serial: ByteArray, issuer: ByteArray, subject: ByteArray, from: Long, until: Long,
        key: PublicKey, extensions: List<ByteArray>, sign: (ByteArray) -> ByteArray,
    ): ByteArray {
        val body = seq(
            tlv(0xa0, int(byteArrayOf(2))),
            int(serial),
            ECDSA_SHA256,
            issuer,
            seq(time(from), time(until)),
            subject,
            key.encoded,
            tlv(0xa3, seq(*extensions.toTypedArray())),
        )
        return seq(body, ECDSA_SHA256, bits(sign(body)))
    }

    /**
     * The root: signs certificates of servers and nothing below them, for sites only, and only for
     * home addresses and names under `.local`.
     */
    fun root(common: String, key: PublicKey, serial: ByteArray, from: Long, until: Long, sign: (ByteArray) -> ByteArray): ByteArray {
        val subject = name(common)
        val permitted = HOME_NAMES.map { seq(tlv(0x82, it.toByteArray(Charsets.US_ASCII))) } + HOME.map { seq(tlv(0x87, it)) }
        return certificate(
            serial, subject, subject, from, until, key,
            listOf(
                extension("2.5.29.19", true, seq(tlv(0x01, byteArrayOf(0xff.toByte())), int(byteArrayOf(0)))),
                // It signs certificates and lists of the revoked ones.
                extension("2.5.29.15", true, bits(byteArrayOf(0x06), 1)),
                extension("2.5.29.37", false, FOR_SITES),
                extension("2.5.29.30", true, seq(tlv(0xa0, *permitted.toTypedArray()))),
                extension("2.5.29.14", false, octets(keyId(key))),
            ),
            sign,
        )
    }

    /** The server's own: for the names and addresses it is reached by, signed by the root. */
    fun server(
        common: String, key: PublicKey, names: Names, serial: ByteArray, from: Long, until: Long,
        issuer: ByteArray, issuerKey: PublicKey, sign: (ByteArray) -> ByteArray,
    ): ByteArray {
        val alt = names.dns.map { tlv(0x82, it.toByteArray(Charsets.US_ASCII)) } + names.ips.map { tlv(0x87, it) }
        return certificate(
            serial, issuer, name(common), from, until, key,
            listOf(
                extension("2.5.29.19", true, seq()),
                // It signs the handshake.
                extension("2.5.29.15", true, bits(byteArrayOf(0x80.toByte()), 7)),
                extension("2.5.29.37", false, FOR_SITES),
                extension("2.5.29.17", false, seq(*alt.toTypedArray())),
                extension("2.5.29.14", false, octets(keyId(key))),
                extension("2.5.29.35", false, seq(tlv(0x80, keyId(issuerKey)))),
            ),
            sign,
        )
    }

    /** A serial number nobody could guess, and never negative. */
    fun serial(random: java.security.SecureRandom): ByteArray = ByteArray(16).also {
        random.nextBytes(it)
        it[0] = ((it[0].toInt() and 0x7f) or 0x01).toByte()
    }

    /** A fingerprint the way people compare them: `AB:CD:…`. */
    fun print(certificate: ByteArray, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(certificate).joinToString(":") { "%02X".format(it) }
}
