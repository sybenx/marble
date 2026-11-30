package cc.aaro.cosign.core

import cc.aaro.keykin.core.Device
import cc.aaro.keykin.core.Held
import cc.aaro.keykin.core.KeykinException
import cc.aaro.keykin.core.Me
import cc.aaro.keykin.core.N
import cc.aaro.keykin.core.Piece
import cc.aaro.keykin.core.Secp
import cc.aaro.keykin.core.Send
import cc.aaro.keykin.core.random
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * A box account whose box is away, on a phone that still keeps the whole key: the phone answers alone. A box that
 * answered (a Yes it wants, a fingerprint, a revoked site, this phone blocked) is never stood in for.
 */
class BoxDownTest {
    private val nsec = random(32)
    private val me = Me(random(32), "Test phone", null)
    private val peer = Secp.pub(random(32))

    /** A box account for [nsec] (its even-y form, as a box holds it), with this phone's piece. */
    private fun held(addr: String): Held {
        var a0 = BigInteger(1, nsec).mod(N)
        if (Secp.mulG(a0).startsWith("03")) a0 = N.subtract(a0)
        val a1 = BigInteger(1, random(32)).mod(N)
        val c = listOf(Secp.mulG(a0), Secp.mulG(a1))
        return Held(Piece(c, 1, a0.add(a1).mod(N)), c[0].substring(2), Secp.pub(random(32)), addr)
    }

    private fun refusing(code: String): Send = { JSONObject().put("error", code).put("why", "the box said so") }
    private var stoodIn = 0
    private fun whole(): () -> ByteArray = { stoodIn++; Secp.ecdhX(nsec, peer) }

    @Test fun anUnreachableBoxIsStoodInForByTheWholeKey() {
        // Nothing listens on port 1: the request fails to connect, as with the box off or no network.
        val h = held("http://127.0.0.1:1")
        var heard: Throwable? = null
        val x = BoxDown.orWhole({ Device.sharedX(me, h, peer, Device.http(h.addr)) }, { whole() }, { heard = it })
        assertArrayEquals(Secp.ecdhX(nsec, peer), x)
        assertEquals(1, stoodIn)
        assertEquals("no_box", (heard as KeykinException).code)
    }

    @Test fun somethingInTheWayThatIsNotTheBoxCountsAsAway() {
        // A proxy's error page instead of the box's JSON.
        val h = held("https://box.example")
        val x = BoxDown.orWhole({ Device.sharedX(me, h, peer, send = { throw org.json.JSONException("<html>502</html>") }) }, { whole() })
        assertArrayEquals(Secp.ecdhX(nsec, peer), x)
    }

    @Test fun whatTheBoxSaidStands() {
        val h = held("https://box.example")
        for (code in listOf("needs_tap", "needs_fingerprint", "revoked", "blocked", "not_allowed", "dated_ahead", "unknown_member")) {
            try {
                BoxDown.orWhole({ Device.sharedX(me, h, peer, refusing(code)) }, { whole() })
                fail("$code was stood in for")
            } catch (e: KeykinException) { assertEquals(code, e.code) }
        }
        assertEquals("the whole key never answered for a box that answered", 0, stoodIn)
    }

    @Test fun withNoWholeKeyTheBoxBeingAwayIsSaid() {
        val h = held("http://127.0.0.1:1")
        try {
            BoxDown.orWhole({ Device.sharedX(me, h, peer, Device.http(h.addr)) }, { null })
            fail("signed with no key")
        } catch (e: KeykinException) { assertEquals("no_box", e.code) }
    }

    @Test fun whatCountsAsAway() {
        assertTrue(BoxDown.unreachable(KeykinException("no_box")))
        assertTrue(BoxDown.unreachable(java.net.SocketTimeoutException()))
        assertFalse(BoxDown.unreachable(KeykinException("needs_tap")))
        assertFalse(BoxDown.unreachable(KeykinException("cancelled")))
        assertFalse(BoxDown.unreachable(IllegalStateException("x")))
    }
}
