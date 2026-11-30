package cc.aaro.keykin.core

import cc.aaro.cosign.core.SiteScopes
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The trunk gate's NIP-46 round trip (tools/trunk-smoke.sh, step 3): a site, played here as a NIP-46 client with a key
 * of its own, talks to the site signer over a real WebSocket relay on 127.0.0.1, the way a web app does.
 *
 *  - nostrconnect://: the site shows a code with a secret and the perms it wants; the signer takes it (on an account of
 *    the site's own, the child for its origin, as "a new account" does) and the site gets the connect answer carrying
 *    its secret. get_public_key says the child, sign_event comes back signed as the child, ping is pong.
 *  - bunker://: the site sends connect with the link's secret and gets "ack"; another site trying the same secret is refused.
 *  - DMs off: nip44_encrypt to someone else is refused with the plain refusal and nothing is done; DMs on: NIP-44 and
 *    NIP-04 both ways, checked against the other person's own key.
 *  - a request sent while the app was stopped is answered when it starts again with what it saved.
 *  - with a box (TRUNK_SMOKE_BOX, as BoxSignSmokeTest): a site's sign_event is signed with FROST and verifies.
 *
 * What a site may do is decided by the app (Signer.siteAct, which needs Android); here [act] stands in for it with the
 * same switches (SiteScopes) and a whole key kept on this device (tier 1), so it runs in a few seconds with no box.
 */
class Nip46RoundTripSmokeTest {
    private val nsec = random(32)
    private val account = Secp.pub(nsec)
    private val started = ArrayList<SiteSigner>()
    private val closing = ArrayList<AutoCloseable>()
    @After fun tearDown() { started.forEach { it.stop() }; closing.reversed().forEach { try { it.close() } catch (_: Exception) { } } }

    private fun now() = System.currentTimeMillis() / 1000
    private fun relay() = FakeRelay(forward = true).also { closing += it }
    private fun verifies(ev: JSONObject, key: String) = Secp.schnorrVerify(ev.getString("sig"), unhex(ev.getString("id")), key)
    private fun child(place: String) = Children.local(nsec, place)

    /** Runs [f] with the secret a site signs as: the account's, or its place's child. Wiped after. */
    private fun <T> withKey(site: SiteSigner.Site, f: (ByteArray) -> T): T {
        val sk = site.place?.let { Children.localSecret(nsec, Children.tweakOf(child(it).t)) } ?: nsec.copyOf()
        try { return f(sk) } finally { sk.fill(0) }
    }
    val acted = LinkedBlockingQueue<String>()

    /** Signer.siteAct, on the JVM: the same switches, a whole key here. */
    private fun act(site: SiteSigner.Site, method: String, params: List<String>): String {
        val me = site.place?.let { child(it).npub } ?: account
        val ev = if (method == "sign_event") JSONObject(params[0]) else null
        SiteScopes.lacks(method, params, me, site.lists, site.dms, ev?.optInt("kind"))?.let { throw KeykinException(SiteScopes.refusal(it)) }
        acted += method
        return withKey(site) { sk ->
            when (method) {
                "sign_event" -> signed(me, ev!!, sk)
                "nip44_encrypt" -> Nip44.encrypt(params[1], Nip44.conversationKey(Secp.ecdhX(sk, params[0])))
                "nip44_decrypt" -> Nip44.decrypt(params[1], Nip44.conversationKey(Secp.ecdhX(sk, params[0])))
                "nip04_encrypt" -> Nip04.encrypt(sk, params[0], params[1])
                "nip04_decrypt" -> Nip04.decrypt(sk, params[0], params[1])
                else -> refuse("unsupported")
            }
        }
    }
    private fun signed(pub: String, ev: JSONObject, sk: ByteArray): String {
        val tags = ev.optJSONArray("tags")?.let { a -> List(a.length()) { i -> a.getJSONArray(i).let { t -> List(t.length()) { t.getString(it) } } } } ?: emptyList()
        val at = ev.optLong("created_at", now()); val kind = ev.getInt("kind"); val content = ev.optString("content")
        val id = eventId(pub, at, kind, tags, content)
        return JSONObject().put("id", id).put("pubkey", pub).put("created_at", at).put("kind", kind).put("tags", JSONArray(tags.map { JSONArray(it) }))
            .put("content", content).put("sig", Secp.schnorrSign(unhex(id), sk)).toString()
    }

