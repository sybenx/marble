package cc.aaro.keykin.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.URL
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * The trunk of the release gate (tools/trunk-smoke.sh): this device and a real, throwaway Keykin box sign together,
 * on the JVM, with no emulator. Skipped in ordinary unit runs; the gate starts the box (android/tools/vaults-box.ts)
 * and sets TRUNK_SMOKE_BOX to its setup-code server (http://127.0.0.1:7461), and KEYKIN_FROSTLIB to the desktop
 * FROST library. In the gate a missing library fails rather than skips.
 *
 *  - a new account (Device.create, as on a phone): a kind-1 note signed with FROST verifies against the account key;
 *  - an imported key (tier 1 keeps the whole key): its child for a label, made with the box, signs a note that verifies
 *    against the child key only, and the whole key here makes the same child and the same signature key;
 *  - emptying the follow list is held: the box answers needs_fingerprint, even with a tap, and nothing is signed.
 */
class BoxSignSmokeTest {
    private val codes = System.getenv("TRUNK_SMOKE_BOX") ?: ""

    /** A device here with a software chip key (the box checks only a P-256 signature for the fingerprint). */
    private class Dev(name: String) {
        private val chipKey = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val me = Me(random(32), name, Der.compressed(chipKey.public as ECPublicKey))
        val fp: Fingerprint = { b -> Der.toCompact(Signature.getInstance("SHA256withECDSA").apply { initSign(chipKey.private); update(b) }.sign()) }
    }

    private fun setupCode(): Qr = Texts.qr(URL("$codes/code?local=1").readText())
    private fun verifies(ev: org.json.JSONObject, key: String) = Secp.schnorrVerify(ev.getString("sig"), unhex(ev.getString("id")), key)
    private fun code(f: () -> Unit): String = try { f(); "signed" } catch (e: KeykinException) { e.code }

    private fun ready() {
        assumeTrue("TRUNK_SMOKE_BOX not set: run tools/trunk-smoke.sh", codes.isNotEmpty())
        assertNotNull("KEYKIN_FROSTLIB must name the desktop FROST library in the gate", System.getProperty("keykin.frostlib"))
    }

    @Test fun aNewAccountSignsANoteWithTheBox() {
        ready()
        val d = Dev("Trunk smoke phone")
        val qr = setupCode()
        val h = Device.create(d.me, qr, Device.http(qr.addr))
        val ev = Device.sign(d.me, h, 1, "trunk smoke: a note", send = Device.http(h.addr))
        assertEquals(h.npub, ev.getString("pubkey"))
        assertEquals(ev.getString("id"), eventId(h.npub, ev.getLong("created_at"), 1, emptyList(), "trunk smoke: a note"))
        assertTrue("the box's FROST signature verifies against the account key (BIP-340)", verifies(ev, h.npub))
        assertFalse(verifies(ev, Secp.pub(random(32))))
    }

    @Test fun aChildSignsAsItselfInBothTiers() {
        ready()
        val d = Dev("Trunk smoke phone")
        val nsec = random(32)
        val qr = setupCode()
        val h = Device.importKey(d.me, qr, hex(nsec), Device.http(qr.addr))
        val send = Device.http(h.addr)
        // Tier 2: the child made with the box, and a note signed as it.
        val child = Device.makeChild(d.me, h, "home", send)
        assertNotEquals(h.npub, child.npub)
        val ev = Device.sign(d.me, h, 1, "trunk smoke: from home", send = send, child = child)
        assertEquals(child.npub, ev.getString("pubkey"))
        assertTrue("the child's note verifies against the child key", verifies(ev, child.npub))
        assertFalse("and not against the account's", verifies(ev, h.npub))
        // Tier 1: the whole key kept here makes the same child, and signs as it.
        assertEquals(child, Children.local(nsec, "home"))
        val s = Children.localSecret(nsec, Children.tweakOf(child.t))
        try {
            assertEquals(child.npub, Secp.pub(s))
            val id = eventId(child.npub, 1, 1, emptyList(), "tier 1")
            assertTrue(Secp.schnorrVerify(Secp.schnorrSign(unhex(id), s), unhex(id), child.npub))
        } finally { s.fill(0) }
    }

    @Test fun emptyingTheFollowListIsHeld() {
        ready()
        val d = Dev("Trunk smoke phone")
        val qr = setupCode()
        val h = Device.create(d.me, qr, Device.http(qr.addr))
        val send = Device.http(h.addr)
        // A follow list with people in it signs, and the box keeps it to compare with.
        val follows = List(5) { listOf("p", Secp.pub(random(32))) }
        val list = Device.sign(d.me, h, 3, "", follows, send = send)
        assertTrue(verifies(list, h.npub))
        // The same list emptied (kind 3, no p tags) is never done by accident: not with a tap, only with the fingerprint.
        assertEquals("needs_fingerprint", code { Device.sign(d.me, h, 3, "", emptyList(), send = send) })
        assertEquals("needs_fingerprint", code { Device.sign(d.me, h, 3, "", emptyList(), send = send, tapped = true) })
        val held = try { Device.sign(d.me, h, 3, "", emptyList(), send = send, tapped = true); null } catch (e: KeykinException) { e }
        assertTrue("the box says what would be lost: ${held?.why}", held?.why?.contains("follow list", ignoreCase = true) == true)
        // A device without a chip key is told it can't do this at all.
        val nochip = Me(random(32), "No chip", null)
        val qr2 = setupCode()
        val h2 = Device.create(nochip, qr2, Device.http(qr2.addr))
        Device.sign(nochip, h2, 3, "", follows, send = send)
        when (val c = code { Device.sign(nochip, h2, 3, "", emptyList(), send = send, tapped = true) }) {
            "no_chip_key", "needs_fingerprint" -> {}
            else -> fail("emptying the follow list from a device with no chip key: $c")
        }
        // With the fingerprint it signs (the hold is a question, not a wall).
        val wiped = Device.sign(d.me, h, 3, "", emptyList(), send = send, fp = d.fp)
        assertTrue(verifies(wiped, h.npub))
    }
}
