package app.axiko

import app.axiko.sense.Leases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeasesTest {
    private var time = 1_000L
    private val leases = Leases { time }

    @Test
    fun aWatcherThatStopsAskingIsForgotten() {
        assertTrue(leases.renew("state", 5_000))
        assertTrue(leases.wanted("state"))
        time += 4_999
        assertEquals(setOf("state"), leases.alive())
        time += 1
        assertFalse(leases.wanted("state"))
        assertEquals(emptySet<String>(), leases.alive())
    }

    @Test
    fun askingAgainKeepsItGoing() {
        assertTrue(leases.renew("state", 5_000))
        time += 4_000
        assertFalse(leases.renew("state", 5_000))
        time += 4_000
        assertTrue(leases.wanted("state"))
        time += 1_000
        assertFalse(leases.wanted("state"))
        // Wanted anew after it lapsed: the caller starts listening again.
        assertTrue(leases.renew("state", 5_000))
    }

    @Test
    fun aShorterAskDoesNotCutALongerOne() {
        leases.renew("sensor:light", 20_000)
        leases.renew("sensor:light", 5_000)
        time += 10_000
        assertTrue(leases.wanted("sensor:light"))
    }

    @Test
    fun eachNameLapsesOnItsOwn() {
        leases.renew("state", 20_000)
        leases.renew("sensor:light", 5_000)
        time += 6_000
        assertEquals(setOf("state"), leases.alive())
        leases.drop("state")
        assertEquals(emptySet<String>(), leases.alive())
    }
}
