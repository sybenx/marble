package cc.aaro.keykin.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/**
 * A request that needs the fingerprint, from a device whose pieces are out of date (the keys were cycled while it was
 * away): the box answers `stale`, the device catches up and asks again, and the person is asked for the fingerprint
 * once, not once per try. Against a fake box that keeps to the real one's order: the epoch is checked first.
 */
class FingerprintOnceTest {
    private val me = Me(random(32), "Test phone", "02" + "00".repeat(32))
    private val boxSk = random(32)
    private val other = random(32)       // the device that cycled the keys
    private val a0 = BigInteger(1, random(32)).mod(N).let { if (Secp.mulG(it).startsWith("03")) N.subtract(it) else it }
    private val a1 = BigInteger(1, random(32)).mod(N)
    private val b1 = BigInteger(1, random(32)).mod(N)
    private val c0 = listOf(Secp.mulG(a0), Secp.mulG(a1))
    private val held = Held(Piece(c0, 1, a0.add(a1).mod(N)), c0[0].substring(2), Secp.pub(boxSk), "https://box.example")

    private var prompts = 0
    private val fp: Fingerprint = { prompts++; "00".repeat(64) }

    /** A box at [epoch]: 1 after a cycle this device missed, 0 when it is up to date. */
    private fun box(epoch: Int): Send = { req ->
        val body = req.getJSONObject("body")
        val c = if (epoch == 0) c0 else listOf(c0[0], Secp.mulG(a1.add(b1)))
        val boxShare = if (epoch == 0) a0.add(a1.multiply(BigInteger.TWO)) else a0.add(a1.add(b1).multiply(BigInteger.TWO))
        when {
            body.getString("op") == "caught_up" -> JSONObject().put("ok", true)
            body.optInt("epoch", -2) != epoch -> JSONObject().put("error", "stale").put("epoch", epoch).put("commitment", JSONArray(c))
                .put("catchups", JSONArray(if (epoch == 0) emptyList() else listOf(JSONObject().put("from", Secp.pub(other)).put("sealed", Seal.to(other, me.key, "cycle", scalarHex(b1))))))
            !req.has("fp") -> JSONObject().put("error", "needs_fingerprint")
            else -> JSONObject().put("ok", true).put("i", 2).put("share", Seal.to(boxSk, me.key, "reveal", scalarHex(boxShare.mod(N))))
        }
    }

    @Test fun aDeviceThatMissedACycleIsAskedOnce() {
        val nsec = Device.formNsec(me, held, fp, box(1))
        assertEquals(scalarHex(a0), nsec)
        assertEquals("one fingerprint prompt", 1, prompts)
        assertEquals(1, held.epoch)
    }

    @Test fun anUpToDateDeviceIsAskedOnce() {
        assertEquals(scalarHex(a0), Device.formNsec(me, held, fp, box(0)))
        assertEquals(1, prompts)
        assertEquals(0, held.epoch)
    }

    @Test fun aBoxThatIsAwayIsSaidBeforeThePrompt() {
        try { Device.formNsec(me, held, fp) { throw KeykinException("no_box") }; fail("formed with no box") }
        catch (e: KeykinException) { assertEquals("no_box", e.code) }
        assertEquals("no prompt for a request that can't go anywhere", 0, prompts)
    }

    @Test fun aBlockedDeviceIsToldWithoutAPrompt() {
        try { Device.formNsec(me, held, fp) { JSONObject().put("error", "blocked") }; fail("formed while blocked") }
        catch (e: KeykinException) { assertEquals("blocked", e.code) }
        assertEquals(0, prompts)
    }
}
