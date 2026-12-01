package app.axiko

import app.axiko.core.LanAccess
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanAccessTest {
    private var stored: String? = null
    private var time = 1_000_000L
    private val waits = ArrayList<Long>()

    /** A pause moves the clock, as a sleeping thread would find it moved. */
    private fun access() = LanAccess(load = { stored }, save = { stored = it }, now = { time }, pause = { waits.add(it); time += it })

    @Test
    fun aBrowserKeepsItsOwnSessionAndThePhoneKeepsOnlyItsHash() {
        val access = access()
        val first = access.open("Chrome, Windows", "192.168.1.5", "key")
        val second = access.open("Firefox, Linux", "192.168.1.6", "phone")
        assertNotEquals(first, second)
        assertFalse(stored!!.contains(first))
        assertFalse(stored!!.contains(second))

        assertEquals("Chrome, Windows", access.find(first)!!.label)
        assertNull(access.find("0".repeat(64)))
        assertNull(access.find(null))
        assertNull(access.find("short"))

        // Another start of the app reads the same browsers back.
        val again = access()
        assertEquals("phone", again.find(second)!!.how)
        assertEquals(2, again.list().length())
    }

    @Test
    fun oneBrowserIsShownOutWithoutTheOthers() {
        val access = access()
        val first = access.open("Chrome, Windows", "192.168.1.5", "key")
        val second = access.open("Firefox, Linux", "192.168.1.6", "key")
        assertTrue(access.close(access.find(first)!!.id))
        assertNull(access.find(first))
        assertNotNull(access.find(second))
        assertFalse(access.close("nobody"))
        access.closeAll()
        assertNull(access.find(second))
        assertEquals(0, JSONArray(stored).length())
    }

    @Test
    fun aBrowserNotSeenForLongIsForgotten() {
        val access = access()
        val old = access.open("Chrome, Windows", "192.168.1.5", "key")
        time += 40L * 24 * 60 * 60_000
        val fresh = access.open("Firefox, Linux", "192.168.1.6", "key")
        assertFalse(access.forget(0))
        assertTrue(access.forget(30))
        assertNull(access.find(old))
        assertNotNull(access.find(fresh))
    }

    @Test
    fun aVisitIsWrittenDownNowAndThenNotEveryTime() {
        val access = access()
        val token = access.open("Chrome, Windows", "192.168.1.5", "key")
        val written = stored
        time += 60_000
        access.find(token)
        assertEquals(written, stored)
        time += 10 * 60_000
        access.find(token)
        assertNotEquals(written, stored)
        assertEquals(time, access().find(token)!!.seen)
    }

    @Test
    fun guessingTheKeyGetsSlowerForTheAddressThatGuesses() {
        val access = access()
        assertFalse(access.keyFits("10.0.0.9", null, "secret"))
        assertTrue(waits.isEmpty())

        repeat(12) { assertFalse(access.keyFits("10.0.0.9", "guess$it", "secret")) }
        // The first miss costs nothing by itself; every next try waits out the miss before it.
        assertEquals(11, waits.size)
        assertEquals(LanAccess.wait(1), waits.first())
        assertEquals(LanAccess.wait(11), waits.last())
        assertTrue(waits.last() > waits.first())

        // Another address is not held back by it.
        waits.clear()
        assertTrue(access.keyFits("10.0.0.2", "secret", "secret"))
        assertTrue(waits.isEmpty())

        // The right key ends the count for its address.
        assertTrue(access.keyFits("10.0.0.9", "secret", "secret"))
        waits.clear()
        assertTrue(access.keyFits("10.0.0.9", "secret", "secret"))
        assertTrue(waits.isEmpty())
        assertTrue(LanAccess.wait(1000) <= 30_000)
    }

    @Test
    fun theOwnerLetsAnAskingBrowserIn() {
        val access = access()
        val asked = ArrayList<String>()
        val settled = ArrayList<String>()
        access.onAsk = { asked.add(it.ref) }
        access.onSettled = { settled.add(it.ref + ":" + it.state) }

        val ask = access.ask("Chrome, Windows", "192.168.1.5")
        assertEquals(listOf(ask.ref), asked)
        assertTrue(Regex("\\d{4}").matches(ask.code))
        assertEquals(LanAccess.WAITING to null, access.poll(ask.id))
        // The phone names an ask by its reference; the browser's own secret is not that.
        assertNotEquals(ask.id, ask.ref)
        assertEquals(LanAccess.GONE to null, access.poll(ask.ref))

        assertNotNull(access.answer(ask.ref, true))
        assertEquals(listOf(ask.ref + ":allowed"), settled)
        val (state, token) = access.poll(ask.id)
        assertEquals(LanAccess.ALLOWED, state)
        assertEquals("phone", access.find(token)!!.how)
        // The token is handed over once.
        assertEquals(LanAccess.GONE to null, access.poll(ask.id))
        assertNull(access.answer(ask.ref, true))
    }

    @Test
    fun aRefusalHoldsTheAddressOffForAWhile() {
        val access = access()
        val ask = access.ask("Chrome, Windows", "192.168.1.5")
        access.answer(ask.ref, false)
        assertEquals(LanAccess.REFUSED to null, access.poll(ask.id))
        assertEquals(0, access.list().length())
        assertTrue(runCatching { access.ask("Chrome, Windows", "192.168.1.5") }.exceptionOrNull() is LanAccess.Refused)
        // Another address may ask, and this one may again later.
        access.ask("Firefox, Linux", "192.168.1.6")
        time += 6 * 60_000
        access.ask("Chrome, Windows", "192.168.1.5")
    }

    @Test
    fun asksAreFewShortLivedAndOnePerAddress() {
        val access = access()
        val settled = ArrayList<String>()
        access.onSettled = { settled.add(it.ref + ":" + it.state) }

        val first = access.ask("Chrome, Windows", "192.168.1.5")
        val again = access.ask("Chrome, Windows", "192.168.1.5")
        assertEquals(listOf(first.ref + ":gone"), settled)
        assertEquals(listOf(again.ref), access.waiting().map { it.ref })

        access.ask("a", "192.168.1.6")
        access.ask("b", "192.168.1.7")
        assertTrue(runCatching { access.ask("c", "192.168.1.8") }.exceptionOrNull() is LanAccess.Refused)

        // The browser gives up: the phone stops asking about it.
        settled.clear()
        access.cancel(again.id)
        assertEquals(listOf(again.ref + ":gone"), settled)
        assertEquals(2, access.waiting().size)

        // Unanswered asks go away by themselves.
        time += LanAccess.ASK_TTL + 1
        assertTrue(access.waiting().isEmpty())
        assertEquals(LanAccess.GONE to null, access.poll(again.id))
        assertNull(access.answer(again.ref, true))
    }

    @Test
    fun aBrowserIsNamedFromItsUserAgent() {
        assertEquals(
            "Chrome, Windows",
            LanAccess.label("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"),
        )
        assertEquals(
            "Edge, Windows",
            LanAccess.label("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"),
        )
        assertEquals("Firefox, Linux", LanAccess.label("Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0"))
        assertEquals(
            "Safari, macOS",
            LanAccess.label("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Safari/605.1.15"),
        )
        assertEquals(
            "Chrome, Android",
            LanAccess.label("Mozilla/5.0 (Linux; Android 16; SM-F946B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"),
        )
        assertEquals("", LanAccess.label("curl/8.9.1"))
        assertEquals("", LanAccess.label(null))
    }

    @Test
    fun aSessionOpenedOverHttpsIsMarkedAndTheMarkIsKept() {
        val access = access()
        val plain = access.open("Chrome, Windows", "192.168.1.5", "key")
        val secure = access.open("Firefox, Linux", "192.168.1.6", "phone")
        access.secure(secure)
        assertFalse(access.find(plain)!!.secure)
        assertTrue(access.find(secure)!!.secure)

        val again = access()
        assertTrue("The mark survives a restart", again.find(secure)!!.secure)
        assertFalse(again.find(plain)!!.secure)
        assertEquals(listOf(true, false), (0 until 2).map { again.list().getJSONObject(it).getBoolean("secure") }.sortedDescending())
        again.secure("no such token")
    }
}
