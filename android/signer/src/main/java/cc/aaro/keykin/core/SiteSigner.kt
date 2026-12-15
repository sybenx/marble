// This device as a remote signer for sites (NIP-46), reached through relays. A site gets in one of
// three ways, each after the person said yes on this device:
//   - a single-use ticket (QRST signer-ticket): the site showed a code, the ticket went to it sealed,
//     and the site presents it here as the secret of `connect`;
//   - a bunker:// link the person pasted into the site, whose secret is such a ticket;
//   - a nostrconnect:// code the site showed, which this device answers with the code's own secret.
// From then on the site has a key of its own on the list, which can be signed out. What a site asks
// for is done by `act`, so the app decides what needs the person first; every signature still needs
// the box.
//
// From the Keykin repo's android core, changed for Marble: the three ways in, `act`, and last use.
package cc.aaro.keykin.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class SiteSigner(
    /** The account's public key, or null when this device has none. */
    private val account: () -> String?,
    /** Does one request of a site that is on the list: `sign_event`, `nip44_encrypt` and the rest. */
    private val act: (site: Site, method: String, params: List<String>) -> String,
    /** The saved state (see `fresh`), and what to call when it changes. */
    private val state: JSONObject,
    private val changed: (JSONObject) -> Unit,
    private val log: (String) -> Unit = {},
    /**
     * The public key of the account made for a place (a child of this account, Keykin SPEC 8k), if this
     * device has made it. A site signed in with one ("as" in its record) gets that key and nothing else.
     */
    private val accountAs: (place: String) -> String? = { null },
    /**
     * Where the state goes when only the listening point moved (after each request): saved, nothing else.
     * Defaults to [changed]; an app whose [changed] does more (redraws, tells a server) passes a plain save.
     */
    private val saved: (JSONObject) -> Unit = changed,
    /**
     * A relay a site uses keeps failing: its address and why, at most once an hour per relay. No keys or
     * messages, so a release build can keep it (Marble's error log), to work out afterwards why a site got no answer.
     */
    private val trouble: (String) -> Unit = {},
) {
    companion object {
        const val TICKET_SECONDS = 900L
        /** A code's `device=` label, cleaned: no control characters, trimmed, at most 60 characters; null when empty. */
        fun deviceLabel(s: String?): String? = s?.replace(Regex("[\\u0000-\\u001f\\u007f]"), "")?.trim()?.take(60)?.ifEmpty { null }
        /** A site's name, typed when its bunker link was made or from its first post's client tag: cleaned the same way. */
        fun siteName(s: String?): String? = deviceLabel(s)
        /** What a site with neither origin nor name is called. A record may hold it as its origin (a code with no url or name). */
        const val UNNAMED = "A site"
        /** A listen asks back this far at most, so a request sent while the phone slept is answered and a stale one isn't. */
        const val LOOKBACK_SECONDS = 3600L
        /** A resumed listen starts this long before the newest request seen, for one a relay passed on late; those already answered are skipped. */
        const val RESUME_MARGIN_SECONDS = 60L
        /** A signer that has never listened starts this long ago. */
        const val FIRST_SINCE_SECONDS = 10L
        /** Requests remembered as answered, at most (in memory; on disk only the ones a resume could bring back). */
        const val SEEN_MAX = 2000
        const val SEEN_SAVED_MAX = 200
        const val RETRY_CAP_MS = 60_000L
        /** A socket still not open after this long is taken as stuck (OkHttp gives up connecting after 10 s). */
        const val STUCK_MS = 20_000L
        /** A relay that keeps failing is reported this often at most. */
        const val REPORT_EVERY_MS = 3_600_000L
        /** The wait before retry number [attempt] (0 first): 1 s doubling to a minute, each a random half to all of that. */
        fun retryDelayMs(attempt: Int, rnd: Double = Math.random()): Long {
            val full = minOf(RETRY_CAP_MS, 1000L shl attempt.coerceIn(0, 16))
            return (full * (0.5 + 0.5 * rnd.coerceIn(0.0, 1.0))).toLong()
        }
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        fun fresh(): JSONObject = JSONObject().put("sk", hex(random(32))).put("clients", JSONArray()).put("tickets", JSONArray())
    }
    /**
     * `grant` is this site's id at the box (SPEC 11.5): the box refuses it everywhere once it is revoked.
     * `place`: the site was signed in with an account of its own, the child for this place; null is the account itself.
     */
    data class Site(val key: String, val origin: String?, val relays: List<String>, val added: Long, val used: Long, val via: String, val grant: String, val place: String? = null,
                    /** "Read your private lists" and "Read and send DMs" (SiteScopes). Off for sites signed in before 0.15.1. */
                    val lists: Boolean = false, val dms: Boolean = false,
                    /** The site's own label for where it runs, from the code's `device=` (Keykin SPEC 11.5), at most 60 characters. */
                    val device: String? = null,
                    /** How it came in, for the box: login, scan, paste or bunker (Keykin SPEC 11.5). */
                    val how: String? = null,
                    /** For a site with no origin: the name typed when its bunker link was made, else its first post's client tag. */
                    val name: String? = null) {
        /** What the lists and the box call it: its origin, else its name, else "A site". */
        val label: String get() = origin?.takeIf { it != UNNAMED } ?: name ?: UNNAMED
        /** Neither origin nor name: its first post's client tag may name it. */
        val unnamed: Boolean get() = (origin == null || origin == UNNAMED) && name == null
    }

    private val sk = unhex(state.getString("sk"))
    val pubkey: String = Secp.pub(sk)
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build()
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private val opened = ConcurrentHashMap.newKeySet<String>()
    /** Retries waiting, per relay: how many in a row have failed since it last answered. */
    private val attempts = ConcurrentHashMap<String, Int>()
    /** When the socket now in [sockets] for a relay was started (ms), to spot one stuck connecting. */
    private val startedAt = ConcurrentHashMap<String, Long>()
    /** Each relay's last failure: when (ms) and why, for the error log. */
    private val lastFail = ConcurrentHashMap<String, Pair<Long, String>>()
    /** When each relay was last reported to [trouble] (ms). */
    private val reported = ConcurrentHashMap<String, Long>()
    private val retries = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "site-signer-retry").apply { isDaemon = true } }
    @Volatile private var running = false
    /** The clock, in seconds (tests set it). */
    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }
    private fun now() = clock()
    /** A request answered: its created_at, and when it came (this clock). Oldest arrival first. Guarded by itself. */
    private class Seen(val at: Long, val got: Long)
    private val seen = LinkedHashMap<String, Seen>().also { m ->
        // The ones answered just before the app last stopped, so a resume doesn't answer them twice.
        synchronized(state) { state.optJSONArray("seen") }?.let { a -> for (i in 0 until a.length()) a.optJSONArray(i)?.let { m[it.getString(0)] = Seen(it.getLong(1), now()) } }
    }
    private fun <T> list(name: String, f: (JSONObject) -> T): List<T> = state.optJSONArray(name)?.let { a -> List(a.length()) { f(a.getJSONObject(it)) } } ?: emptyList()
    private fun strings(a: JSONArray?) = a?.let { List(it.length()) { i -> it.getString(i) } } ?: emptyList()

    fun sites(): List<Site> = synchronized(state) { list("clients") {
        Site(it.getString("key"), if (it.has("origin")) it.getString("origin") else null, strings(it.optJSONArray("relays")), it.optLong("added"), it.optLong("used"), it.optString("via", "A scanned code"),
            it.optString("grant").ifEmpty { hex(random(16)).also { g -> it.put("grant", g); changed(state) } }, it.optString("as").ifEmpty { null },
            it.optBoolean("lists"), it.optBoolean("dms"), it.optString("device").ifEmpty { null },
            it.optString("how").ifEmpty { null } ?: howOf(it.optString("via", "A scanned code")), it.optString("name").ifEmpty { null })
    } }
    private fun howOf(via: String) = when (via) { "A pasted bunker link" -> "bunker"; "A scanned code" -> "scan"; else -> null }
    /** How many relays this signer is connected to, of how many it wants. */
    fun relaysUp(): Pair<Int, Int> = opened.size to sockets.size

    /** A ticket for `origin`, good once and for 15 minutes, to be handed to the site that showed the code. */
    fun mint(origin: String?, relays: List<String>, via: String = "A scanned code", place: String? = null, lists: Boolean = false, dms: Boolean = false, name: String? = null): JSONObject {
        // With a place, the site gets that place's own account (made before this is called), not this one.
        val npub = (if (place != null) accountAs(place) else account()) ?: refuse("no_account")
        val t = JSONObject().put("v", 1).put("pubkey", npub).put("signer", pubkey).put("relays", JSONArray(relays)).put("t", hex(random(16))).put("expires", now() + TICKET_SECONDS)
        synchronized(state) {
            state.getJSONArray("tickets").put(JSONObject().put("t", t.getString("t")).put("expires", t.getLong("expires")).put("relays", JSONArray(relays)).put("via", via).put("lists", lists).put("dms", dms).apply { if (origin != null) put("origin", origin); if (place != null) put("as", place); siteName(name)?.let { put("name", it) } })
            changed(state)
        }
        start()
        return t
    }

    /**
     * A link to paste into a site (NIP-46). Its secret is a ticket: once, and for 15 minutes. [name] is what the
     * person said the site is (optional), [lists] and [dms] the site's two switches.
     */
    fun bunker(relays: List<String>, name: String? = null, lists: Boolean = false, dms: Boolean = false): String {
        val t = mint(null, relays, "A pasted bunker link", lists = lists, dms = dms, name = name)
        return "bunker://$pubkey?" + relays.joinToString("&") { "relay=" + java.net.URLEncoder.encode(it, "UTF-8") } + "&secret=" + t.getString("t")
    }

    /**
     * A site's nostrconnect:// code, after the person said yes: the site is put on the list and told so
     * with the code's own secret, on the relays the code names.
     */
    fun acceptNostrConnect(client: String, relays: List<String>, secret: String, origin: String?, place: String? = null, lists: Boolean = false, dms: Boolean = false,
                           how: String? = null, device: String? = null) {
        (if (place != null) accountAs(place) else account()) ?: refuse("no_account")
        synchronized(state) {
            if (!known(client)) state.getJSONArray("clients").put(JSONObject().put("key", client).put("relays", JSONArray(relays)).put("added", now()).put("used", now()).put("grant", hex(random(16))).put("via", "A nostrconnect code").put("lists", lists).put("dms", dms).apply { if (origin != null) put("origin", origin); if (place != null) put("as", place); if (how != null) put("how", how); deviceLabel(device)?.let { put("device", it) } })
            changed(state)
        }
        // You're waiting on these: no backing off from earlier failures, and none left stuck connecting.
        for (url in relays) attempts.remove(url)
        start()
        unstick(relays)
        val body = JSONObject().put("id", hex(random(8))).put("result", secret).toString()
        val ev = reply(client, body)
        val began = System.currentTimeMillis(); val end = began + 15_000
        var sent = 0
        // A relay may still be connecting: say it once on each as it opens. One that fails is tried again every
        // 2 s while this waits, not after its usual back-off.
        val told = HashSet<String>(); val tried = HashMap<String, Long>()
        while (System.currentTimeMillis() < end && told.size < relays.size) {
            for (url in relays) if (url !in told) {
                if (url in opened) { sockets[url]?.let { if (it.send(JSONArray().put("EVENT").put(ev).toString())) { told.add(url); sent++ } } }
                else synchronized(sockets) {
                    val t = System.currentTimeMillis()
                    if (running && !sockets.containsKey(url) && t - (tried[url] ?: 0) >= 2000) { tried[url] = t; open(url) }
                }
            }
            if (told.size < relays.size) Thread.sleep(150)
        }
        if (sent == 0) {
            val why = relays.joinToString("; ") { relayState(it, began) }
            log("site ${client.take(8)} sign-in reached no relay: $why")
            signOut(client); refuse("no_relay", why)
        }
    }

    /** What's known about [url] for the error log: open, connecting for how long, or its last failure (since [after], ms). */
    internal fun relayState(url: String, after: Long = 0): String {
        val t = System.currentTimeMillis()
        val state = when {
            url in opened -> "open"
            sockets.containsKey(url) -> "connecting for ${(t - (startedAt[url] ?: t)) / 1000} s"
            else -> "waiting to retry"
        }
        val fail = lastFail[url]?.let { (at, why) -> ", last failure ${(t - at) / 1000} s ago${if (at < after) " (before this)" else ""}: $why" } ?: ", no failure seen"
        return "$url: $state, ${attempts[url] ?: 0} failed in a row$fail"
    }

    /** Drops sockets to [urls] stuck connecting for more than [STUCK_MS], so they're made again. */
    private fun unstick(urls: Collection<String>) {
        val t = System.currentTimeMillis()
        synchronized(sockets) {
            for (url in urls) if (url !in opened && sockets.containsKey(url) && t - (startedAt[url] ?: t) > STUCK_MS) {
                log("relay $url stuck connecting, starting over"); lastFail[url] = t to "stuck connecting"
                startedAt.remove(url); sockets.remove(url)?.cancel(); if (running) open(url)
            }
        }
    }

    /** A site's two switches, from its sheet. False: no such site. */
    fun setScopes(key: String, lists: Boolean, dms: Boolean): Boolean = synchronized(state) {
        val a = state.getJSONArray("clients")
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.getString("key") == key) { it.put("lists", lists).put("dms", dms); changed(state); return@synchronized true } }
        false
    }

    fun signOut(key: String) {
        synchronized(state) {
            val keep = JSONArray(); val a = state.getJSONArray("clients")
            for (i in 0 until a.length()) if (a.getJSONObject(i).getString("key") != key) keep.put(a.getJSONObject(i))
            state.put("clients", keep); changed(state)
        }
        // Its relays are let go, unless another site or a waiting ticket still uses them.
        sync()
    }

    /** Listens on every relay a site or a waiting ticket names. Safe to call again. */
    fun start() {
        running = true
        synchronized(state) { if (!state.has("since")) state.put("since", now() - FIRST_SINCE_SECONDS) }
        sync()
    }
    fun stop() {
        running = false
        synchronized(sockets) { sockets.values.forEach { it.close(1000, null) }; sockets.clear(); opened.clear(); attempts.clear(); startedAt.clear() }
    }

    /**
     * The network came back or changed: try every relay now instead of waiting out a retry. [fresh]: the
     * phone moved to another network, so sockets that look open are dropped and made again too.
     */
    fun reconnectNow(fresh: Boolean = false) {
        if (!running) return
        attempts.clear()
        if (fresh) synchronized(sockets) { for (url in sockets.keys.toList()) { opened.remove(url); startedAt.remove(url); sockets.remove(url)?.close(1000, null) } }
        sync()
        unstick(sockets.keys.toList())
    }

    /** Every relay a site or a waiting ticket names. Drops tickets that ran out. */
    private fun wanted(): Set<String> = synchronized(state) {
        val live = JSONArray(); val a = state.getJSONArray("tickets")
        for (i in 0 until a.length()) if (a.getJSONObject(i).getLong("expires") > now()) live.put(a.getJSONObject(i))
        state.put("tickets", live)
        (list("clients") { strings(it.optJSONArray("relays")) } + list("tickets") { strings(it.optJSONArray("relays")) }).flatten().toSet()
    }
    /** Lets go of relays nothing names any more and, while running, opens the ones missing. */
    private fun sync() {
        val want = wanted()
        synchronized(sockets) {
            for (url in sockets.keys.toList()) if (url !in want) { log("letting go of $url"); opened.remove(url); attempts.remove(url); startedAt.remove(url); sockets.remove(url)?.close(1000, null) }
            if (running) for (url in want) if (!sockets.containsKey(url)) open(url)
        }
    }

    /** Where a listen starts: just before the newest request seen (never more than [LOOKBACK_SECONDS] back, never ahead). */
    internal fun since(): Long {
        val t = now(); val c = synchronized(state) { state.optLong("since", 0) }
        return if (c <= 0) t - FIRST_SINCE_SECONDS else (c - RESUME_MARGIN_SECONDS).coerceIn(t - LOOKBACK_SECONDS, t)
    }
    /** How many requests are remembered as answered (for tests). */
    internal fun seenCount(): Int = synchronized(seen) { seen.size }

    /** Called holding the lock on [sockets], so its callbacks (which take it too) see this socket stored first. */
    private fun open(url: String) {
        val ws = try { http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                // A socket replaced meanwhile (stuck, or the network moved) isn't this relay's any more.
                synchronized(sockets) { if (sockets[url] !== ws) { ws.cancel(); return } }
                log("listening on $url")
                opened.add(url)
                ws.send(JSONArray().put("REQ").put("keykin").put(JSONObject().put("kinds", JSONArray().put(24133)).put("#p", JSONArray().put(pubkey)).put("since", since())).toString())
            }
            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val m = JSONArray(text)
                    when (m.optString(0)) {
                        "EVENT" -> Thread { onEvent(ws, m.getJSONObject(2)) }.apply { isDaemon = true }.start()
                        "EOSE" -> attempts.remove(url)          // the relay answered: the next drop starts the waits over
                    }
                } catch (_: Exception) { }
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) { ws.close(1000, null) }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) = lost(url, ws, "closed by the relay ($code${if (reason.isNotBlank()) " $reason" else ""})")
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val why = "${t.javaClass.simpleName}: ${t.message ?: ""}" + (response?.let { " (HTTP ${it.code})" } ?: "")
                log("relay $url failed: $why"); lost(url, ws, why)
            }
        }) } catch (e: Exception) {
            // A malformed address: nothing to connect to, and nothing that will ever call back.
            log("relay $url can't be used: ${e.message}"); lastFail[url] = System.currentTimeMillis() to "bad address: ${e.message}"; return
        }
        sockets[url] = ws
        startedAt[url] = System.currentTimeMillis()
    }
    private fun lost(url: String, ws: WebSocket, why: String) {
        // Under the lock: a failure that comes before open() has stored this socket waits until it has, and is not lost
        // (it was, before: the dead socket stayed stored, the relay counted as still connecting and was never tried again).
        val n = synchronized(sockets) {
            if (sockets[url] !== ws) return
            opened.remove(url); sockets.remove(url); startedAt.remove(url)
            val t = System.currentTimeMillis(); lastFail[url] = t to why
            if (!running) return
            attempts.merge(url, 1, Int::plus)!! - 1
        }
        // A relay that has failed three times in a row is worth a line in the error log (once an hour).
        if (n >= 2) {
            val t = System.currentTimeMillis()
            if (t - (reported[url] ?: 0) >= REPORT_EVERY_MS) { reported[url] = t; trouble("relay $url keeps failing: ${n + 1} in a row, last: $why") }
        }
        val wait = retryDelayMs(n)
        log("relay $url: trying again in ${wait / 1000} s")
        retries.schedule({
            if (running && url in wanted()) synchronized(sockets) { if (!sockets.containsKey(url)) open(url) }
        }, wait, TimeUnit.MILLISECONDS)
    }

    /** NIP-04 (AES-256-CBC under the shared x), for sites that still seal their requests that way. */
    private fun nip04(client: String, text: String, encrypt: Boolean): String {
        val key = SecretKeySpec(Secp.ecdhX(sk, client), "AES"); val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        if (encrypt) {
            val iv = random(16); c.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
            return Base64.getEncoder().encodeToString(c.doFinal(utf8(text))) + "?iv=" + Base64.getEncoder().encodeToString(iv)
        }
        val (ct, iv) = text.split("?iv=").let { it[0] to it.getOrElse(1) { "" } }
        c.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(Base64.getDecoder().decode(iv.trim())))
        return String(c.doFinal(Base64.getDecoder().decode(ct.trim())), Charsets.UTF_8)
    }

    /** A kind 24133 event from this signer to `client`, carrying `body` sealed: NIP-44, or NIP-04 for a site that asked that way. */
    private fun reply(client: String, body: String, old: Boolean = false): JSONObject {
        val tags = listOf(listOf("p", client)); val at = now()
        val content = if (old) nip04(client, body, true) else Nip44.encrypt(body, Nip44.conversationKey(Secp.ecdhX(sk, client)))
        val eid = eventId(pubkey, at, 24133, tags, content)
        return JSONObject().put("id", eid).put("pubkey", pubkey).put("created_at", at).put("kind", 24133)
            .put("tags", JSONArray(tags.map { JSONArray(it) })).put("content", content).put("sig", Secp.schnorrSign(unhex(eid), sk))
    }

    /**
     * True the first time request [id] comes (from any relay, before or after a restart); it also moves the
     * point a resumed listen starts from up to its time, never past now.
     */
    private fun firstSight(id: String, at: Long): Boolean {
        val t = now()
        synchronized(seen) {
            if (seen.containsKey(id)) return false
            seen[id] = Seen(at, t)
            val i = seen.values.iterator()
            while (i.hasNext()) { val s = i.next(); if (seen.size > SEEN_MAX || s.got < t - LOOKBACK_SECONDS) i.remove() else break }
        }
        synchronized(state) { val c = minOf(at, t); if (c > state.optLong("since", 0)) state.put("since", c) }
        return true
    }
    /** Saves the listening point and the requests a resume from it could bring back. */
    private fun remember() {
        val from = synchronized(state) { state.optLong("since", 0) } - RESUME_MARGIN_SECONDS
        val keep = synchronized(seen) { seen.entries.filter { it.value.at >= from }.takeLast(SEEN_SAVED_MAX).map { JSONArray().put(it.key).put(it.value.at) } }
        synchronized(state) { state.put("seen", JSONArray(keep)); saved(state) }
    }

    internal fun onEvent(ws: WebSocket, ev: JSONObject) {
        val id = ev.optString("id"); val client = ev.optString("pubkey")
        if (ev.optInt("kind") != 24133 || !HEX64.matches(client) || !HEX64.matches(id) || !firstSight(id, ev.optLong("created_at"))) return
        val content = ev.optString("content")
        val old = "?iv=" in content                         // NIP-04: answered the same way
        val req = try { JSONObject(if (old) nip04(client, content, false) else Nip44.decrypt(content, Nip44.conversationKey(Secp.ecdhX(sk, client)))) }
            catch (e: Exception) { log("unreadable request from ${client.take(8)}: ${e.message}"); return }
        if (!req.has("method")) return                      // an answer to something, not a request
        val method = req.optString("method")
        val body = JSONObject().put("id", req.optString("id"))
        try { body.put("result", answer(client, method, strings(req.optJSONArray("params")))) }
        catch (e: KeykinException) { body.put("error", e.code) }
        catch (e: Exception) { log("site ${client.take(8)} $method failed: ${e.message}"); body.put("error", "failed") }
        log("site ${client.take(8)} $method -> ${body.optString("error", "ok")}")
        ws.send(JSONArray().put("EVENT").put(reply(client, body.toString(), old)).toString())
        // The site signed out: it is taken off the list once its answer is on its way.
        if (method == "logout" && known(client)) signOut(client)
        remember()
    }

    private fun known(client: String) = sites().any { it.key == client }
    private fun used(client: String) = synchronized(state) {
        val a = state.getJSONArray("clients")
        for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.getString("key") == client && now() - it.optLong("used") > 60) { it.put("used", now()); changed(state) } }
    }

    /**
     * A site with no origin and no name takes the name its post carries in a client tag (`["client", "<name>", ...]`).
     * A name, once there, stays: the one typed for its bunker link, or the first tag. True when it was named now.
     */
    private fun nameFromPost(client: String, event: String?): Boolean = synchronized(state) {
        val tags = try { JSONObject(event ?: return@synchronized false).optJSONArray("tags") } catch (_: Exception) { null } ?: return@synchronized false
        val name = (0 until tags.length()).firstNotNullOfOrNull { i -> tags.optJSONArray(i)?.takeIf { it.optString(0) == "client" && !it.isNull(1) }?.let { siteName(it.optString(1)) } } ?: return@synchronized false
        val a = state.getJSONArray("clients")
        for (i in 0 until a.length()) a.getJSONObject(i).let {
            if (it.getString("key") == client && (!it.has("origin") || it.optString("origin") == UNNAMED) && it.optString("name").isEmpty()) { it.put("name", name); changed(state); return@synchronized true }
        }
        false
    }

    /** One request from a site. Returns the NIP-46 `result`, or throws. */
    fun answer(client: String, method: String, params: List<String>): String {
        if (method == "connect") {
            // params[0] is the signer the site means: this one (or, from older sites, the account it signs as).
            val to = params.getOrNull(0).orEmpty()
            fun meant(place: String?) = to.isEmpty() || to == pubkey || to == account() || (place != null && to == accountAs(place))
            if (!known(client)) synchronized(state) {
                val a = state.getJSONArray("tickets"); val keep = JSONArray(); var ticket: JSONObject? = null
                for (i in 0 until a.length()) { val t = a.getJSONObject(i); if (ticket == null && t.getString("t") == params.getOrNull(1) && t.getLong("expires") > now()) ticket = t else keep.put(t) }
                val t = ticket ?: refuse("bad_secret")          // a ticket works once
                if (!meant(t.optString("as").ifEmpty { null })) refuse("wrong_signer")   // and isn't spent on a mismatch
                state.put("tickets", keep)
                state.getJSONArray("clients").put(JSONObject().put("key", client).put("relays", t.optJSONArray("relays") ?: JSONArray()).put("added", now()).put("used", now()).put("grant", hex(random(16)))
                    .put("via", t.optString("via", "A scanned code")).put("lists", t.optBoolean("lists")).put("dms", t.optBoolean("dms")).apply { if (t.has("origin")) put("origin", t.getString("origin")); if (t.has("as")) put("as", t.getString("as")); if (t.has("name")) put("name", t.getString("name")) })
                changed(state)
            }
            else if (!meant(sites().firstOrNull { it.key == client }?.place)) refuse("wrong_signer")
            return "ack"                                       // NIP-46: a connect is answered "ack"
        }
        // The site is signing out (onEvent takes it off the list once this is sent). Always fine.
        if (method == "logout") return "ack"
        val first = sites().firstOrNull { it.key == client } ?: refuse("not_connected")
        val site = (if (method == "sign_event" && first.unnamed && nameFromPost(client, params.getOrNull(0))) sites().firstOrNull { it.key == client } else null) ?: first
        // A site with an account of its own only ever sees that one.
        val npub = (if (site.place != null) accountAs(site.place) else account()) ?: refuse("no_account")
        used(client)
        return when (method) {
            "ping" -> "pong"
            "get_public_key" -> npub
            // The relays this signer listens on for the site (NIP-46); null when there are none to say.
            "switch_relays" -> if (site.relays.isEmpty()) "null" else JSONArray(site.relays).toString()
            "sign_event", "nip44_encrypt", "nip44_decrypt", "nip04_encrypt", "nip04_decrypt" -> act(site, method, params)
            else -> refuse("unsupported")
        }
    }
}
