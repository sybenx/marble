package cc.aaro.keykin.core

import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The site signer against a relay on this machine: requests sent while it was away are answered once (also
 * after a restart), a dropped relay comes back, NIP-04 sites are answered in NIP-04, and the NIP-46 replies.
 */
class SiteSignerRelayTest {
    private val account = "a".repeat(64)
    private val started = ArrayList<SiteSigner>()
    private val relays = ArrayList<FakeRelay>()
    @After fun tearDown() { started.forEach { it.stop() }; relays.forEach { it.close() } }

    private fun relay() = FakeRelay().also { relays += it }
    private fun now() = System.currentTimeMillis() / 1000
    private fun state(vararg sites: Pair<String, List<String>>) = SiteSigner.fresh().put("clients", JSONArray().apply {
        for ((key, rs) in sites) put(JSONObject().put("key", key).put("relays", JSONArray(rs)).put("added", 1).put("used", 1).put("grant", "0".repeat(32)).put("via", "A scanned code").put("origin", "site.example"))
    })
    private var lastSaved: JSONObject? = null
    private fun signer(st: JSONObject) = SiteSigner({ account }, { _, m, _ -> "did:$m" }, st, {}, {}, { null }, { lastSaved = JSONObject(it.toString()) }).also { started += it }

    /** A site: its own key, asking in NIP-44 or (nip04) the old way. */
    private class Site(val signer: String, val nip04: Boolean = false) {
        val sk = random(32); val pub = Secp.pub(sk)
        private fun aes(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(mode, SecretKeySpec(Secp.ecdhX(sk, signer), "AES"), IvParameterSpec(iv)) }
        fun request(method: String, vararg params: String, at: Long = System.currentTimeMillis() / 1000): JSONObject {
            val body = JSONObject().put("id", hex(random(8))).put("method", method).put("params", JSONArray(params.toList())).toString()
            val content = if (nip04) { val iv = random(16); Base64.getEncoder().encodeToString(aes(Cipher.ENCRYPT_MODE, iv).doFinal(utf8(body))) + "?iv=" + Base64.getEncoder().encodeToString(iv) }
                else Nip44.encrypt(body, Nip44.conversationKey(Secp.ecdhX(sk, signer)))
            val tags = listOf(listOf("p", signer)); val id = eventId(pub, at, 24133, tags, content)
            return JSONObject().put("id", id).put("pubkey", pub).put("created_at", at).put("kind", 24133).put("tags", JSONArray(tags.map { JSONArray(it) })).put("content", content).put("sig", Secp.schnorrSign(unhex(id), sk))
        }
        fun read(ev: JSONObject): JSONObject {
            val c = ev.getString("content")
            return JSONObject(if ("?iv=" in c) c.split("?iv=").let { (ct, iv) -> String(aes(Cipher.DECRYPT_MODE, Base64.getDecoder().decode(iv)).doFinal(Base64.getDecoder().decode(ct))) }
                else Nip44.decrypt(c, Nip44.conversationKey(Secp.ecdhX(sk, signer))))
        }
    }
    private fun FakeRelay.reply(timeoutMs: Long = 5000): JSONObject? = published.poll(timeoutMs, TimeUnit.MILLISECONDS)
    private fun FakeRelay.req(timeoutMs: Long = 5000): JSONObject? = reqs.poll(timeoutMs, TimeUnit.MILLISECONDS)
    private fun until(ms: Long = 5000, f: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (f()) return true; Thread.sleep(50) }; return f() }

    /** A signer with one site on the list (its key made against this signer's), listening on [rs]. */
    private fun withSite(rs: List<String>, nip04: Boolean = false, st: JSONObject = SiteSigner.fresh()): Pair<SiteSigner, Site> {
        val s = signer(st); val me = Site(s.pubkey, nip04)
        st.put("clients", state(me.pub to rs).getJSONArray("clients"))
        return s to me
    }

    @Test fun nip04RequestsAreAnsweredInNip04AndNip44InNip44() {
        val r = relay(); val s = signer(SiteSigner.fresh())
        val old = Site(s.pubkey, nip04 = true); val new = Site(s.pubkey)
        s.answer(old.pub, "connect", listOf(s.pubkey, s.mint("a.example", listOf(r.url)).getString("t")))
        s.answer(new.pub, "connect", listOf(s.pubkey, s.mint("b.example", listOf(r.url)).getString("t")))
        s.start(); assertNotNull(r.req())
        r.publish(old.request("ping"))
        val a = r.reply()!!
        assertTrue("answered the way it asked", "?iv=" in a.getString("content"))
        assertEquals("pong", old.read(a).getString("result"))
        r.publish(new.request("get_public_key"))
        val b = r.reply()!!
        assertTrue("?iv=" !in b.getString("content"))
        assertEquals(account, new.read(b).getString("result"))
    }

    @Test fun aBunkerConnectIsAckedAndOneForAnotherSignerIsQuietlyRefused() {
        val s = signer(SiteSigner.fresh()); val site = Site(s.pubkey)
        val secret = Regex("secret=([0-9a-f]+)").find(s.bunker(listOf("wss://r.example")))!!.groupValues[1]
        val e = try { s.answer(site.pub, "connect", listOf("b".repeat(64), secret)); null } catch (e: KeykinException) { e }
        assertEquals("wrong_signer", e?.code)
        assertTrue("not signed in", s.sites().isEmpty())
        // The ticket wasn't spent on the mismatch.
        assertEquals("ack", s.answer(site.pub, "connect", listOf(s.pubkey, secret)))
        assertEquals(site.pub, s.sites().single().key)
        // Asked again later: still ack, and a mismatch still refused.
        assertEquals("ack", s.answer(site.pub, "connect", listOf(s.pubkey)))
        assertEquals("wrong_signer", try { s.answer(site.pub, "connect", listOf("b".repeat(64))); null } catch (e: KeykinException) { e.code })
    }

    @Test fun switchRelaysSaysTheSitesRelaysAndLogoutAcksSignsOutAndLetsTheRelayGo() {
        val r = relay(); val (s, me) = withSite(listOf(r.url))
        assertEquals(JSONArray(listOf(r.url)).toString(), s.answer(me.pub, "switch_relays", emptyList()))
        s.start(); assertNotNull(r.req()); assertTrue(until { r.open() == 1 })
        r.publish(me.request("logout"))
        assertEquals("ack", me.read(r.reply()!!).getString("result"))
        assertTrue("signed out", until { s.sites().isEmpty() })
        assertTrue("its relay let go", until { r.open() == 0 })
        Thread.sleep(1500)
        assertEquals("and not opened again", 0, r.open())
        assertEquals(1, r.connects.get())
    }

    @Test fun aListenResumesJustBeforeTheNewestRequestButNotFromLongAgo() {
        val t = 1_800_000_000L
        fun since(v: Long?) = signer(SiteSigner.fresh().apply { if (v != null) put("since", v) }).apply { clock = { t } }.since()
        assertEquals("never listened: just now", t - SiteSigner.FIRST_SINCE_SECONDS, since(null))
        assertEquals(t - 300 - SiteSigner.RESUME_MARGIN_SECONDS, since(t - 300))
        assertEquals("days ago: an hour at most", t - SiteSigner.LOOKBACK_SECONDS, since(t - 5 * 86400))
        assertEquals("never ahead", t, since(t + 500))
    }

    @Test fun aRequestSentWhileAwayIsAnsweredOnceEvenAfterARestart() {
        val r = relay(); val (s1, me) = withSite(listOf(r.url), st = SiteSigner.fresh().put("since", now() - 600))
        r.stored += me.request("sign_event", "{}", at = now() - 120)        // sent while the phone slept
        s1.start()
        val f = r.req()!!
        assertTrue(f.getLong("since") <= now() - 120)
        assertEquals("did:sign_event", me.read(r.reply()!!).getString("result"))
        s1.stop()
        // The app restarts with what was saved: it listens from just before that request, and doesn't answer it again.
        val saved = lastSaved!!
        assertTrue(saved.getLong("since") >= now() - 125)
        val s2 = signer(JSONObject(saved.toString()))
        s2.start(); assertNotNull(r.req())
        assertNull("answered once", r.reply(1500))
        // A new one still is.
        r.publish(me.request("ping"))
        assertEquals("pong", me.read(r.reply()!!).getString("result"))
    }

    @Test fun aDroppedRelayComesBackAndTheRequestSentMeanwhileIsAnswered() {
        val r = relay(); val (s, me) = withSite(listOf(r.url))
        s.start(); assertNotNull(r.req())
        r.publish(me.request("ping")); assertNotNull(r.reply())
        r.dropAll()
        r.stored += me.request("get_public_key")                      // while it was down
        assertNotNull("came back by itself", r.req(5000))
        assertEquals(account, me.read(r.reply()!!).getString("result"))
        assertNull("the first one not again", r.reply(500))
        assertEquals(2, r.connects.get())
    }

    @Test fun signingOutASiteLetsGoOfTheRelaysOnlyItUsed() {
        val r1 = relay(); val r2 = relay()
        val a = "c".repeat(64); val b = "e".repeat(64)
        val s = signer(state(a to listOf(r1.url, r2.url), b to listOf(r2.url)))
        s.start()
        assertTrue(until { r1.open() == 1 && r2.open() == 1 })
        s.signOut(a)
        assertTrue("its own relay closed", until { r1.open() == 0 })
        assertEquals("the shared one kept", 1, r2.open())
        assertEquals(1 to 1, s.relaysUp())
    }

    @Test fun retriesWaitLongerEachTimeUpToAMinuteWithJitter() {
        assertEquals(1000, SiteSigner.retryDelayMs(0, 1.0))
        assertEquals(500, SiteSigner.retryDelayMs(0, 0.0))
        assertEquals(8000, SiteSigner.retryDelayMs(3, 1.0))
        assertEquals(60_000, SiteSigner.retryDelayMs(6, 1.0))
        assertEquals(60_000, SiteSigner.retryDelayMs(500, 1.0))
        assertEquals(30_000, SiteSigner.retryDelayMs(500, 0.0))
    }

    @Test fun whatIsRememberedAsAnsweredStaysBounded() {
        val (s, me) = withSite(listOf("wss://r.example"))
        val sent = ArrayList<String>()
        val ws = object : WebSocket {
            override fun send(text: String) = sent.add(text)
            override fun send(bytes: ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
            override fun queueSize() = 0L
            override fun request() = Request.Builder().url("wss://r.example").build()
        }
        val t = now()
        repeat(SiteSigner.SEEN_MAX + 300) { s.onEvent(ws, JSONObject().put("id", hex(random(32))).put("pubkey", me.pub).put("kind", 24133).put("created_at", t).put("content", "junk")) }
        assertEquals(SiteSigner.SEEN_MAX, s.seenCount())
        val ping = me.request("ping")
        s.onEvent(ws, ping); s.onEvent(ws, ping)
        assertEquals("the same request twice is answered once", 1, sent.size)
        assertTrue(lastSaved!!.getJSONArray("seen").length() <= SiteSigner.SEEN_SAVED_MAX)
    }

    private fun freePort() = java.net.ServerSocket(0).use { it.localPort }

    /** A nostrconnect sign-in whose relay is down at first and comes up while it waits gets through. */
    @Test fun nostrConnectReachesARelayThatComesUpWhileItWaits() {
        val port = freePort(); val url = "ws://127.0.0.1:$port"
        val s = signer(SiteSigner.fresh()); val site = Site(s.pubkey)
        var r: FakeRelay? = null
        Thread { Thread.sleep(3000); r = FakeRelay(port = port).also { relays += it } }.start()
        s.acceptNostrConnect(site.pub, listOf(url), "the-secret", "site.example")
        assertTrue(until { r?.published?.isNotEmpty() == true })
        assertEquals("the-secret", site.read(r!!.published.poll()!!).getString("result"))
    }

    /** No relay reached: the refusal says, for the error log, which relays and why. */
    @Test fun nostrConnectThatReachesNoRelaySaysWhy() {
        val url = "ws://127.0.0.1:${freePort()}"
        val s = signer(SiteSigner.fresh()); val site = Site(s.pubkey)
        val e = try { s.acceptNostrConnect(site.pub, listOf(url), "x", "site.example"); null } catch (e: KeykinException) { e }
        assertEquals("no_relay", e!!.code)
        assertTrue(e.message!!, url in e.message!! && "ConnectException" in e.message!!)
        assertTrue("signed out again", s.sites().isEmpty())
    }
}