    private var lastSaved: JSONObject? = null
    private fun signer(st: JSONObject = SiteSigner.fresh(), accountKey: String = account, doing: (SiteSigner.Site, String, List<String>) -> String = ::act) =
        SiteSigner({ accountKey }, doing, st, { lastSaved = JSONObject(it.toString()) }, {}, { place -> child(place).npub }).also { started += it }

    /** NIP-04 as sites use it: AES-256-CBC under the shared x, "<base64>?iv=<base64>". */
    private object Nip04 {
        private fun aes(sk: ByteArray, peer: String, mode: Int, iv: ByteArray) =
            Cipher.getInstance("AES/CBC/PKCS5Padding").apply { init(mode, SecretKeySpec(Secp.ecdhX(sk, peer), "AES"), IvParameterSpec(iv)) }
        fun encrypt(sk: ByteArray, peer: String, text: String): String {
            val iv = random(16)
            return Base64.getEncoder().encodeToString(aes(sk, peer, Cipher.ENCRYPT_MODE, iv).doFinal(utf8(text))) + "?iv=" + Base64.getEncoder().encodeToString(iv)
        }
        fun decrypt(sk: ByteArray, peer: String, c: String): String = c.split("?iv=").let { (ct, iv) ->
            String(aes(sk, peer, Cipher.DECRYPT_MODE, Base64.getDecoder().decode(iv)).doFinal(Base64.getDecoder().decode(ct)), Charsets.UTF_8)
        }
    }

    /**
     * A site: a NIP-46 client with its own key, on its own WebSocket to the relay. It hears kind 24133 sent to it, from
     * whoever turns out to be the signer (a nostrconnect site learns that from the connect answer).
     */
    private inner class Site(relayUrl: String, var signer: String? = null) : AutoCloseable {
        val sk = random(32); val pub = Secp.pub(sk)
        private val http = OkHttpClient()
        private val heard = LinkedBlockingQueue<JSONObject>()
        private val ready = java.util.concurrent.CountDownLatch(1)
        private val ws: WebSocket = http.newWebSocket(Request.Builder().url(relayUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONArray().put("REQ").put("site").put(JSONObject().put("kinds", JSONArray().put(24133)).put("#p", JSONArray().put(pub)).put("since", now() - 10)).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = JSONArray(text)
                when (m.optString(0)) {
                    "EOSE" -> ready.countDown()
                    "EVENT" -> {
                        val ev = m.getJSONObject(2); val from = ev.getString("pubkey"); val c = ev.getString("content")
                        val body = try { JSONObject(if ("?iv=" in c) Nip04.decrypt(sk, from, c) else Nip44.decrypt(c, Nip44.conversationKey(Secp.ecdhX(sk, from)))) } catch (_: Exception) { return }
                        heard += body.put("_from", from).put("_nip04", "?iv=" in c)
                    }
                }
            }
        })
        init { closing += this; assertTrue("the site reached the relay", ready.await(5, TimeUnit.SECONDS)) }

