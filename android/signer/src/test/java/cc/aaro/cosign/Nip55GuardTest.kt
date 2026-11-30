package cc.aaro.cosign

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What NIP-55 keeps about each app without asking (Nip55Guard): a no, its certificate, its limits, its bursts. */
class Nip55GuardTest {
    private var t = 1_000_000L
    private val kv = HashMap<String, String>()
    private val memory = Nip55Memory(object : Nip55Memory.Store {
        override fun get(k: String) = kv[k]
        override fun put(k: String, v: String?) { if (v == null) kv.remove(k) else kv[k] = v }
    }) { t }

    @Test fun aNoIsKeptForADayAndApartForConnectAndMessages() {
        memory.declineConnect("a")
        assertTrue(memory.declinedConnect("a"))
        assertFalse(memory.declinedDms("a"))
        assertFalse(memory.declinedConnect("b"))
        memory.declineDms("a")
        t += Nip55Memory.DECLINE_FOR_MS - 1
        assertTrue(memory.declinedConnect("a")); assertTrue(memory.declinedDms("a"))
        t += 2
        assertFalse(memory.declinedConnect("a")); assertFalse(memory.declinedDms("a"))
    }

    @Test fun removingTheAppForgetsTheNoAndThePin() {
        memory.declineConnect("a"); memory.declineDms("a"); memory.pin("a", Nip55Caller.Certs(setOf("c1"), setOf("c1")))
        memory.forget("a")
        assertFalse(memory.declinedConnect("a")); assertFalse(memory.declinedDms("a"))
        assertTrue(memory.check("a", Nip55Caller.Certs(setOf("other"), setOf("other")), connected = false))
    }

    @Test fun certificatePin() {
        val mine = Nip55Caller.Certs(setOf("c1"), setOf("c1"))
        // Not connected: nothing kept yet.
        assertTrue(memory.check("a", mine, connected = false))
        assertTrue(memory.check("a", Nip55Caller.Certs(setOf("evil"), setOf("evil")), connected = false))
        // Connected before pins: pinned on this use.
        assertTrue(memory.check("a", mine, connected = true))
        assertTrue(memory.check("a", mine, connected = true))
        assertFalse(memory.check("a", Nip55Caller.Certs(setOf("evil"), setOf("evil")), connected = true))
        // Rotated by its developer from the pinned one: fine, and the new one is kept.
        assertTrue(memory.check("a", Nip55Caller.Certs(setOf("c2"), setOf("c1", "c2")), connected = true))
        assertFalse(memory.check("a", mine, connected = true))
        // Unreadable: not held against it.
        assertTrue(memory.check("a", null, connected = true))
    }

    @Test fun burstPausesAfterTheLimitAndOnlyForThatApp() {
        val b = Nip55Burst { t }
        repeat(Nip55Burst.MAX) { assertEquals(Nip55Burst.Verdict.SIGN, b.signing("a").verdict) }
        val over = b.signing("a")
        assertEquals(Nip55Burst.Verdict.PAUSED, over.verdict)
        assertEquals(Nip55Burst.MAX + 1, over.count)
        assertEquals(Nip55Burst.MAX + 2, b.signing("a").count)
        assertEquals(Nip55Burst.Verdict.SIGN, b.signing("b").verdict)
        b.allow("a")
        repeat(200) { assertEquals(Nip55Burst.Verdict.SIGN, b.signing("a").verdict) }
        t += Nip55Burst.ALLOW_FOR_MS + 1
        repeat(Nip55Burst.MAX) { b.signing("a") }
        assertEquals(Nip55Burst.Verdict.PAUSED, b.signing("a").verdict)
        b.stop("a")
        assertEquals(Nip55Burst.Verdict.STOPPED, b.signing("a").verdict)
        t += Nip55Burst.STOP_FOR_MS + 1
        assertEquals(Nip55Burst.Verdict.SIGN, b.signing("a").verdict)
    }

    @Test fun burstSpreadOverMinutesIsFine() {
        val b = Nip55Burst { t }
        repeat(500) { t += 2_000; assertEquals(Nip55Burst.Verdict.SIGN, b.signing("a").verdict) }
    }

    @Test fun anUnansweredPauseEndsWhenTheAppGoesQuiet() {
        val b = Nip55Burst { t }
        repeat(Nip55Burst.MAX + 1) { b.signing("a") }
        t += Nip55Burst.WINDOW_MS + 1
        assertEquals(Nip55Burst.Verdict.SIGN, b.signing("a").verdict)
    }

    @Test fun oneRequestAtATimePerApp() {
        val limits = Nip55Limits(limitMs = 5_000)
        val inside = AtomicInteger(); val most = AtomicInteger()
        val threads = List(6) {
            Thread {
                limits.run("a", "sign_event") {
                    most.accumulateAndGet(inside.incrementAndGet(), ::maxOf); Thread.sleep(20); inside.decrementAndGet()
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        assertEquals(1, most.get())
    }

    @Test fun tooSlowTimesOutAndTheNextOneWaitsForIt() {
        val limits = Nip55Limits(limitMs = 100)
        val release = CountDownLatch(1)
        assertEquals(Nip55Limits.Outcome.TimedOut, limits.run("a", "sign_event") { release.await(5, TimeUnit.SECONDS) })
        // Still in flight: the app's next request waits for it, and runs out of time too.
        assertEquals(Nip55Limits.Outcome.TimedOut, limits.run("a", "nip44_decrypt") { "x" })
        // Another app isn't held up.
        assertEquals(Nip55Limits.Outcome.Done("y"), limits.run("b", "nip44_decrypt") { "y" })
        release.countDown()
        Thread.sleep(50)
        assertEquals(Nip55Limits.Outcome.Done("z"), limits.run("a", "nip44_decrypt") { "z" })
    }

    @Test(expected = IllegalStateException::class) fun whatItThrowsIsThrown() {
        Nip55Limits(limitMs = 1_000).run("a", "sign_event") { error("no") }
    }
}
