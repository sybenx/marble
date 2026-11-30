package cc.aaro.cosign

import android.app.Activity
import android.content.Intent
import cc.aaro.qrst.core.Event
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Android signer, when you need to say something (NIP-55's Intents): an app that isn't
 * connected yet, something destructive, or the first time an app wants your messages.
 * Everything else an app asks goes to Nip55Provider and never opens this.
 *
 * The app's own activity for `nostrsigner:` (in the signer process) hands each intent to
 * [handle], draws [stage], and calls [connect], [allowDms], [approve] or [reject] on the
 * person's answer. This answers the asking app and closes [activity].
 *
 * An app can send many at once (Amethyst sends one for each private zap it shows, dozens in a second). The sheet is
 * singleTop, so they all arrive here: each is kept as it came ([Nip55Req], in [Nip55Queue]), the ones after the first wait their turn, and
 * when none is left they all go back in one answer, each with its id (NIP-55's `results`). Before 2026-11-21 a request
 * that came in while you were answering another took its place, and your Yes went to the wrong one ("bad_peer").
 *
 * What goes wrong is recorded in [ErrorLog]. You're only shown what you can do something about; an app's request
 * Marble can't or won't answer is turned down quietly.
 */
class Nip55Request(private val activity: Activity) {
    sealed interface Stage {
        /** [messages]: the app asked up front for messages too (NIP-55's `permissions`), and a Yes allows them as well. */
        data class Connect(val messages: Boolean = false) : Stage
        data object Dms : Stage
        /**
         * [level] 2: Yes goes on to the fingerprint. [switch]: a change to the relay list or DM relays by an app on the
         * main account, where the first answer offered is to move the app to a key of its own ([switchKey]).
         */
        data class Approve(val what: String, val level: Int = 1, val switch: Boolean = false) : Stage
        /** The app was moved to a key of its own; [text] says what happened and what to do in the app. */
        data class Switched(val text: String) : Stage
        /** An app moved to a key of its own signs in again: [text] says why it gets a different key now. */
        data class Moved(val text: String) : Stage
        data class Working(val text: String) : Stage
        data class Failed(val text: String) : Stage
    }

    private val queue = Nip55Queue(start = ::start, toPage = ::toPage, finish = { answers ->
        if (answers.isNotEmpty()) activity.setResult(Activity.RESULT_OK, reply(answers))
        activity.finish()
    })
    /** The request on screen (or, before any, a stand-in). */
    private val r get() = queue.current ?: NONE

    /** The key this app connected to, or (to connect one) the key on screen. */
    val phone get() = Cosign.signers.let { a -> a.forApp(r.pkg) ?: a.active }
    /** Who's asking: the app's name, or the page's host. */
    val label get() = r.label
    private val work = Executors.newSingleThreadExecutor()
    private val current = MutableStateFlow<Stage>(Stage.Working("…"))
    val stage: StateFlow<Stage> = current

    /** More than one key on this phone: say which one this is about. */
    val several get() = Cosign.signers.all.count { it.isMember } > 1

    fun handle(intent: Intent) = queue.add(read(intent))

    private fun read(intent: Intent): Nip55Req {
        val data = intent.dataString?.removePrefix("nostrsigner:") ?: ""
        val (before, query) = splitLink(data)
        val callback = query["callbackUrl"]?.takeIf { intent.getStringExtra("type") == null }
        val raw = if (callback != null) before else data
        val type = intent.getStringExtra("type") ?: query["type"] ?: "get_public_key"
        val payload = if (raw.startsWith("%7B", ignoreCase = true) || (type != "sign_event" && Regex("%[0-9A-Fa-f]{2}").containsMatchIn(raw)))
            URLDecoder.decode(raw, "UTF-8") else raw
        val peer = intent.getStringExtra("pubkey") ?: intent.getStringExtra("pubKey") ?: query["pubkey"] ?: query["pubKey"] ?: ""
        // current_user as hex or as an npub (apps send either).
        val asUser = (intent.getStringExtra("current_user") ?: query["current_user"])?.let { peerKey(it) }
        val id = intent.getStringExtra("id")
        if (callback != null) {
            val web = webOrigin(callback) ?: return Nip55Req(type, payload, peer, asUser, id, "web:?", "This page", bad = "callback not https")
            return Nip55Req(type, payload, peer, asUser, id, "web:$web", android.net.Uri.parse(web).host ?: web, callback,
                query["returnType"] ?: "signature", query["compressionType"] == "gzip")
        }
        val pm = activity.packageManager
        val pkg = activity.callingActivity?.packageName ?: activity.callingPackage ?: ""
        val label = try { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg.ifEmpty { "This app" } }
        val bad = when {
            pkg.isEmpty() -> "no calling package"
            // Several apps under one uid: which of them asks can't be told (after Keep's nip55_caller.rs).
            Nip55Caller.uidOf(pm, pkg)?.let { Nip55Caller.sharedUid(pm, it) } == true -> "uid shared by several apps"
            else -> null
        }
        return Nip55Req(type, payload, peer, asUser, id, pkg, label, bad = bad,
            wantsDms = type == "get_public_key" && asksForMessages(intent.getStringExtra("permissions") ?: query["permissions"]))
    }

    private val memory get() = Nip55Guard.memory(activity)
    private val app get() = r.callback == null

    private fun start(q: Nip55Req) {
        current.value = Stage.Working("…")
        // The app's own sign-in (get_public_key) is the person's doing: it always gets the sheet, even after a no.
        val signIn = q.type == "get_public_key"
        val connected = phone.appGrant(q.pkg) != null
        // A different signing certificate than the app connected with: someone else's app under its name. Quietly no,
        // unless it is signing in, where connecting it again is the natural way back (a reinstall from another store).
        val sameApp = q.callback != null || q.bad != null || memory.check(q.pkg, Nip55Caller.certs(activity.packageManager, q.pkg), connected)
        when {
            q.bad != null -> quietNo(q, q.bad)
            phone.ui.value.member == null -> fail("$appName isn't set up yet. Open $appName and set up your account first.")
            !sameApp && !signIn -> quietNo(q, "signing certificate changed since it connected")
            !sameApp || !connected ->
                if (!signIn && q.callback == null && memory.declinedConnect(q.pkg)) quietNo(q, "you said no to connecting it")
                else current.value = Stage.Connect(q.wantsDms)
            else -> {
                // Signing in again: a no to its messages before is asked again when it next wants them.
                if (signIn && q.callback == null) memory.clearDms(q.pkg)
                next()
            }
        }
    }

    /** Yes to [Stage.Connect]. The grant is kept on this phone, so the app's request is answered at once. */
    fun connect() {
        val q = r
        if (!queue.live(q)) return
        val g = phone.connectApp(q.pkg, q.label)
        if ((current.value as? Stage.Connect)?.messages == true && !g.dm) phone.allowDms(g)
        if (app) { memory.clearConnect(q.pkg); memory.clearDms(q.pkg); memory.pin(q.pkg, Nip55Caller.certs(activity.packageManager, q.pkg)) }
        next()
    }

    /** Yes to [Stage.Dms]. */
    fun allowDms() { if (!queue.live(r)) return; phone.allowDms(phone.appGrant(r.pkg)!!); if (app) memory.clearDms(r.pkg); crypt() }

    /** Yes to [Stage.Approve]: "Let it change my main lists". */
    fun approve() { if (queue.live(r)) sign(r.event!!, approved = true) }

    /**
     * "Switch" on [Stage.Approve]: the app gets a key of its own, its access to the main account ends, and its changes
     * to your relay lists are put back. This request is not signed: the app hears no, and signs in again.
     */
    fun switchKey() {
        val q = r
        if (!queue.live(q)) return
        current.value = Stage.Working("Making ${q.label} its own account…")
        work.execute {
            try {
                val back = phone.switchApp(q.pkg)
                val restored = if (back > 0) " Your relay lists are being put back as they were before ${q.label} changed them." else ""
                later(q) {
                    current.value = Stage.Switched("${q.label} has its own account now, and can no longer use your main one.$restored\n\n" +
                        "To start using it, sign out in ${q.label} and sign in again with $appName.")
                }
            } catch (e: Exception) {
                later(q) { failed(q, e, "Couldn't give ${q.label} its own account: ") }
            }
        }
    }

    /** Continue on [Stage.Moved]: the app signs in on its own key from now on. */
    fun signInMoved() { if (!queue.live(r)) return; phone.signedInAgain(r.pkg); next() }

    /** With the app connected: answer, or ask you first. */
    private fun next() {
        val q = r
        val g = phone.appGrant(q.pkg) ?: return run { current.value = Stage.Connect() }
        val main = phone.ui.value.member!!.group.groupX
        // Moved to a key of its own and still signed in as the main account: it has to sign in again.
        if (g.place != null && q.type != "get_public_key" && (q.asUser == main || eventBy(q) == main))
            return fail("${q.label} is still signed in as your main account, but it has its own account now. Sign out in ${q.label} and sign in again with $appName.")
        when (q.type) {
            "get_public_key" -> phone.moved(q.pkg)?.let { at ->
                current.value = Stage.Moved("${q.label} has its own account now, not your main one: you moved it on ${java.text.DateFormat.getDateInstance().format(java.util.Date(at * 1000))} after it tried to change your relays. " +
                    "Messages to your main account won't reach it, so it gets no spam meant for you.")
            } ?: keyThen(q) { answer(q, "result" to it, "package" to activity.packageName) }
            "sign_event" -> {
                val ev = try { phone.appEvent(q.payload) } catch (e: Exception) { return quietNo(q, "not an event it can sign", e) }
                q.event = ev
                cc.aaro.cosign.core.Policy.refuse(ev)?.let { return fail("$appName won't sign this: $it.") }
                val ask = if (g.place != null) cc.aaro.cosign.core.Policy.question(ev, null, child = true) else phone.questionFor(ev)
                if (ask != null) current.value = Stage.Approve(ask.says, ask.level, phone.offersSwitch(g, ev)) else sign(ev, approved = false)
            }
            "nip44_encrypt", "nip44_decrypt", "nip04_encrypt", "nip04_decrypt" -> when {
                // No one Marble can make out to write to or read from: the app's mistake, so a quiet no (before 2026-11-21, "bad_peer" on screen).
                peerKey(q.peer) == null -> quietNo(q, "bad peer (${peerShape(q.peer)})")
                !g.dm && app && memory.declinedDms(q.pkg) -> quietNo(q, "you said no to its messages")
                !g.dm -> current.value = Stage.Dms
                else -> crypt()
            }
            // A private zap (Amethyst asks for each it shows). Never a question: without messages allowed, a quiet no.
            "decrypt_zap_event" -> if (!g.dm) quietNo(q, "messages not allowed for this app") else zap()
            else -> quietNo(q, "type not supported")
        }
    }

    /** The pubkey the app put in the event it sent, if any. */
    private fun eventBy(q: Nip55Req): String? = if (q.type != "sign_event") null else try { ((cc.aaro.qrst.core.Json.parse(q.payload) as? Map<*, *>)?.get("pubkey") as? String)?.takeIf { it.length == 64 } } catch (_: Exception) { null }

    /** The app's key (its own child may have to be made, with the box), then [then] with it. */
    private fun keyThen(q: Nip55Req, then: (String) -> Unit) {
        work.execute {
            try { val k = phone.appKey(phone.appGrant(q.pkg)!!); later(q) { then(k) } }
            catch (e: Exception) { later(q) { failed(q, e) } }
        }
    }

    /**
     * Back on the main thread with what the worker found for [q], if [q] is still the one on screen and unanswered.
     * Otherwise it's dropped: [q] was answered meanwhile (Back while "Signing with your box…" was showing), and its
     * late result must neither go to the app nor land on the request after it (before 2026-11-30 it went out under
     * the next request's id).
     */
    private fun later(q: Nip55Req, block: () -> Unit) = activity.runOnUiThread {
        if (queue.live(q)) block() else ErrorLog.record("nip55", null, "app" to q.pkg, "type" to q.type, "why" to "answered before the work was done, result dropped")
    }

    private fun sign(ev: Event, approved: Boolean) {
        current.value = Stage.Working(if (approved) "Signing…" else "Signing with your box…")
        val q = r
        work.execute {
            try {
                val signed = phone.signForApp(phone.appGrant(q.pkg)!!, ev, approved)
                later(q) { answer(q, "result" to signed.sig, "signature" to signed.sig, "event" to signed.toJson()) }
            } catch (e: NeedsApproval) {
                val g = phone.appGrant(q.pkg)
                later(q) { current.value = Stage.Approve(e.what, e.level, g != null && phone.offersSwitch(g, ev)) } // your server saw what this phone missed
            } catch (_: Revoked) {
                later(q) { current.value = Stage.Connect() }
            } catch (e: Exception) {
                later(q) { failed(q, e) }
            }
        }
    }

    private fun crypt() {
        current.value = Stage.Working("Working with your box…")
        val q = r
        work.execute {
            try {
                val g = phone.appGrant(q.pkg)!!
                val encrypt = q.type.endsWith("encrypt")
                val peer = peerKey(q.peer)!!
                val out = if (q.type.startsWith("nip44")) phone.nip44(g, peer, q.payload, encrypt) else phone.nip04(g, peer, q.payload, encrypt)
                later(q) { answer(q, "result" to out) }
            } catch (e: Exception) {
                // A message that doesn't open: the app hears no, and you aren't shown it (see [unreadable]).
                val appsFault = !q.type.endsWith("encrypt") && unreadable(e)
                later(q) { if (appsFault) quietNo(q, "can't open or address it", e) else failed(q, e) }
            }
        }
    }

    private fun zap() {
        current.value = Stage.Working("Working with your box…")
        val q = r
        work.execute {
            val out = try { phone.decryptZap(phone.appGrant(q.pkg)!!, q.payload) } catch (e: Exception) { ErrorLog.record("nip55", e, "app" to q.pkg, "type" to q.type); null }
            later(q) { if (out != null) answer(q, "result" to out) else quietNo(q, "private zap not to this key, or sent by it") }
        }
    }

    /** The site behind a callback URL: https, or http on this machine for a site being built. */
    private fun webOrigin(url: String): String? {
        val u = android.net.Uri.parse(url)
        val host = u.host ?: return null
        if (u.scheme != "https" && !(u.scheme == "http" && host in setOf("localhost", "127.0.0.1"))) return null
        return "${u.scheme}://$host${if (u.port > 0) ":${u.port}" else ""}"
    }

    /** [q]'s answer: for [q] itself, whichever request is on screen by now ([Nip55Queue.answer] drops it if [q] was answered). */
    private fun answer(q: Nip55Req, vararg extras: Pair<String, String>) {
        if (!queue.answer(q, mapOf("package" to activity.packageName) + extras.toMap()))
            ErrorLog.record("nip55", null, "app" to q.pkg, "type" to q.type, "why" to "late answer dropped")
    }

    /** No, or back: the asking app hears it was rejected. A no to connecting it, or to its messages, is a no to the ones of those it has waiting, too. */
    fun reject() {
        val q = r
        if (!queue.live(q)) return
        // A no to connecting it, or to its messages, is remembered (Nip55Memory): its next requests are a quiet no, not this sheet again.
        if (app) when (current.value) {
            is Stage.Connect -> memory.declineConnect(q.pkg)
            Stage.Dms -> memory.declineDms(q.pkg)
            else -> {}
        }
        val alike: (Nip55Req) -> Boolean = when (current.value) {
            is Stage.Connect, is Stage.Failed -> { w -> w.pkg == q.pkg }
            Stage.Dms -> { w -> w.pkg == q.pkg && (w.type.startsWith("nip04") || w.type.startsWith("nip44")) }
            else -> { _ -> false }
        }
        queue.reject(q, alike)
    }

    /** The app's request is one Marble can't or won't answer: it hears no, you aren't asked, and [why] goes to [ErrorLog]. */
    private fun quietNo(q: Nip55Req, why: String, e: Throwable? = null) {
        ErrorLog.record("nip55", e, "app" to q.pkg, "type" to q.type, "why" to why)
        queue.reject(q) { false }
    }

    /** [e] went wrong on this phone or with your box: in plain words on screen (the detail is in ErrorLog). */
    private fun failed(q: Nip55Req, e: Throwable, lead: String = "") {
        ErrorLog.record("nip55", e, "app" to q.pkg, "type" to q.type)
        fail(lead + phone.words(e))
    }

    private fun fail(text: String) { current.value = Stage.Failed(text) }

    /** A page's request is answered at once, at its own address (a no, by not answering). */
    private fun toPage(q: Nip55Req, a: Map<String, Any>) {
        val url = q.callback ?: return
        if (a["rejected"] == true) return
        // The page asked for the whole event or just the result; gzip as "Signer1" + base64.
        var value = ((if (q.returnType == "event") a["event"] else null) ?: a["result"] ?: "").toString()
        if (q.gzip) value = "Signer1" + java.util.Base64.getEncoder().encodeToString(
            java.io.ByteArrayOutputStream().also { b -> java.util.zip.GZIPOutputStream(b).use { it.write(value.toByteArray()) } }.toByteArray())
        activity.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url + android.net.Uri.encode(value))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    companion object {
        private val NONE = Nip55Req("get_public_key", "", "", null, null, "", "This app")

        /** One answer as the intent's own extras; more than one as NIP-55's `results`, a JSON list each with its id. */
        internal fun reply(answers: List<Map<String, Any>>): Intent = Intent().apply {
            for ((k, v) in replyExtras(answers)) if (v is Boolean) putExtra(k, v) else putExtra(k, v.toString())
        }

        /** The keys NIP-55's link-style requests carry after the payload (a web page's), so a `?` inside the payload (NIP-04's `?iv=`) isn't taken for the start of them. */
        private val LINK_KEYS = Regex("""\?(type|callbackUrl|returnType|compressionType|pubkey|pubKey|current_user|id|appName|permissions)=""")

        /** nostrsigner:<payload>?type=…&callbackUrl=… as the payload (still encoded) and the decoded parameters. */
        internal fun splitLink(data: String): Pair<String, Map<String, String>> {
            val at = LINK_KEYS.find(data)?.range?.first ?: return data to emptyMap()
            val query = data.substring(at + 1).split('&').filter { '=' in it }
                .associate { it.substringBefore('=') to try { URLDecoder.decode(it.substringAfter('='), "UTF-8") } catch (_: Exception) { it.substringAfter('=') } }
            return data.substring(0, at) to query
        }

        private val MESSAGE_TYPES = setOf("nip04_encrypt", "nip04_decrypt", "nip44_encrypt", "nip44_decrypt", "decrypt_zap_event")

        /** NIP-55's `permissions` (a JSON list of {type, kind}) asks for messages: reading or writing them, or private zaps. */
        internal fun asksForMessages(permissions: String?): Boolean = try {
            val a = JSONArray(permissions ?: return false)
            (0 until a.length()).any { a.optJSONObject(it)?.optString("type")?.lowercase() in MESSAGE_TYPES }
        } catch (_: Exception) { false }

        internal fun replyExtras(answers: List<Map<String, Any>>): Map<String, Any> =
            if (answers.size == 1) answers[0] else mapOf("results" to JSONArray(answers.map { JSONObject(it) }).toString())
    }
}

/** One request, as it came. Nothing that comes after it changes it. */
internal class Nip55Req(
    val type: String,
    val payload: String,
    val peer: String,
    /** The key the app thinks it is signed in as (NIP-55's current_user), if it says. */
    val asUser: String?,
    val id: String?,
    val pkg: String,
    /** Who's asking: the app's name, or the page's host. */
    val label: String,
    /** A web page's request (NIP-55 for the web): the answer goes back to this URL, not to an app. */
    val callback: String? = null,
    val returnType: String = "signature",
    val gzip: Boolean = false,
    /** Why Marble can't answer this one at all (no app to answer, a bad return address): turned down quietly. */
    val bad: String? = null,
    /** A sign-in that asked for messages up front (NIP-55's `permissions`): one Connect covers them. */
    val wantsDms: Boolean = false,
) {
    var event: Event? = null
    /** Its answer is given: anything that comes for it later is dropped. */
    var answered = false
}

/**
 * The requests the sheet has, in turn: one [current] (on screen or being worked on), the rest waiting. Each answer is
 * for the request it names, never for whichever is current by then; an app's answers are kept and go back together
 * ([finish]) once none is left, a page's go at once ([toPage]). No Android in here, so tests drive it.
 */
internal class Nip55Queue(
    private val start: (Nip55Req) -> Unit,
    private val toPage: (Nip55Req, Map<String, Any>) -> Unit,
    private val finish: (List<Map<String, Any>>) -> Unit,
) {
    var current: Nip55Req? = null
        private set
    private val waiting = ArrayDeque<Nip55Req>()
    private val answers = mutableListOf<Map<String, Any>>()

    fun add(q: Nip55Req) { if (current != null) waiting.addLast(q) else begin(q) }

    /** [q] is the one on screen and still waits for its answer. */
    fun live(q: Nip55Req) = q === current && !q.answered

    /** [q]'s answer [a]. False when [q] was already answered (a late result): nothing is sent. */
    fun answer(q: Nip55Req, a: Map<String, Any>): Boolean {
        if (q.answered) return false
        settle(q, a)
        if (q === current) advance()
        return true
    }

    /** No to [q], and to the waiting ones [alike] picks. */
    fun reject(q: Nip55Req, alike: (Nip55Req) -> Boolean) {
        if (q.answered) return
        settle(q, REJECTED)
        waiting.filter(alike).forEach { settle(it, REJECTED) }
        waiting.removeAll(alike)
        if (q === current) advance()
    }

    private fun begin(q: Nip55Req) { current = q; start(q) }

    private fun settle(q: Nip55Req, a: Map<String, Any>) {
        q.answered = true
        if (q.callback == null) answers += (q.id?.let { mapOf("id" to it) } ?: emptyMap()) + a else toPage(q, a)
    }

    /** On to the next request waiting, or, with none, the answers go back. */
    private fun advance() {
        current = null
        waiting.removeFirstOrNull()?.let { return begin(it) }
        finish(answers.toList())
    }

    companion object {
        val REJECTED = mapOf<String, Any>("rejected" to true)
    }
}
