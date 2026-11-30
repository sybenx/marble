package cc.aaro.cosign

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the sheet reads what an app or a page sent (Nip55Request's companion). */
class Nip55ReadTest {
    @Test fun nip04PayloadKeepsItsIv() {
        val (payload, q) = Nip55Request.splitLink("abc+/=?iv=XYZ==?type=nip04_decrypt&pubkey=ff&callbackUrl=https%3A%2F%2Fsite.example%2F%3Fr%3D")
        assertEquals("abc+/=?iv=XYZ==", payload)
        assertEquals("nip04_decrypt", q["type"])
        assertEquals("ff", q["pubkey"])
        assertEquals("https://site.example/?r=", q["callbackUrl"])
    }

    @Test fun plainLinks() {
        assertEquals("%7B%22kind%22%3A1%7D" to mapOf("type" to "sign_event", "callbackUrl" to "https://a.example/"),
            Nip55Request.splitLink("%7B%22kind%22%3A1%7D?type=sign_event&callbackUrl=https://a.example/"))
        assertEquals("" to mapOf("type" to "get_public_key"), Nip55Request.splitLink("?type=get_public_key"))
        assertEquals("just-a-payload?iv=x" to emptyMap<String, String>(), Nip55Request.splitLink("just-a-payload?iv=x"))
    }

    @Test fun permissionsAskingForMessages() {
        assertTrue(Nip55Request.asksForMessages("""[{"type":"sign_event","kind":22242},{"type":"nip44_decrypt"}]"""))
        assertTrue(Nip55Request.asksForMessages("""[{"type":"NIP04_ENCRYPT"}]"""))
        assertTrue(Nip55Request.asksForMessages("""[{"type":"decrypt_zap_event"}]"""))
        assertFalse(Nip55Request.asksForMessages("""[{"type":"sign_event","kind":1}]"""))
        assertFalse(Nip55Request.asksForMessages(null))
        assertFalse(Nip55Request.asksForMessages("not json"))
    }

    @Test fun currentUserAsNpubOrHex() {
        val hex = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
        assertEquals(hex, peerKey("npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"))
        assertEquals(hex, peerKey(hex.uppercase()))
    }
}