        /** Sends a request to the signer; returns its id. */
        fun send(method: String, vararg params: String, nip04: Boolean = false): String {
            val to = signer!!; val rid = hex(random(8))
            val body = JSONObject().put("id", rid).put("method", method).put("params", JSONArray(params.toList())).toString()
            val content = if (nip04) Nip04.encrypt(sk, to, body) else Nip44.encrypt(body, Nip44.conversationKey(Secp.ecdhX(sk, to)))
            val tags = listOf(listOf("p", to)); val at = now(); val id = eventId(pub, at, 24133, tags, content)
            val ev = JSONObject().put("id", id).put("pubkey", pub).put("created_at", at).put("kind", 24133).put("tags", JSONArray(tags.map { JSONArray(it) }))
                .put("content", content).put("sig", Secp.schnorrSign(unhex(id), sk))
            ws.send(JSONArray().put("EVENT").put(ev).toString())
            return rid
        }
        /** The answer to request [rid] (or, with null, the next thing heard). */
        fun answer(rid: String?, ms: Long = 10_000): JSONObject {
            val end = System.currentTimeMillis() + ms
            while (true) {
                val left = end - System.currentTimeMillis()
                val b = (if (left > 0) heard.poll(left, TimeUnit.MILLISECONDS) else null) ?: throw AssertionError("no answer to ${rid ?: "anything"} in $ms ms")
                if (rid == null || b.optString("id") == rid) return b
            }
        }
        /** Nothing more heard for [ms]. */
        fun quiet(ms: Long) = heard.poll(ms, TimeUnit.MILLISECONDS)
        fun call(method: String, vararg params: String, nip04: Boolean = false) = answer(send(method, *params, nip04 = nip04))
        fun result(method: String, vararg params: String, nip04: Boolean = false): String =
            call(method, *params, nip04 = nip04).let { assertFalse("$method: ${it.optString("error")}", it.has("error")); it.getString("result") }
        fun error(method: String, vararg params: String) = call(method, *params).let { assertFalse("$method should be refused", it.has("result")); it.getString("error") }
        override fun close() { ws.close(1000, null); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }
    }

    /** A nostrconnect:// code, as a site makes one (NIP-46). */
    private fun nostrconnect(site: Site, relay: String, secret: String, perms: String, url: String) =
        "nostrconnect://${site.pub}?relay=${URLEncoder.encode(relay, "UTF-8")}&secret=$secret&perms=${URLEncoder.encode(perms, "UTF-8")}&name=Smoke&url=${URLEncoder.encode(url, "UTF-8")}"
    private fun query(uri: String): Map<String, List<String>> = URI(uri).rawQuery.split('&').map { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }.groupBy({ it.first }, { it.second })

    @Test fun aNostrConnectSiteGetsItsSecretBackAndSignsAsItsOwnAccount() {
        val r = relay(); val s = signer()
        val site = Site(r.url)
        val secret = hex(random(8))
        val code = nostrconnect(site, r.url, secret, "sign_event:1,nip44_encrypt,nip44_decrypt", "https://smoke.example")
        // The phone reads the code and the person says yes, with "a new account" for this site.
        val q = query(code); val client = URI(code).host
        assertEquals(site.pub, client)
        val origin = URI(q.getValue("url").single()).host
        s.acceptNostrConnect(client, q.getValue("relay"), q.getValue("secret").single(), origin, place = origin, lists = SiteScopes.asksLists(q["perms"]?.single()), how = "scan")
        val hello = site.answer(null)
        assertEquals("the connect answer carries the code's secret", secret, hello.getString("result"))
        assertEquals(s.pubkey, hello.getString("_from"))
        site.signer = hello.getString("_from")

        val own = child(origin).npub
        assertNotEquals(account, own)
        assertEquals("the site's own account", own, site.result("get_public_key"))
        assertEquals("pong", site.result("ping"))
        val note = JSONObject(site.result("sign_event", JSONObject().put("kind", 1).put("content", "nip-46 smoke").put("tags", JSONArray()).put("created_at", now()).toString()))
        assertEquals(own, note.getString("pubkey"))
        assertEquals(note.getString("id"), eventId(own, note.getLong("created_at"), 1, emptyList(), "nip-46 smoke"))
        assertTrue("BIP-340 signature verifies for the site's account", verifies(note, own))
        assertFalse("and not for the main one", verifies(note, account))
        assertEquals(JSONArray(listOf(r.url)).toString(), site.result("switch_relays"))
    }

    @Test fun aBunkerSecretIsAckedOnceAndRefusedToAnotherSite() {
        val r = relay(); val s = signer()
        val link = s.bunker(listOf(r.url), name = "Smoke")
        val q = query(link)
        assertEquals(s.pubkey, URI(link).host)
        val site = Site(q.getValue("relay").single(), signer = URI(link).host)
        assertEquals("ack", site.result("connect", s.pubkey, q.getValue("secret").single()))
        assertEquals("the main account (a bunker link has no place)", account, site.result("get_public_key"))
        val e = JSONObject(site.result("sign_event", JSONObject().put("kind", 1).put("content", "by bunker").put("tags", JSONArray()).put("created_at", now()).toString()))
        assertTrue(verifies(e, account))
        // The secret was good once: another site with it gets nothing.
        val thief = Site(r.url, signer = s.pubkey)
        assertEquals("bad_secret", thief.error("connect", s.pubkey, q.getValue("secret").single()))
        assertEquals("not_connected", thief.error("get_public_key"))
        assertEquals(listOf(site.pub), s.sites().map { it.key })
    }

    @Test fun dmsOffRefusesQuietlyAndDmsOnRoundTripsNip44AndNip04() {
        val r = relay(); val s = signer()
        val site = Site(r.url, signer = s.pubkey)
        assertEquals("ack", site.result("connect", s.pubkey, s.mint("dm.example", listOf(r.url), place = "dm.example").getString("t")))
        val me = child("dm.example").npub
        val friendSk = random(32); val friend = Secp.pub(friendSk)
        // DMs off (the default): refused with the plain refusal, no stack or exception text, and nothing was done.
        acted.clear()
        assertEquals(SiteScopes.refusal("dms"), site.error("nip44_encrypt", friend, "hi"))
        assertEquals(SiteScopes.refusal("dms"), site.error("nip04_decrypt", friend, Nip04.encrypt(friendSk, me, "hi")))
        assertEquals(SiteScopes.refusal("dms"), site.error("sign_event", JSONObject().put("kind", 4).put("content", "x").put("tags", JSONArray()).toString()))
        assertTrue("act never reached", acted.isEmpty())
        // DMs on, from its sheet.
        assertTrue(s.setScopes(site.pub, lists = false, dms = true))
        val sealed = site.result("nip44_encrypt", friend, "hello over nip44")
        assertEquals("the friend reads it with their own key", "hello over nip44", Nip44.decrypt(sealed, Nip44.conversationKey(Secp.ecdhX(friendSk, me))))
        val back = Nip44.encrypt("and back", Nip44.conversationKey(Secp.ecdhX(friendSk, me)))
        assertEquals("and back", site.result("nip44_decrypt", friend, back))
        val old = site.result("nip04_encrypt", friend, "hello over nip04")
        assertEquals("hello over nip04", Nip04.decrypt(friendSk, me, old))
        assertEquals("nip04 back", site.result("nip04_decrypt", friend, Nip04.encrypt(friendSk, me, "nip04 back")))
        // A site that seals its own requests with NIP-04 is answered the same way.
        val a = site.call("ping", nip04 = true)
        assertEquals("pong", a.getString("result")); assertTrue(a.getBoolean("_nip04"))
    }

    @Test fun aRequestSentWhileTheAppWasStoppedIsAnsweredWhenItStartsAgain() {
        val r = relay(); val s1 = signer()
        val site = Site(r.url, signer = s1.pubkey)
        assertEquals("ack", site.result("connect", s1.pubkey, s1.mint("away.example", listOf(r.url)).getString("t")))
        assertEquals("pong", site.result("ping"))
        s1.stop()
        assertTrue("the signer is off the relay", until { r.open() == 1 })
        // While the phone is away the site asks, and nobody answers.
        val rid = site.send("sign_event", JSONObject().put("kind", 1).put("content", "sent while away").put("tags", JSONArray()).put("created_at", now()).toString())
        Thread.sleep(1200)
        // The app starts again from what it saved, and answers it once.
        val s2 = signer(JSONObject(lastSaved!!.toString())); s2.start()
        val e = JSONObject(site.answer(rid).getString("result"))
        assertEquals("sent while away", e.getString("content"))
        assertTrue(verifies(e, account))
        assertEquals("what was answered before the stop isn't answered again", null, site.quiet(1500))
        assertEquals("pong", site.result("ping"))
    }

    @Test fun aSiteSignsThroughTheBoxWithFrost() {
        val codes = System.getenv("TRUNK_SMOKE_BOX") ?: ""
        assumeTrue("TRUNK_SMOKE_BOX not set: run tools/trunk-smoke.sh", codes.isNotEmpty())
        assertNotNull("KEYKIN_FROSTLIB must name the desktop FROST library in the gate", System.getProperty("keykin.frostlib"))
        val qr = Texts.qr(URL("$codes/code?local=1").readText())
        val me = Me(random(32), "Trunk smoke NIP-46", null)
        val h = Device.create(me, qr, Device.http(qr.addr))
        val r = relay()
        val s = signer(accountKey = h.npub, doing = { site, method, params ->
            when (method) {
                "sign_event" -> JSONObject(params[0]).let { ev ->
                    val tags = ev.optJSONArray("tags")?.let { a -> List(a.length()) { i -> a.getJSONArray(i).let { t -> List(t.length()) { t.getString(it) } } } } ?: emptyList()
                    Device.sign(me, h, ev.getInt("kind"), ev.optString("content"), tags, ev.optLong("created_at", now()), Device.http(h.addr)).toString()
                }
                else -> refuse("unsupported")
            }
        })
        val link = s.bunker(listOf(r.url))
        val site = Site(r.url, signer = s.pubkey)
        assertEquals("ack", site.result("connect", s.pubkey, query(link).getValue("secret").single()))
        assertEquals(h.npub, site.result("get_public_key"))
        val e = JSONObject(site.result("sign_event", JSONObject().put("kind", 1).put("content", "nip-46 via the box").put("tags", JSONArray()).put("created_at", now()).toString()))
        assertEquals(h.npub, e.getString("pubkey"))
        assertTrue("the box's FROST signature verifies against the account key", verifies(e, h.npub))
    }

    private fun until(ms: Long = 5000, f: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (f()) return true; Thread.sleep(50) }; return f() }
}
