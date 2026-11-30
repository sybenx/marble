package cc.aaro.cosign

import android.content.Context
import android.net.Uri
import cc.aaro.cosign.core.Asking
import cc.aaro.cosign.core.BoxAsk
import cc.aaro.cosign.core.BoxDown
import cc.aaro.cosign.core.Clock
import cc.aaro.cosign.core.HomeLetIn
import okhttp3.MediaType.Companion.toMediaType
import cc.aaro.cosign.core.NoteTries
import cc.aaro.cosign.core.NoteWaiter
import cc.aaro.cosign.core.Policy
import cc.aaro.cosign.core.Undoing
import cc.aaro.cosign.core.SiteScopes
import cc.aaro.keykin.core.Child
import cc.aaro.keykin.core.Children
import cc.aaro.keykin.core.Device
import cc.aaro.keykin.core.Fingerprint
import cc.aaro.keykin.core.Held
import cc.aaro.keykin.core.Invite
import cc.aaro.keykin.core.JoinText
import cc.aaro.keykin.core.KeykinDeviceProfile
import cc.aaro.keykin.core.KeykinException
import cc.aaro.keykin.core.KeykinGift
import cc.aaro.keykin.core.KeykinInvite
import cc.aaro.keykin.core.Me
import cc.aaro.keykin.core.Qr
import cc.aaro.keykin.core.Send
import cc.aaro.keykin.core.SiteSigner
import cc.aaro.keykin.core.Texts
import cc.aaro.qrst.core.CodeCheck
import cc.aaro.qrst.core.Event
import cc.aaro.qrst.core.Json
import cc.aaro.qrst.core.Mode
import cc.aaro.qrst.core.Nip19
import cc.aaro.qrst.core.Outcome
import cc.aaro.qrst.core.PairingParams
import cc.aaro.qrst.core.PairingUri
import cc.aaro.qrst.core.Phase
import cc.aaro.qrst.core.SignerTicket
import cc.aaro.qrst.core.SignerTicketProfile
import cc.aaro.qrst.core.SystemEnv
import cc.aaro.qrst.core.hexToBytes
import cc.aaro.qrst.core.isHex32
import cc.aaro.qrst.core.toHex
import cc.aaro.qrst.net.KeyValue
import cc.aaro.qrst.net.Store
import cc.aaro.qrst.net.Transfer
import cc.aaro.qrst.net.TransferDeps
import cc.aaro.qrst.net.TransferView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One account on this phone, on Keykin v2: this phone holds one piece of the key and its box holds
 * another, and any two pieces sign (the Keykin repo's SPEC.md). No whole key exists unless you form
 * it with a fingerprint.
 *
 * What it does: makes an account with a box or joins one; signs and encrypts for Marble, for apps on
 * this phone (NIP-55) and for sites (NIP-46: a scanned code, bunker:// and nostrconnect://); holds
 * anything destructive for your yes; lists and removes what is signed in; keeps what a change
 * replaced, so it can be undone; and makes account changes (add a device, unblock, cycle the keys,
 * form the whole key, log in to the box's page) with the chip key, after a fingerprint.
 *
 * It lives in the signer process only (Proc); the UI has a stand-in, [Phone], that asks it over [ISigner].
 */
class Signer(private val context: Context, val slot: String = "0") {
    private fun named(base: String) = if (slot == "0") base else "$base.$slot"
    interface Listener {
        fun onAsk(ask: Ask); fun onAskGone(id: String); fun onStatus()
        /** Something to say while the app isn't on screen (a sign-in that didn't go through). A tap opens [open] ("changes": Recent changes), or the app. */
        fun onNotice(title: String, text: String, open: String? = null) {}
        /** Something hard to undo waits for Yes or No: shown with both as buttons. */
        fun onTap(t: Tap) {}; fun onTapGone(id: String) {}
    }

    private val secrets = Secrets(context, slot)
    private val lists = Lists(context, slot)
    private val env = SystemEnv
    val ui = MutableStateFlow(Ui())
    @Volatile var listener: Listener? = null
    /** Called when this account is left, so the app can forget it (Signers). */
    @Volatile var onLeft: ((Signer) -> Unit)? = null

    /** Which account this is, for a notification or a list: its npub, shortened. */
    val label get() = ui.value.member?.group?.npub?.let { if (it.length > 20) it.take(12) + "…" + it.takeLast(6) else it } ?: "New key"
    val isMember get() = ui.value.member != null
    /** One device and one box: lose this phone and the account is gone. */
    val needsSecondDevice get() = !ui.value.keptKey && (ui.value.member?.group?.members?.let { ms -> ms.count { !it.blocked } <= 2 } ?: false)

    private val prefs = context.getSharedPreferences(named("keykin-account"), Context.MODE_PRIVATE)
    private val work = Executors.newCachedThreadPool()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var pinger: ScheduledFuture<*>? = null
    /** Every 30 minutes: your lists on your relays, for changes made somewhere else ([checkLists]). */
    private var lookout: ScheduledFuture<*>? = null
    /** One request to the box at a time: a piece that is being caught up after a cycle must not be used meanwhile. */
    private val boxLock = Any()

    // --- What this phone keeps (all of it sealed by Secrets) -------------------------------------

    @Volatile private var meNow: Me? = null
    /** This device: its member key, made on first use, its name, and its chip key if it has a fingerprint. */
    private fun me(): Me = meNow ?: synchronized(this) {
        meNow ?: run {
            val o = secrets.load("device")?.let(::JSONObject)
                ?: JSONObject().put("sk", env.random(32).toHex()).put("name", DeviceLabel.readable(context)).also { secrets.save("device", it.toString()) }
            val chip = try { Chip.publicKey(context, slot) } catch (_: Exception) { null }
            Me(o.getString("sk").hexToBytes(), o.getString("name"), chip).also { meNow = it }
        }
    }
    @Volatile private var held: Held? = null
    /**
     * Tier 1: the whole key on this phone, sealed by Secrets, and nothing else needed. It signs for Marble, for
     * apps and for sites by itself. Kept after a move to a box too (tier 2), as the backup, until you forget it.
     */
    private fun localKey(): ByteArray? = secrets.load("nsec")?.let { try { it.hexToBytes() } catch (_: Exception) { null } }
    @Volatile private var localPub: String? = null
    /** The account's public key (hex): the box account's, or the one of the key on this phone. */
    private fun accountHex(): String? = held?.npub ?: localPub
    /** Signing with the key on this phone, not with the box. */
    private val tier1 get() = held == null && localPub != null
    private fun keep(h: Held) { held = h; h.changed = { secrets.save("held", it.json().toString()) }; secrets.save("held", h.json().toString()) }
    private fun helpers(): List<String> = secrets.load("helpers")?.let { JSONArray(it) }?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
    /** The box, then devices that listen when it is off (Keykin SPEC §8g): those only sign and make message keys. */
    private fun send(h: Held): Send = Device.withHelpers(Device.http(h.addr), helpers().map { Device.http(it) })
    private fun fp(title: String, subtitle: String = Asking.ACCOUNT_CHANGE): Fingerprint = { bytes -> Chip.sign(context, slot, title, bytes, subtitle) }

    private fun membersFrom(a: JSONArray) = List(a.length()) { a.getJSONObject(it).let { m -> Member(m.getInt("i"), m.getString("name"), m.getString("kind"), m.getString("key"), m.optBoolean("blocked"), m.optBoolean("chip"), m.optLong("added")) } }
    /** Tier 1: just this phone, no box. */
    private fun localMembership(pub: String): Membership {
        val mine = me()
        return Membership(1, sites.pubkey, Group(pub, Nip19.npub(pub), 1, sites.sites().flatMap { it.relays }.distinct(), listOf(Member(1, mine.name, "device", mine.key, chip = mine.chip != null))), 0, "", "", mine.chip != null)
    }
    private fun membership(h: Held, members: List<Member>): Membership {
        val mine = me()
        val list = members.ifEmpty { listOf(Member(h.piece.i, mine.name, "device", mine.key, chip = mine.chip != null), Member(0, "Your box", "box", h.boxKey)) }
        return Membership(h.piece.i, sites.pubkey, Group(h.npub, Nip19.npub(h.npub), 2, sites.sites().flatMap { it.relays }.distinct(), list), h.epoch, h.addr, h.boxKey, mine.chip != null)
    }

    /** Something never done by accident (level 2) that the box did not sign: [w] is its question. */
    private fun fingerprintWords(code: String, w: String) = if (code == "no_chip_key")
        "${w.trimEnd('.', ' ')}: this needs your fingerprint, and this phone has none set up. Add one in the phone's settings, then add this phone again."
        else "${w.trimEnd('.', ' ')}: your box didn't take this phone's fingerprint, so nothing was signed."

    /** What to tell you about [e], in plain words. Every error that gets here is also recorded in [ErrorLog], codes and all. */
    internal fun why(e: Throwable): String {
        val code = (e as? KeykinException)?.code
        if (code != "cancelled" && code != "denied") ErrorLog.record("signer", e, "slot" to slot)
        return words(e)
    }
    /** [e] in plain words, not recorded (see [why]). */
    internal fun words(e: Throwable): String = when ((e as? KeykinException)?.code) {
        "blocked" -> "This phone is blocked from your account. Unblock it from another of your devices, or from your box's page."
        "no_box" -> "Couldn't reach your box. Is this phone on the same network as it?"
        "needs_fingerprint", "no_chip_key" -> (e as KeykinException).why?.let { w -> fingerprintWords(e.code, w) }
            ?: "This phone has no fingerprint set up, so it can't change your account. Add one in the phone's settings, then add this phone again."
        "cancelled" -> "Cancelled. Nothing changed."
        "fingerprint_changed" -> "The fingerprints on this phone changed, so it can no longer approve changes. Block this phone from another device and add it again."
        "pending_welcome" -> "A device you added hasn't finished joining. Finish that first, then try again."
        "bad_qr", "bad_invite", "bad_join", "bad_keygen" -> "That code is damaged or old. Ask for a new one."
        "wrong_box" -> "That code is from a different box than your account's."
        "wrong_account" -> "That code is for a different account."
        "no_account" -> "$appName isn't set up yet."
        "denied" -> "You said no."
        "needs_tap", "dated_ahead" -> (e as KeykinException).let { k -> k.why ?: if (k.code == "needs_tap") "Your box asks for your Yes before signing this." else "Your box won't sign something dated ahead." }
        "site_silent" -> "The site didn't answer. Ask it for a new code."
        "digits_differ" -> "The digits were different, so nothing was sent."
        "site_declined" -> "The site cancelled."
        "no_relay" -> "Couldn't reach the site's relay."
        // Marble's own sentences (error(…), check(…), or why() thrown on) say what to do; any other exception's text doesn't.
        null -> e.message?.takeIf { e is IllegalStateException && it.isNotBlank() }
            ?: if (e is java.io.IOException) "Couldn't connect. Check this phone's connection, then try again." else "That didn't work. Try again in a moment."
        // A code means nothing to you (it's in ErrorLog).
        else -> "That didn't work. Try again in a moment."
    }
    /** Marble talks https only (its network rules). A box at a plain http address can't be reached, so say that and not "no box". */
    private fun plainHttp(addr: String): String? {
        if (!addr.startsWith("http://")) return null
        val host = try { java.net.URI(addr).host } catch (_: Exception) { null } ?: return null
        return if (android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)) null
            else "Your box's address ($addr) is plain http, and $appName only connects over https. Give the box an https address, then use the code its page shows there."
    }
    private fun blockedHere(e: Throwable) { if ((e as? KeykinException)?.code == "blocked") ui.update { it.copy(removedBy = "another of your devices, or your box's owner") } }

    // --- Starting and stopping ---------------------------------------------------------------------

    /** Start answering sites and keep the device list fresh, if this phone is in an account. Called by the service. */
    fun start() {
        if (held == null && localPub == null) return
        work.execute { try { sites.start() } catch (_: Exception) { } }
        if (pinger == null) pinger = timer.scheduleWithFixedDelay({ refresh() }, 0, 30, TimeUnit.SECONDS)
        if (held != null) waiter.start()
        if (lookout == null) lookout = timer.scheduleWithFixedDelay({ work.execute { checkLists(); homesDue() } }, 1, 30, TimeUnit.MINUTES)
        if (screenOff == null) {
            val r = object : android.content.BroadcastReceiver() { override fun onReceive(c: Context?, i: android.content.Intent?) { sharedXs.forgetAll() } }
            context.registerReceiver(r, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF))
            screenOff = r
        }
        watchNetwork()
    }
    fun stop() { pinger?.cancel(false); pinger = null; lookout?.cancel(false); lookout = null; waiter.stop(); sites.stop(); sharedXs.forgetAll(); unwatchNetwork() }

    /** When the phone gets a network back, or moves to another, sites' relays are tried at once instead of after a wait. */
    private var netWatch: android.net.ConnectivityManager.NetworkCallback? = null
    private fun watchNetwork() {
        if (netWatch != null) return
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private var last: android.net.Network? = null
            override fun onAvailable(n: android.net.Network) {
                val moved = last != null && last != n; last = n
                work.execute { try { sites.reconnectNow(fresh = moved) } catch (_: Exception) { } }
            }
        }
        try { cm.registerDefaultNetworkCallback(cb); netWatch = cb } catch (_: Exception) { }
    }
    private fun unwatchNetwork() {
        val cb = netWatch ?: return; netWatch = null
        try { context.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } catch (_: Exception) { }
    }

    /** Ask the box who is in the account. Also how this phone learns it was blocked. */
    fun refresh() {
        val h = held ?: return
        try {
            val (list, _, password) = Device.membersStatus(me(), h, send(h))
            secrets.save("helpers", JSONArray(list.filter { it.addr != null && it.key != me().key }.map { it.addr }).toString())
            val members = list.map { Member(it.i, it.name, it.kind, it.key, it.blocked, it.chip, it.added) }
            secrets.save("members", JSONArray(list.map { JSONObject().put("i", it.i).put("name", it.name).put("kind", it.kind).put("key", it.key).put("blocked", it.blocked).put("chip", it.chip).put("added", it.added) }).toString())
            ui.update { it.copy(member = membership(h, members), relaysUp = 1, removedBy = null, needsCycle = members.any { m -> m.blocked }, hasPassword = password ?: it.hasPassword,
                online = members.associate { m -> m.idx to (m.isBox || m.idx == h.piece.i) }) }
            reportGrants(h)
            try { takeNotes(h, Device.notes(me(), h, send(h))) } catch (_: Exception) { }
            if (pinger != null) waiter.start()           // the account was joined after start(), say
        } catch (e: Exception) {
            blockedHere(e)
            ui.update { it.copy(relaysUp = 0, online = it.member?.let { m -> mapOf(m.idx to true) } ?: emptyMap()) }
        }
        listener?.onStatus()
    }

    // --- What is signed in, as the box knows it (Keykin SPEC 11.5) ---------------------------------
    //
    // Each site and app this phone let in has a grant id. The box is told the list, so the account
    // page can show it, and every signature for a site or an app names its grant. Revoking at the
    // box (from the account page, or from here) makes the box refuse that grant from any device.

    private fun grantOf(g: AppGrant) = g.pk.take(32)
    /**
     * Each site carries its two switches, and the box may answer with the ones the account page wants changed
     * (`scopes`). Those are set here as the site's sheet sets them; the report that follows carries the new
     * switches back, which tells the box it is done. [echo]: this report is that one. Whatever its reply changes
     * waits for the next regular report, so a box that keeps asking cannot keep this phone reporting.
     */
    private fun reportGrants(h: Held, echo: Boolean = false) {
        val mine = (try { sites.sites() } catch (_: Exception) { emptyList() }).map { Device.Grant(it.grant, "site", it.label, it.added, it.key, it.device, it.how, it.lists, it.dms) } +
            apps.all.keys.mapNotNull { appGrant(it) }.filter { it.pkg != context.packageName }.map { Device.Grant(grantOf(it), "app", it.label, appTimes.getLong(it.pkg + ":added", 0)) }
        val reply = try { Device.grantsReply(me(), h, mine, send(h)) } catch (_: Exception) { return }   // an older box: it keeps no list
        if (reply.revoked.isNotEmpty()) dropRevoked(reply.revoked.toSet())
        if (reply.scopes.isEmpty()) return
        quietGrants.set(true)
        val changed = try { SiteSwitches.fromPage(sites, reply.scopes, sharedXs::forget, ::note) } catch (_: Exception) { 0 } finally { quietGrants.remove() }
        if (changed > 0 && !echo) work.execute { reportGrants(h, echo = true) }
    }
    /** The box says these were revoked: they go from this phone's lists too. */
    private fun dropRevoked(ids: Set<String>) {
        rememberRevoked(ids)
        for (s in sites.sites()) if (s.grant in ids) { sites.signOut(s.key); note("${s.label} was signed out from your account page", "denied") }
        for (g in apps.all.keys.mapNotNull { appGrant(it) }) if (grantOf(g) in ids) { apps.edit().remove(g.pkg).apply(); note("${g.label} was signed out from your account page", "denied") }
        sharedXs.forgetAll(); showSites()
    }
    /** Set while the account page's switches are applied: the report after them is sent once, not once per site. */
    private val quietGrants = ThreadLocal<Boolean>()
    private fun grantsChanged() { if (quietGrants.get() == true) return; val h = held ?: return; work.execute { reportGrants(h) } }

    // --- Things the account page started, for this phone to finish (Keykin SPEC 11.6) --------------

    // A signed-in account page has the person's authority (Aaron, 2026-11-17), so this phone just does
    // what it asks: add a device, make a bunker link, become a site's signer. Only what is hard to undo
    // (removing blocked devices for good) asks Yes or No here first, and No signs that browser out.

    private val notesSeen = NoteTries()
    /**
     * Besides the 30-second check, one request held open at the box (Keykin SPEC 11.6): the box answers it
     * when the account page leaves a note, so the page hears back in about a second. On its own thread, with
     * a read timeout past the box's 25 seconds. An older box refuses it, and the 30-second check carries on.
     */
    private val waiter = NoteWaiter(
        wait = { seen ->
            val h = held ?: throw KeykinException("no_account")
            Device.notesWait(me(), h, Device.WAIT_MOST, seen, Device.http(h.addr, Device.WAIT_READ_MS))
        },
        take = { list ->
            val h = held
            if (h != null && list.any { !notesSeen.has(it.id) }) {
                if (debuggable) android.util.Log.i("Keykin", "notes_wait: ${list.size} note(s) at ${System.currentTimeMillis()}")
                awake { takeNotes(h, list) }
            }
        })
    /** Keeps the CPU on while answering, for at most 30 seconds, so the phone does not sleep halfway through. */
    private fun awake(f: () -> Unit) {
        val lock = try {
            (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "marble:notes")
                .apply { setReferenceCounted(false); acquire(30_000) }
        } catch (_: Exception) { null }
        try { f() } finally { try { if (lock?.isHeld == true) lock.release() } catch (_: Exception) { } }
    }
    /**
     * Does what the account page asked, for each note in [list] this phone has not done yet. A note that
     * failed is tried again on the next check, three tries in all, and only the last failure is shown.
     */
    private fun takeNotes(h: Held, list: List<Device.Note>) {
        for (n in list) {
            if (!notesSeen.begin(n.id)) continue
            try {
                when (n.kind) {
                    "invite" -> {
                        val inv = Texts.readInvite(n.text)
                        synchronized(boxLock) { Device.add(me(), h, inv, null, send(h), n.id) }
                        Device.noteDone(me(), h, n.id, Texts.join(h, loginOrigin()), send(h))
                        note("Added ${inv.name} to your account, from your account page", "approved")
                    }
                    "bunker" -> { Device.noteDone(me(), h, n.id, sites.bunker(signerRelays(), SiteSigner.siteName(n.text), n.lists, n.dms), send(h)); note("Made a bunker link for your account page", "approved") }
                    "nostrconnect" -> {
                        val uri = Uri.parse(n.text.trim().replaceFirst(Regex("^nostrconnect:(?!//)"), "nostrconnect://"))
                        val client = uri.host?.lowercase(); val secret = uri.getQueryParameter("secret")
                        val relays = uri.getQueryParameters("relay").filter { it.startsWith("wss://") || (debuggable && it.startsWith("ws://")) }
                        if (!isHex32(client) || relays.isEmpty() || secret.isNullOrBlank()) throw KeykinException("bad_qr")
                        // Which key, and what to call it (SPEC 11.6): a site signed in before keeps its choice, else the card's.
                        val pick = SiteChoice.forNote(uri.getQueryParameter("url"), uri.getQueryParameter("name"), n.from, n.signAs, try { sites.sites() } catch (_: Exception) { emptyList() }, movedSites())
                        val origin = pick.name
                        pick.place?.let { childFor(it) }
                        // The site's switches, as the person set them on the account page's card. From a box too old to
                        // carry them: "Read your private lists" on when the code asks to decrypt, as a scan has it (SPEC 11.6).
                        val lists = if (n.scoped) n.lists else SiteScopes.asksLists(uri.getQueryParameter("perms"))
                        sites.acceptNostrConnect(client!!, relays, secret, origin, pick.place, lists, n.dms, how = if (n.from != null) "login" else "paste", device = uri.getQueryParameter("device"))
                        pointerCheck(h)
                        Device.noteDone(me(), h, n.id, "ok", send(h))
                        note(if (pick.place != null) "Connected $origin with a new account, from your account page" else "Connected $origin, from your account page", "approved")
                    }
                    "cycle" -> if (n.tap) {
                        ui.value.tap?.let { old -> listener?.onTapGone(old.id) }
                        ui.update { it.copy(tap = Tap(n.id, "Remove blocked devices for good?", "Your account page asked. Their pieces stop working, and this can't be undone. No also signs that browser out of your account page.")) }
                        ui.value.tap?.let { listener?.onTap(it) }; Cosign.host.joined(context)
                    }
                    // Make the box's page the account's sign-in page (SPEC 11.1), after a password or passkey sign-in there.
                    "pointer" -> {
                        val asked = LoginPointer.requested(n.text)
                        if (asked == null) {
                            Device.noteDone(me(), h, n.id, "declined", send(h))
                            note("Your account page asked to change your sign-in page, but didn't name an https page. Said No.", "denied")
                        } else {
                            ui.value.tap?.let { old -> listener?.onTapGone(old.id) }
                            ui.update { it.copy(tap = Tap(n.id, "Make ${host(asked)} your sign-in page?", "Sites that look you up by name will send you there to sign in.",
                                "pointer", asked, no = "Not now", yes = "Make it my sign-in page", danger = false)) }
                            ui.value.tap?.let { listener?.onTap(it) }; Cosign.host.joined(context)
                        }
                    }
                }
                notesSeen.worked(n.id)
            } catch (e: Exception) {
                // The box no longer has it (it ran out, or another device answered): nothing to try again.
                if ((e as? KeykinException)?.code == "gone") notesSeen.worked(n.id)
                else if (notesSeen.failedOnce(n.id)) note("Couldn't do what your account page asked (${n.kind}): ${why(e)}", "denied")
            }
        }
    }
    /** Yes or No to something hard to undo that the account page asked for. */
    /** [id] names the request a notification's button was for; an older one's buttons answer nothing. */
    fun tap(yes: Boolean, id: String? = null) {
        val t = ui.value.tap ?: return; val h = held ?: return
        if (id != null && id != t.id) return
        ui.update { it.copy(tap = null) }
        listener?.onTapGone(t.id)
        if (t.kind == "pointer") return work.execute { answerPointer(h, t, yes, 1) }
        if (yes) change("Removing blocked devices…") { me, _ ->
            Device.cycle(me, h, null, send(h), t.id)
            Device.noteDone(me, h, t.id, "ok", send(h))
            note("Removed blocked devices for good, from your account page", "approved")
        } else work.execute {
            try { Device.noteRefuse(me(), h, t.id, send(h)) } catch (_: Exception) { }
            note("Said No to your account page: removing blocked devices", "denied")
        }
    }

    // --- Username and password for the account page, and where that page is -----------------------

    /** Change the account page's username and password (text is "username\npassword"). Fingerprint. The box never sees the password. */
    fun setPassword(text: String) {
        val (username, password) = AccountPassword.unpack(text) ?: return
        AccountPassword.problem(username, password, password)?.let { p -> return ui.update { it.copy(error = p) } }
        change("Setting your password…") { me, h ->
            Device.passwordSet(me, h, username, password, fp("Set your account page's password"), send(h))
            prefs.edit().putString("username", username).apply()
            ui.update { it.copy(username = username, hasPassword = true) }
            note("Set a username and password for your account page", "approved")
        }
    }

    /**
     * Say where this account's login page is (Keykin SPEC 11.1): a small event signed by the account,
     * which marble.syb.lol reads for its account button. An empty [url] takes it away again.
     */
    fun setLoginPage(url: String) {
        val pub = accountHex() ?: return
        val origin = url.trim().trimEnd('/')
        if (origin.isNotEmpty() && !Regex("^https://[a-z0-9.-]+(:[0-9]+)?$").matches(origin)) return ui.update { it.copy(error = "A login page's address is https:// and a name, with nothing after it.") }
        ui.update { it.copy(working = "Signing…", error = null) }
        work.execute {
            try {
                // Both kinds during the move (SPEC 11.1): naming the page, or taking it away, on each.
                for (kind in LoginPointer.KINDS) publish(signNow(Event(pub, Clock.now(), kind, LoginPointer.tags(kind, origin.ifEmpty { null }), "").withId()))
                prefs.edit().putString("login-page", origin).apply()
                ui.update { it.copy(loginPage = origin.ifEmpty { null }) }
                note(if (origin.isEmpty()) "Removed your login page's address" else "Your login page is $origin", "approved")
            } catch (e: Exception) { ui.update { it.copy(error = why(e)) } }
            finally { ui.update { it.copy(working = null) } }
        }
    }

    /**
     * Keep the account's login-page pointer on its relays (Keykin SPEC 11.1). Right after joining a box,
     * and whenever this phone signs a site in by a nostrconnect code: a site looking someone up by name
     * (Marble Web, marking its code kk_login=missing) found no pointer, so this is when it matters. The newest pointer, if it names this box's login page, is sent again as it
     * is to any write relay that lacks it (no new signature). A new one is signed only when no relay has
     * any. A pointer removed on purpose (no url) or naming another page is the person's choice: left alone.
     */
    private fun pointerCheck(h: Held, afterJoin: Boolean = false) {
        if (!pointerBusy.compareAndSet(false, true)) return
        work.execute {
            try { pointerStep(h, afterJoin) }
            catch (e: Exception) { if (debuggable) android.util.Log.i("Keykin", "pointer failed: $e") }
            finally { pointerBusy.set(false) }
        }
    }
    private val pointerBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * Where this box's login page is: only ever the `loginPage` a box code or join text named, remembered when it was
     * scanned. Never guessed from the box's address: a lookalike domain proxying the real box would pass any check made
     * there, and the phone would sign a pointer sending people to it. Before 0.15.2 a guess was kept under "login-origin":
     * dropped, since it can't be told apart from a code's.
     */
    private fun loginOrigin(): String? {
        if (prefs.contains("login-origin")) prefs.edit().remove("login-origin").apply()
        return prefs.getString(LoginPointer.PREF, null)?.ifEmpty { null }
    }
    /**
     * The login pages this phone used before for account [pub] (hex). Kept in their own file, which removing
     * this phone from the account doesn't wipe: leaving and joining again at a new box is how a phone moves.
     */
    private val usedPages = context.getSharedPreferences(LoginPointer.USED_FILE, Context.MODE_PRIVATE)
    private fun usedList(key: String): List<String> = try {
        usedPages.getString(key, null)?.let { JSONArray(it) }?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
    } catch (_: Exception) { emptyList() }
    private fun usedLoginPages(pub: String) = usedList(pub)
    /** The switches the person said Keep to, for account [pub] ([LoginPointer.pair]). */
    private fun declinedSwitches(pub: String) = usedList("$pub:declined")
    /** Joined a box whose code named [next] (or none): that is the current login page now, and the one before joins the used ones. */
    private fun joinedLoginPage(pub: String, next: String?) {
        val (now, used) = LoginPointer.joined(loginOrigin(), usedLoginPages(pub), next)
        prefs.edit().apply { if (now != null) putString(LoginPointer.PREF, now) else remove(LoginPointer.PREF) }.apply()
        usedPages.edit().putString(pub, JSONArray(used).toString()).apply()
    }
    /** One check. True when it settled (nothing more to do until the next one), false when no relay answered. */
    private fun pointerStep(h: Held, afterJoin: Boolean = false): Boolean {
        val pub = accountHex() ?: return false
        // No login page named by the box's code: nothing is published, not even an existing pointer sent around.
        val origin = loginOrigin() ?: return true
        // A debug build told to use test relays stays on them; otherwise ask the account's own and Marble's.
        val testing = debuggable && context.getSharedPreferences("keykin", 0).getString("signer-relays", null) != null
        val writes = writeRelays()
        val look = if (testing) writes else (writes + DEFAULT_RELAYS).distinct()
        val filter = "{\"kinds\":[10002,${LoginPointer.KIND},${LoginPointer.LEGACY}],\"authors\":[\"$pub\"]}"
        var byRelay = queryEach(look, filter)
        // The account's own write list, if a relay had it and this phone hadn't seen it.
        val outbox = byRelay.values.flatten().filter { it.kind == 10002 && it.pubkey == pub && it.verify() }.maxByOrNull { it.createdAt }
            ?.tags?.filter { it.size > 1 && it[0] == "r" && (it.size < 3 || it[2] == "write") }?.map { it[1] }.orEmpty().take(6)
        val targets = if (testing) writes else (writes + outbox).distinct()
        val more = targets - look.toSet()
        if (more.isNotEmpty()) byRelay = byRelay + queryEach(more, filter)
        val plan = LoginPointer.plan(origin, pub, byRelay, targets, usedLoginPages(pub), afterJoin, declinedSwitches(pub))
        if (debuggable) android.util.Log.i("Keykin", "pointer for ${pub.take(8)}: $plan (origin $origin, ${byRelay.size} of ${(look + more).size} relays answered)")
        val to = if (testing) writes else (targets + DEFAULT_RELAYS).distinct()
        when (plan) {
            is LoginPointer.Plan.Wait -> return false
            is LoginPointer.Plan.Leave -> return true
            is LoginPointer.Plan.Act -> {
                // A copy a relay lacks goes again as it is (no new signature); a kind no relay has, or one naming a page left behind, is signed anew.
                for (c in plan.resend) publish(c.event, c.to)
                signPointers(pub, plan.origin, plan.sign, to)
                return true
            }
            is LoginPointer.Plan.Ask -> {
                pendingSwitch = Triple(pub, plan, to)
                ui.update { it.copy(loginSwitch = LoginSwitch(host(plan.named), host(plan.current))) }
                return true
            }
        }
    }
    private fun signPointers(pub: String, origin: String, kinds: List<Int>, to: List<String>) {
        for (kind in kinds) publish(signNow(Event(pub, Clock.now(), kind, LoginPointer.tags(kind, origin), "").withId()), to)
        if (kinds.isNotEmpty() && (kinds.size == LoginPointer.KINDS.size || prefs.getString("login-page", null) != origin)) {
            prefs.edit().putString("login-page", origin).apply()
            ui.update { it.copy(loginPage = origin) }
            note("Your account's sign-in page is now $origin", "approved")
        }
    }
    private fun host(origin: String) = try { java.net.URI(origin).let { u -> u.host + if (u.port != -1) ":${u.port}" else "" } } catch (_: Exception) { origin.removePrefix("https://") }
    /** The question [LoginPointer.Plan.Ask] put on screen: the account, the plan, and the relays new pointers go to. */
    @Volatile private var pendingSwitch: Triple<String, LoginPointer.Plan.Ask, List<String>>? = null
    /**
     * The person's answer to "Your sign-in page is X. Switch it to Y?". Switch: new pointers (both kinds) naming this
     * box's page, and X counts as a page this phone used. Keep: that pair is never asked about again.
     */
    fun answerLoginSwitch(switch: Boolean) {
        val (pub, ask, to) = pendingSwitch ?: return ui.update { it.copy(loginSwitch = null) }
        pendingSwitch = null
        ui.update { it.copy(loginSwitch = null) }
        val a = LoginPointer.answer(ask, switch, usedLoginPages(pub), declinedSwitches(pub))
        usedPages.edit().putString(pub, JSONArray(a.used).toString()).putString("$pub:declined", JSONArray(a.declined).toString()).apply()
        val sign = a.sign ?: return
        work.execute {
            try { signPointers(pub, sign, LoginPointer.KINDS, to) }
            catch (e: Exception) { ui.update { it.copy(error = "Couldn't switch your sign-in page: ${why(e)}") } }
        }
    }

    /**
     * The person's answer to the account page's "make this my sign-in page" (a `pointer` note, [LoginPointer.made]).
     * Yes: both kinds naming it go to the account's write relays, whatever the pointer named before, it is this
     * account's current page, and the box hears `ok`. No: the box hears `declined`. Try [n] of three: a failure is
     * tried again 5 seconds later, and only the last is shown. A note the box no longer has (it ran out) is dropped.
     */
    private fun answerPointer(h: Held, t: Tap, yes: Boolean, n: Int, signed: Boolean = false) {
        val asked = t.origin ?: return
        val pub = accountHex() ?: return
        var done = signed; val busy = "Making ${host(asked)} your sign-in page…"
        try {
            val m = LoginPointer.made(asked, yes, loginOrigin(), usedLoginPages(pub))
            if (m.sign != null && !done) {
                // Ran out while the sheet was up: nothing is published for a request no one is waiting on.
                if (Device.notes(me(), h, send(h)).none { it.id == t.id }) return
                ui.update { it.copy(working = busy) }
                val testing = debuggable && context.getSharedPreferences("keykin", 0).getString("signer-relays", null) != null
                signPointers(pub, m.sign, LoginPointer.KINDS, if (testing) writeRelays() else (writeRelays() + DEFAULT_RELAYS).distinct())
                prefs.edit().apply { if (m.current != null) putString(LoginPointer.PREF, m.current) else remove(LoginPointer.PREF) }.apply()
                usedPages.edit().putString(pub, JSONArray(m.used).toString()).apply()
                done = true
            }
            LoginPointer.reply(me(), h, t.id, m, send(h))
            if (!yes) note("Said Not now to your account page: making ${host(asked)} your sign-in page", "denied")
        } catch (e: Exception) {
            if ((e as? KeykinException)?.code == "gone") return
            if (n >= 3) note("Couldn't make ${host(asked)} your sign-in page: ${why(e)}", "denied")
            else timer.schedule({ work.execute { answerPointer(h, t, yes, n + 1, done) } }, 5, TimeUnit.SECONDS)
        } finally { ui.update { if (it.working == busy) it.copy(working = null) else it } }
    }

    // --- Scanning: the box's code, a device's invite, the join text, a site's code -----------------

    private var pendingQr: Qr? = null
    private var pendingJoin: JoinText? = null
    private var pendingInvite: Invite? = null
    private var pendingLogin: String? = null

    /** Whatever the camera read. */
    fun scanned(text: String) = scan(text, false)
    /** The same, for a code that was copied and pasted: a site's code is then checked by comparing digits. */
    fun pasted(text: String) = scan(text, true)

    private fun scan(text: String, pasted: Boolean) {
        val t = text.trim()
        val err = { s: String -> ui.update { it.copy(error = s) } }
        // Back from the account page after "Use my name" (Keykin SPEC 11.6): this phone's approval code.
        if (t.startsWith(NAMED_RETURN) || t.startsWith("marble://joined")) return namedBack(t)
        // A new device's one code (Keykin SPEC 8b, QRST keykin-device).
        PairingUri.allowLoopback = debuggable
        try { PairingUri.parse(t) } catch (_: Exception) { null }?.takeIf { it.profile == KeykinDeviceProfile.id }?.let { p -> return scannedAddCode(t, p, pasted || PairingUri.isHandoff(t)) }
        if (t.startsWith("{")) {
            val o = try { JSONObject(t) } catch (_: Exception) { return err("That isn't a code $appName understands.") }
            if (o.optInt("keykin") != 2) return err("That isn't a code $appName understands.")
            try {
                when {
                    o.has("login") -> {
                        if (!isMember) return err("Set up your account on this phone first.")
                        val addr = o.getJSONObject("login").optString("addr")
                        val host = try { java.net.URI(addr).host ?: addr } catch (_: Exception) { addr }
                        pendingLogin = t; connecting = null; nostrConnect = null
                        val who = prefs.getString("username", null) ?: ui.value.member?.group?.npub?.let { it.take(12) + "…" + it.takeLast(6) } ?: ""
                        ui.update { it.copy(error = null, loginAsk = LoginAsk(host, who, "12 hours")) }
                    }
                    o.has("invite") -> {
                        if (!isMember) return err("That's a new device's code. Scan it with a device that's already in your account.")
                        val inv = Texts.readInvite(t)
                        if (ui.value.member?.group?.members?.any { it.pk == inv.key } == true) return err("That device is already in your account.")
                        pendingInvite = inv
                        ui.update { it.copy(error = null, adding = AddingDevice(inv.key, inv.name.take(40))) }
                    }
                    o.has("join") -> {
                        if (isMember) return err("This phone is already in an account. Use Add another account first.")
                        val j = Texts.readJoin(t)
                        plainHttp(j.addr)?.let { return err(it) }
                        pendingJoin = j; pendingQr = null
                        ui.update { it.copy(error = null, joinCode = null, offer = Offer(j.addr, false, Nip19.npub(j.npub))) }
                    }
                    else -> {
                        if (isMember && !tier1) return err("This phone is already in an account. That code makes a new one: use Add another account first.")
                        val qr = Texts.qr(t)
                        plainHttp(qr.addr)?.let { return err(it) }
                        pendingQr = qr; pendingJoin = null
                        ui.update { it.copy(error = null, joinCode = null, offer = Offer(pendingQr!!.addr, true, bringing = bringing != null || tier1)) }
                    }
                }
            } catch (e: Exception) { err(why(e)) }
            return
        }
        if (t.startsWith("nostrconnect:")) { connectPasted = pasted; return scannedNostrConnect(t) }
        // The whole key, by QRST: another device's code to send it to, or one that sends it here.
        try { PairingUri.parse(t) } catch (_: Exception) { null }?.takeIf { it.profile == cc.aaro.qrst.core.NsecProfile.id }?.let { p ->
            return if (cc.aaro.qrst.core.scannerRole(p.mode) == cc.aaro.qrst.core.Role.SENDER) { if (isMember) scannedKeyCode(p, pasted) else err("That device is asking for a key. Set up your account here first.") }
            else if (isMember) err("That device is offering a key, and this phone already has an account. Use Add another account first.")
            else startMove(Transfer.join(moveDeps(), p, !pasted), "receive", !pasted)
        }
        if (t.startsWith("cosign:")) return err("That code is from the older Cosign servers. This version of $appName works with a Keykin box.")
        PairingUri.allowLoopback = debuggable
        val params = try { PairingUri.parse(t) } catch (_: Exception) { null }
        // A sign-in code that carries a nostrconnect:// fallback (`nc`): use the ticket if it's one for us, the fallback if not.
        val rest = if ('#' in t) t.substringAfter('#') else t.substringAfter('?', "")
        val nc = rest.split('&').firstOrNull { it.startsWith("nc=") }?.let { Uri.decode(it.removePrefix("nc=")) }
        if (nc != null && nc.startsWith("nostrconnect:") && (params == null || params.profile != SignerTicketProfile.id || params.mode != Mode.OFFER))
            return run { connectPasted = pasted; scannedNostrConnect(nc, SiteChoice.marked(t)) }
        when {
            params == null -> err("That isn't a code $appName understands.")
            !isMember -> err("Set up your account on this phone first.")
            params.profile != SignerTicketProfile.id -> err("That code is for something else (${params.profile}).")
            params.mode != Mode.OFFER -> err("That code isn't asking to sign in.")
            usedCode(params.token) -> err("You've already used that code. Ask the site for a new one.")
            else -> {
                connecting = params; connectPasted = pasted; nostrConnect = null; pendingLogin = null
                choice = siteChoice(params.origin, SiteChoice.marked(t))
                ui.update { it.copy(error = null, connect = confirmCard(params.origin ?: "This site", choice)) }
            }
        }
    }

    // --- Making an account with a box, or joining one ----------------------------------------------

    // --- Bringing in an account you already have (Keykin SPEC 2) ----------------------------------
    //
    // This phone splits the key with the box and signs with the pieces from then on. It KEEPS the whole
    // key, sealed like everything else here, as the account's backup (Aaron, 2026-11-17): it is how the
    // account comes back if the pieces are lost. Only you forget it, with "Forget the whole key on this
    // phone". Nothing else does, except removing this phone from the account, which says so first.

    private var bringing: ByteArray? = null
    /** The nsec typed in, as characters, wiped once read. Next comes the box's code. */
    // --- Moving the whole key between your devices by QRST (tier 1) ---------------------------------
    //
    // As QRST Signer does it: the receiving device shows a code, the sending device scans it, the person
    // there types the receiver's digits and says they understand the other device gets permanent control,
    // then gives a fingerprint. The key goes once, sealed, and the receiver keeps it.

    private var keyMove: Transfer<ByteArray>? = null
    private var sendTo: PairingParams? = null
    private fun moveDeps() = TransferDeps(cc.aaro.qrst.core.NsecProfile, qrstStore, env, "https://qrst.aaro.cc/", CodeCheck.TYPE)
    /** "I have an account on another device": show a code for that device to send the key to. */
    fun receiveKey() {
        if (isMember) return
        startMove(Transfer.show(moveDeps(), cc.aaro.qrst.core.Role.RECEIVER), "receive", true)
    }
    private fun startMove(t: Transfer<ByteArray>, kind: String, viaCamera: Boolean) {
        keyMove?.dispose(); keyMove = t
        t.onChange = { showMove(t, kind, viaCamera) }
        showMove(t, kind, viaCamera)
    }
    private fun showMove(t: Transfer<ByteArray>, kind: String, viaCamera: Boolean) {
        if (keyMove !== t) return
        val v = t.view(); val s = v.session
        var kept = ui.value.move?.kept == true
        // What arrived is on the view once the session has committed it; it is taken out (and wiped) off this callback.
        if (kind == "receive" && s.phase == Phase.ENDED && !kept) v.value?.let { k ->
            val copy = k.copyOf()
            try { becomeLocal(copy, "Received your key from another device"); kept = true } finally { copy.fill(0) }
            work.execute { t.takeValue()?.fill(0) }
        }
        ui.update { it.copy(move = KeyMove(kind, v.uri, s.phase.name, s.check.name, s.code, s.compare, s.rendering, s.outcome?.wire, v.connected, viaCamera, kept)) }
    }
    /** Receiving: keep what arrived. */
    fun keepKey() { keyMove?.accept() }
    fun declineKey() { keyMove?.decline() }
    /** A device's receive code was read here: ask first, nothing moves yet. */
    private fun scannedKeyCode(params: PairingParams, pasted: Boolean) {
        val k = localKey() ?: return ui.update { it.copy(error = "There's no key on this phone to send.") }
        k.fill(0)
        sendTo = params
        ui.update { it.copy(error = null, move = KeyMove("consent", viaCamera = !pasted)) }
    }
    /** The person said they understand, and gave the fingerprint: reach the other device. */
    fun sendKey() {
        val params = sendTo ?: return
        val camera = ui.value.move?.viaCamera ?: true
        work.execute {
            try {
                if (me().chip != null) Chip.sign(context, slot, "Send your key to that device", env.random(32))
                startMove(Transfer.join(moveDeps(), params, camera), "send", camera)
            } catch (e: Exception) { ui.update { it.copy(move = it.move?.copy(problem = why(e))) } }
        }
    }
    /** Sending: the digits the other device shows (typed), or Yes to the compared ones. The key leaves only here. */
    fun moveDigits(digits: String?) {
        val t = keyMove ?: return
        val k = localKey() ?: return
        when (t.view().session.check) {
            CodeCheck.TYPE -> t.enterCode(digits ?: "", k)
            CodeCheck.COMPARE -> if (digits == null) t.rejectMatch() else t.confirmMatch(k)
            else -> t.release(k)
        }
        note("Sent your key to another device", "approved")
    }
    fun closeMove() { keyMove?.let { try { if (it.view().session.phase != Phase.ENDED) it.cancel() } catch (_: Exception) { }; it.dispose() }; keyMove = null; sendTo = null; ui.update { it.copy(move = null) } }

    /** Tier 1: a new account, its key made here and kept here. No box, no server. */
    fun createLocal() {
        if (isMember) return
        val k = cc.aaro.qrst.core.generateSecretKey(env)
        try { becomeLocal(k, "Made your account on this phone") } finally { k.fill(0) }
    }
    private fun becomeLocal(k: ByteArray, line: String) {
        secrets.save("nsec", k.toHex())
        val pub = cc.aaro.qrst.core.publicKeyHex(k)
        localPub = pub
        ui.update { it.copy(member = localMembership(pub), keptKey = true, bringing = false, error = null, joining = null, offer = null) }
        note(line, "approved")
        start(); Cosign.host.joined(context)
    }

    fun importKey(chars: CharArray) {
        val t = chars.filter { !it.isWhitespace() }.toCharArray(); chars.fill(' ')
        val key = try {
            if (t.size == 64 && t.all { it in '0'..'9' || it in 'a'..'f' }) String(t).hexToBytes() else cc.aaro.qrst.core.Bech32.decodeNsec(t)
        } catch (_: Exception) { null } finally { t.fill(' ') }
        if (key == null || key.size != 32) return ui.update { it.copy(bringing = false, error = "That isn't an nsec (or a 64-character hex key). Nothing was kept.") }
        if (isMember) { key.fill(0); return ui.update { it.copy(error = "This phone is already in an account. Use Add another account first.") } }
        // Tier 1: it signs from here at once. A box comes later, only if you sign in to one.
        try { becomeLocal(key, "Brought your key to this phone") } finally { key.fill(0) }
    }
    fun cancelImport() { bringing?.fill(0); bringing = null; ui.update { it.copy(bringing = false) } }
    /** The person's own choice: the whole key goes from this phone. The pieces keep signing. */
    fun forgetKey() {
        if (held == null) return ui.update { it.copy(error = "On this phone your account is that key. To remove it, use Remove this phone from your account.") }
        secrets.save("nsec", null); localPub = null
        ui.update { it.copy(keptKey = false) }
        note("Forgot the whole key on this phone", "denied")
    }

    // --- One code: a new device signs in, a device in the account adds it (Keykin SPEC 8b) -------------
    //
    // The new device shows one code (QRST profile keykin-device) with its invite in it. A device in the account
    // scans it and decides what the new one gets, because only it knows the setup: with a box, a piece of its own
    // (this phone adds it, then sends the join text); with no box, the whole key (this phone keeps its own copy).
    // A camera scan has no digits. A pasted code or link compares five digits before anything is added. The new
    // device keeps what arrives with no second tap: the person pressed Sign in there.

    private fun addDeps(check: CodeCheck) = TransferDeps(KeykinDeviceProfile, qrstStore, env, ADD_BASE, check)
    private var signInT: Transfer<KeykinGift>? = null
    @Volatile private var signInTaken = false

    /** "Sign in" on a new device: show its one code and wait. */
    fun startSignIn() {
        if (isMember) return
        PairingUri.allowLoopback = debuggable
        signInT?.let { old -> try { old.cancel() } catch (_: Exception) { }; old.dispose() }
        signInTaken = false
        ui.update { it.copy(error = null, signIn = (it.signIn ?: SignInCode()).copy(uri = null, digits = null, connected = false)) }
        val t = Transfer.show(addDeps(CodeCheck.NONE), cc.aaro.qrst.core.Role.RECEIVER)
        signInT = t
        t.onChange = { showSignIn(t) }
        showSignIn(t)
    }
    fun closeSignIn() {
        signInT?.let { t -> try { t.cancel() } catch (_: Exception) { }; t.dispose() }
        signInT = null
        ui.update { it.copy(signIn = null) }
    }
    private fun showSignIn(t: Transfer<KeykinGift>) {
        if (signInT !== t) return
        val v = t.view(); val s = v.session
        if (s.phase == Phase.ACCEPT) work.execute { if (signInT === t) try { t.accept() } catch (_: Exception) { } }
        if (s.phase == Phase.ENDED) {
            if (v.value != null) { if (!signInTaken) { signInTaken = true; work.execute { takeGift(t) } }; return }
            // Ran out or went wrong before anything came: a fresh code, as if Sign in were pressed again.
            if (!signInTaken) { signInTaken = true; timer.schedule({ if (signInT === t) startSignIn() }, 1, TimeUnit.SECONDS) }
            return
        }
        val uri = v.uri?.let { try { KeykinDeviceProfile.withInvite(it, Texts.invite(me())) } catch (_: Exception) { null } }
        ui.update { u -> if (u.member != null) u else u.copy(signIn = (u.signIn ?: SignInCode()).copy(uri = uri, digits = s.code, connected = v.connected)) }
    }
    private fun takeGift(t: Transfer<KeykinGift>) {
        val g = t.takeValue() ?: return
        timer.schedule({ t.dispose() }, 2, TimeUnit.SECONDS)      // let the acknowledgement leave first
        when (g) {
            is KeykinGift.Join -> {
                signInT = null
                joinWith(JoinText(g.addr, g.boxKey, g.npub, g.loginPage))
            }
            is KeykinGift.Whole -> {
                signInT = null
                try { becomeLocal(g.nsec, "Signed in from your other device") } finally { g.nsec.fill(0) }
                ui.update { it.copy(signIn = null) }
            }
        }
    }
    /** Collects this phone's piece from the box the join text names (with the account page's approval code and verifier, when it went that way). */
    private fun joinWith(j: JoinText, code: String? = null, verifier: String? = null) {
        plainHttp(j.addr)?.let { msg -> return ui.update { it.copy(error = msg) } }
        ui.update { it.copy(joining = "Signing in…", error = null) }
        try {
            val h = Device.join(me(), j, Device.http(j.addr), code, verifier)
            keep(h)
            joinedLoginPage(h.npub, LoginPointer.fromCode(j.login, allowHttp = debuggable))
            ui.update { it.copy(joining = null, signIn = null, error = null, member = membership(h, emptyList())) }
            note("Joined your account on this phone", "approved")
            refresh(); start()
            Cosign.host.joined(context)
            pointerCheck(h, afterJoin = true)
        } catch (e: Exception) {
            ui.update { it.copy(joining = null, error = if ((e as? KeykinException)?.code == "no_box") "Couldn't reach your box at ${j.addr}." else why(e)) }
            if (code == null) startSignIn()
        }
    }

    /** A device in the account read a new device's code: ask "Add <name>?", nothing moves yet. */
    private var pendingAdd: Triple<PairingParams, KeykinInvite, Boolean>? = null
    private var addDigitsAnswer: CompletableFuture<Boolean>? = null
    private fun scannedAddCode(text: String, p: PairingParams, pasted: Boolean) {
        val err = { s: String -> ui.update { it.copy(error = s) } }
        if (!isMember) return err("That's a new device's code. Scan it with a device that's already in your account.")
        if (p.mode != Mode.OFFER) return err("That isn't a code $appName understands.")
        val inv = KeykinDeviceProfile.inviteOf(text) ?: return err("That isn't a code $appName understands.")
        if (ui.value.member?.group?.members?.any { it.pk == inv.key } == true) return err("That device is already in your account.")
        pendingInvite = null
        pendingAdd = Triple(p, inv, pasted)
        ui.update { it.copy(error = null, adding = AddingDevice(inv.key, inv.name.take(40))) }
    }
    /** Add, on that question: the digits first when the code was not read by camera, then the fingerprint, then what the new device gets. */
    private fun addByCode() {
        val (p, inv, pasted) = pendingAdd ?: return
        pendingAdd = null
        val camera = !pasted
        val busy = "Adding ${inv.name}…"
        ui.update { it.copy(adding = null, working = busy, error = null) }
        work.execute {
            val t = Transfer.join(addDeps(if (camera) CodeCheck.NONE else CodeCheck.COMPARE), p, camera)
            fun until(ms: Long, pred: (TransferView<KeykinGift>) -> Boolean): TransferView<KeykinGift> {
                val end = System.currentTimeMillis() + ms
                while (true) { val v = t.view(); if (pred(v)) return v; if (System.currentTimeMillis() > end) throw KeykinException("device_silent"); Thread.sleep(80) }
            }
            var gift: KeykinGift? = null
            try {
                val v = until(30_000) { it.session.phase == Phase.RELEASE || it.stage == TransferView.Stage.ENDED }
                if (v.stage == TransferView.Stage.ENDED) throw KeykinException("device_silent")
                when (v.session.check) {
                    CodeCheck.NONE -> {}
                    CodeCheck.COMPARE -> {
                        val f = CompletableFuture<Boolean>(); addDigitsAnswer = f
                        ui.update { it.copy(working = null, addDigits = AddDigits(inv.name, v.session.compare ?: throw KeykinException("device_silent"))) }
                        val same = try { f.get(120, TimeUnit.SECONDS) } catch (_: Exception) { false }
                        ui.update { it.copy(addDigits = null, working = busy) }
                        if (!same) { t.rejectMatch(); throw KeykinException("digits_differ") }
                    }
                    else -> throw KeykinException("bad_qr")
                }
                // Only now, with the person's yes and (if asked) the same digits: the fingerprint and the add.
                val h = held
                gift = if (h != null) synchronized(boxLock) {
                    Device.add(me(), h, Invite(inv.key, inv.name, inv.chip), fp("Add ${inv.name} to your account"), send(h))
                    val join = KeykinGift.Join(h.addr, h.boxKey, h.npub, loginOrigin())
                    try { KeykinDeviceProfile.encode(join); join } catch (_: Exception) { KeykinGift.Join(h.addr, h.boxKey, h.npub) }
                } else {
                    // No box: the whole key. This phone keeps its own; the prompt is the plain kind, nothing a box could check.
                    if (me().chip != null) Chip.sign(context, slot, "Add ${inv.name}", env.random(32))
                    KeykinGift.Whole(localKey() ?: throw KeykinException("no_key"))
                }
                if (v.session.check == CodeCheck.NONE) t.release(gift) else t.confirmMatch(gift)
                val end = until(60_000) { it.stage == TransferView.Stage.ENDED }
                if (end.session.outcome != Outcome.DELIVERED && end.session.outcome != Outcome.SENT_UNCONFIRMED) throw KeykinException("device_silent")
                note("Added ${inv.name} to your account", "approved")
            } catch (e: Exception) {
                blockedHere(e)
                if ((e as? KeykinException)?.code != "cancelled") ui.update { it.copy(addDigits = null, error = when ((e as? KeykinException)?.code) {
                    "device_silent" -> "${inv.name} didn't answer. Press Sign in there again and scan the new code."
                    "digits_differ" -> "The digits were different. Nothing was added."
                    else -> why(e)
                }) }
            } finally {
                (gift as? KeykinGift.Whole)?.nsec?.fill(0)
                addDigitsAnswer = null
                ui.update { it.copy(working = null) }
                t.dispose()
                refresh()
            }
        }
    }
    /** The digits on this phone were compared with the new device's: the same, or not. */
    fun addDigits(same: Boolean) { addDigitsAnswer?.complete(same) }

    // --- "Use my name": no device at hand, the account page approves (Keykin SPEC 7 and 11.6) -------------
    //
    // As Marble on the Mac does it (OAuth for native apps, RFC 8252 with PKCE), with this app's App Link as the way
    // back: Marble Web finds the account's sign-in page, Add there, a device of the account adds this phone, and the
    // box holds its piece until this phone shows the approval code with its verifier.

    fun signInByName() {
        if (isMember) return
        fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        val verifier = b64(env.random(32)); val state = b64(env.random(16))
        val challenge = b64(java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        prefs.edit().putString("named-signin", JSONObject().put("verifier", verifier).put("state", state).put("at", Clock.now()).toString()).apply()
        val web = (if (debuggable) context.getSharedPreferences("keykin", 0).getString("marble-web", null) else null) ?: MARBLE_WEB
        fun enc(x: String) = java.net.URLEncoder.encode(x, "UTF-8").replace("+", "%20")
        val url = "$web/#challenge=$challenge&return=${enc(NAMED_RETURN)}&state=$state&add=${enc(Texts.invite(me()))}"
        if (debuggable) android.util.Log.i("Keykin", "named sign-in: $url")
        ui.update { it.copy(error = null, signIn = (it.signIn ?: SignInCode()).copy(open = url)) }
    }
    fun openedLink() = ui.update { it.copy(signIn = it.signIn?.copy(open = null)) }
    /** Debug builds: where "Use my name" opens, instead of marble.syb.lol (a test's own login page). */
    fun testMarbleWeb(url: String) { if (debuggable) context.getSharedPreferences("keykin", 0).edit().putString("marble-web", url.trimEnd('/')).apply() }
    /** Debug builds: the relays this phone's one-code sign-ins use (a test's own relay). */
    fun testQrstRelays(urls: String) { if (debuggable) { PairingUri.allowLoopback = true; qrstStore.setConfigured(urls.split(',').map { it.trim() }.filter { it.isNotEmpty() }) } }
    private fun namedBack(text: String) {
        val err = { s: String -> ui.update { it.copy(error = s) } }
        val raw = text.substringAfter('#', "").ifEmpty { text.substringAfter('?', "") }
        val q = raw.split('&').mapNotNull { kv -> kv.indexOf('=').takeIf { it > 0 }?.let { i -> kv.substring(0, i) to (try { java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8") } catch (_: Exception) { "" }) } }.toMap()
        val o = prefs.getString("named-signin", null)?.let { try { JSONObject(it) } catch (_: Exception) { null } }
        if (isMember) return err("This phone is already in an account.")
        if (o == null || q["state"] != o.optString("state") || Clock.now() - o.optLong("at") > 1800) return err("That sign-in isn't one this phone started. Press Sign in and try again.")
        val code = q["code"]?.takeIf { it.isNotEmpty() } ?: return err("That sign-in came back without its code. Try again.")
        val j = try { Texts.readJoin(q["join"] ?: "") } catch (e: Exception) { return err(why(e)) }
        prefs.edit().remove("named-signin").apply()
        work.execute { joinWith(j, code, o.getString("verifier")) }
    }

    // --- Asking a box for an account (Keykin SPEC 11.4) -------------------------------------------
    //
    // For someone with no setup code: ask, and the box's admin approves. The answer carries the box's
    // member key, so it is only taken over https: whoever answers that address is trusted as the box.

    private var askPoll: java.util.concurrent.ScheduledFuture<*>? = null
    fun askAccount(addr: String, note: String) {
        val box = addr.trim().trimEnd('/').let { if (it.contains("://")) it else "https://$it" }
        if (!box.startsWith("https://") && !(debuggable && box.startsWith("http://"))) return ui.update { it.copy(asking = Asking(box, note, 0, "A box's address starts with https://.")) }
        ui.update { it.copy(asking = Asking(box, note, 1), error = null) }
        work.execute {
            try {
                val id = Device.askBox(me(), "make", note.take(200), Device.http(box))
                prefs.edit().putString("ask", JSONObject().put("box", box).put("note", note).put("request", id).toString()).apply()
                ui.update { it.copy(asking = Asking(box, note, 2)) }
                watchAsk()
            } catch (e: Exception) { ui.update { it.copy(asking = Asking(box, note, 0, if ((e as? KeykinException)?.code == "no_box") "Couldn't reach a box at $box." else why(e))) } }
        }
    }
    private fun watchAsk() {
        askPoll?.cancel(false)
        askPoll = timer.scheduleWithFixedDelay({
            val o = prefs.getString("ask", null)?.let(::JSONObject) ?: run { askPoll?.cancel(false); return@scheduleWithFixedDelay }
            val box = o.getString("box"); val note = o.optString("note"); val id = o.getString("request")
            try {
                val (state, key) = Device.askedWithKey(me(), id, Device.http(box))
                when (state) {
                    "approved" -> {
                        askPoll?.cancel(false); prefs.edit().remove("ask").apply()
                        ui.update { it.copy(asking = Asking(box, note, 3)) }
                        pendingQr = Qr(box, key, id); pendingJoin = null
                        ui.update { it.copy(offer = Offer(box, true, bringing = bringing != null)) }
                        accept()
                        ui.update { it.copy(asking = null) }
                    }
                    "refused", "gone" -> {
                        askPoll?.cancel(false); prefs.edit().remove("ask").apply()
                        ui.update { it.copy(asking = Asking(box, note, 0, if (state == "refused") "The box's owner said no." else "That request is gone. Ask again.")) }
                    }
                    else -> ui.update { it.copy(asking = it.asking ?: Asking(box, note, 2)) }
                }
            } catch (_: Exception) { }     // the box out of reach for a moment: ask again next time
        }, 0, 5, TimeUnit.SECONDS)
    }
    fun cancelAsk() {
        askPoll?.cancel(false)
        val o = prefs.getString("ask", null)?.let(::JSONObject)
        prefs.edit().remove("ask").apply()
        ui.update { it.copy(asking = null) }
        if (o != null) work.execute { try { Device.askCancel(me(), o.getString("request"), Device.http(o.getString("box"))) } catch (_: Exception) { } }
    }
    fun startAsk() = ui.update { it.copy(asking = Asking("https://account.syb.lol", "", 0)) }
    fun closeAsk() { if (prefs.getString("ask", null) == null) ui.update { it.copy(asking = null) } }

    /** "Create your account": it is made with a box, so the next thing is the box's code. */
    fun createAccount() = ui.update { it.copy(error = "Open your Keykin box's page and scan the code it shows (or copy it and tap Paste a code). Your account is made by this phone and the box together.") }

    /** "Sign in with another device": show this phone's invite for a device in the account to scan. */
    fun startJoin() {
        if (isMember) return
        ui.update { it.copy(error = null, joinCode = Texts.invite(me())) }
    }
    fun cancelJoin() = ui.update { it.copy(joinCode = null) }

    /**
     * Yes to making the account, or to joining it. Making or bringing in an account carries its username and
     * password ("username\npassword"), checked here first and sent as the last step of setup (Keykin SPEC 11.3).
     */
    fun accept(login: String? = null) {
        val o = ui.value.offer ?: return
        AccountPassword.setupProblem(o.create, login)?.let { p -> return ui.update { it.copy(error = p) } }
        val pw = if (o.create) AccountPassword.unpack(login) else null
        val qr = pendingQr; val j = pendingJoin
        val key = if (o.create) (bringing ?: if (o.bringing) localKey() else null) else null
        ui.update { it.copy(offer = null, joining = if (key != null) "Bringing your account to your box…" else if (o.create) "Making your account with your box…" else "Collecting this phone's piece from your box…") }
        work.execute {
            try {
                val h = when {
                    key != null -> Device.importKey(me(), qr ?: error("no code"), key.toHex())
                    o.create -> Device.create(me(), qr ?: error("no code"))
                    else -> Device.join(me(), j ?: error("no code"))
                }
                keep(h)
                // The box's code (or the device's join text) may say where its login page is (SPEC 11.1).
                joinedLoginPage(h.npub, LoginPointer.fromCode(qr?.login ?: j?.login, allowHttp = debuggable))
                // Kept first, forgotten never (unless you say so): the whole key, sealed, as this account's backup.
                if (key != null) { secrets.save("nsec", key.toHex()); key.fill(0); bringing = null }
                ui.update { it.copy(joining = null, error = null, bringing = false, keptKey = key != null, member = membership(h, emptyList())) }
                if (pw != null) setupPassword(h, pw.first, pw.second)
                note(if (key != null) "Brought your account to your box. The whole key is kept on this phone as its backup" else if (o.create) "Made your account with your box" else "Joined your account on this phone", "approved")
                refresh(); start()
                Cosign.host.joined(context)
                pointerCheck(h, afterJoin = true)
            } catch (e: Exception) {
                ui.update { it.copy(joining = null, error = when ((e as? KeykinException)?.code) {
                    "no_box" -> "Couldn't reach the box at ${o.box}. Is this phone on the same network as it?"
                    "already_here" -> "That box already holds this account. Sign in with another device instead."
                    "bad_key" -> "That key can't be used. Nothing was kept."
                    else -> why(e)
                }) }
            } finally { pendingQr = null; pendingJoin = null }
        }
    }
    /** The last step of making or bringing in an account. If it fails the account is still made, and the prompt stays up. */
    private fun setupPassword(h: Held, username: String, password: String) {
        try {
            synchronized(boxLock) { Device.passwordSet(me(), h, username, password, fp("Set your account page's password"), send(h)) }
            prefs.edit().putString("username", username).apply()
            ui.update { it.copy(username = username, hasPassword = true) }
            note("Set a username and password for your account page", "approved")
        } catch (e: Exception) {
            ui.update { it.copy(hasPassword = false, error = "Your account is made, but its password was not saved: ${why(e)} Set it under Devices and backup, Your account page.") }
        }
    }
    fun decline() { pendingQr = null; pendingJoin = null; ui.update { it.copy(offer = null, joining = null) } }

    fun clearError() = ui.update { it.copy(error = null) }
    fun showError(text: String) = ui.update { it.copy(error = text) }

    /** Remove this phone from the account: the box is told to block it, then everything here is wiped. */
    fun leave() {
        val h = held; val mine = meNow
        work.execute {
            if (h != null && mine != null) try { Device.block(mine, h, mine.key, send(h)) } catch (_: Exception) { }
            // The box's login page joins the ones this phone used before, so joining again at a new box moves the pointer.
            accountHex()?.let { pub -> try { joinedLoginPage(pub, null) } catch (_: Exception) { } }
            stop(); secrets.clear(); lists.clear(); apps.edit().clear().apply(); appTimes.edit().clear().apply(); prefs.edit().clear().apply(); history.delete(); kept.delete()
            Chip.forget(context, slot); held = null; meNow = null
            ui.value = Ui()
            onLeft?.invoke(this)
        }
    }

    // --- Account changes: each needs the fingerprint, and the box checks it -------------------------

    /** Runs an account change off the main thread, saying what is going on and what went wrong. */
    private fun change(what: String, f: (Me, Held) -> Unit) {
        val h = held ?: return
        ui.update { it.copy(working = what, error = null) }
        work.execute {
            try { synchronized(boxLock) { f(me(), h) } }
            catch (e: Exception) { blockedHere(e); ui.update { it.copy(error = why(e)) } }
            finally { ui.update { it.copy(working = null) }; refresh() }
        }
    }

    /** Yes to adding the device whose invite was scanned. Then it needs the join text, shown next. */
    fun confirmAddDevice() {
        if (pendingAdd != null) return addByCode()
        val inv = pendingInvite ?: return
        ui.update { it.copy(adding = null) }
        change("Adding ${inv.name}…") { me, h ->
            Device.add(me, h, inv, fp("Add ${inv.name} to your account"), send(h))
            pendingInvite = null
            ui.update { it.copy(joinText = Texts.join(h, loginOrigin())) }
            note("Added ${inv.name} to your account", "approved")
        }
    }
    fun cancelAddDevice() { pendingInvite = null; pendingAdd = null; ui.update { it.copy(adding = null) } }
    fun closeJoinText() = ui.update { it.copy(joinText = null) }
    fun lockMissing() = ui.update { it.copy(adding = null, error = "Set up a fingerprint on this phone first: changing your account needs it.") }

    fun askReportLost(d: Member) = ui.update { it.copy(reporting = d) }
    fun cancelReportLost() = ui.update { it.copy(reporting = null) }
    /** Block a device (one press, no fingerprint), then cycle the keys so its piece no longer works with the box (fingerprint). A whole key it kept still signs. */
    fun confirmReportLost() {
        val d = ui.value.reporting ?: return
        val pk = d.pk ?: return
        ui.update { it.copy(reporting = null) }
        change("Blocking ${d.name}…") { me, h ->
            Device.block(me, h, pk, send(h))
            sharedXs.forgetAll()
            note("Blocked ${d.name}", "denied")
            ui.update { it.copy(needsCycle = true, working = "Cycling your keys…") }
            Device.cycle(me, h, fp("Cycle your keys"), send(h))
            note("Cycled your keys: ${d.name}'s piece no longer works with your box", "approved")
        }
    }
    /** Cycle the keys by itself: after a block whose cycle was cancelled, or one made from another device. */
    fun cycle() = change("Cycling your keys…") { me, h ->
        Device.cycle(me, h, fp("Cycle your keys"), send(h))
        note("Cycled your keys", "approved")
    }
    fun unblock(pk: String) {
        val d = ui.value.member?.group?.members?.firstOrNull { it.pk == pk } ?: return
        change("Unblocking ${d.name}…") { me, h ->
            Device.unblock(me, h, pk, fp("Unblock ${d.name}"), send(h))
            note("Unblocked ${d.name}", "approved")
        }
    }

    /**
     * Show the whole key (nsec), after a fingerprint. When this phone keeps it (tier 1, or brought in and not forgotten),
     * it is shown from here and the box isn't asked; otherwise it is formed with the box's piece, the only time it exists.
     */
    fun showWholeKey() {
        if (held == null || secrets.load("nsec") != null) {
            val k0 = localKey() ?: return
            k0.fill(0)
            ui.update { it.copy(takeOut = TakeOut(TakeOut.Stage.WAITING, "Waiting for your fingerprint…"), error = null) }
            return work.execute {
                try {
                    // The key is already here; the prompt is the plain kind: nothing a box could check.
                    if (me().chip != null) Chip.sign(context, slot, "Show your secret key", env.random(32))
                    val k = localKey() ?: return@execute
                    try { ui.update { it.copy(takeOut = TakeOut(TakeOut.Stage.SHOWING, nsec = Nip19.nsec(k), npub = Nip19.npub(cc.aaro.qrst.core.publicKeyHex(k)))) } } finally { k.fill(0) }
                } catch (e: Exception) { ui.update { it.copy(takeOut = if ((e as? KeykinException)?.code == "cancelled") null else TakeOut(TakeOut.Stage.FAILED, why(e))) } }
            }
        }
        val h = held ?: return
        ui.update { it.copy(takeOut = TakeOut(TakeOut.Stage.WAITING, "Waiting for your fingerprint…"), error = null) }
        work.execute {
            try {
                val hexKey = synchronized(boxLock) { Device.formNsec(me(), h, fp("Show your secret key"), send(h)) }
                note("Formed your whole key on this phone", "approved")
                ui.update { it.copy(takeOut = TakeOut(TakeOut.Stage.SHOWING, nsec = Nip19.nsec(hexKey.hexToBytes()), npub = Nip19.npub(h.npub))) }
            } catch (e: Exception) {
                blockedHere(e)
                ui.update { it.copy(takeOut = if ((e as? KeykinException)?.code == "cancelled") null else TakeOut(TakeOut.Stage.FAILED, why(e))) }
            }
        }
    }
    fun closeTakeOut() = ui.update { it.copy(takeOut = null) }

    // --- Signing in to sites (NIP-46): a scanned code, nostrconnect://, bunker:// ------------------
    //
    // This phone is the remote signer. A site that is let in gets a key of its own on the list here,
    // and is answered with no prompt, except for anything destructive, which waits for you. Every
    // signature still needs the box, so blocking this phone stops every site it serves.

    private val debuggable get() = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val sites: SiteSigner by lazy {
        val st = secrets.load("signer")?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: SiteSigner.fresh().also { secrets.save("signer", it.toString()) }
        SiteSigner({ accountHex() }, ::siteAct, st, { secrets.save("signer", it.toString()); showSites(); grantsChanged() }, { if (debuggable) android.util.Log.i("Keykin", it) }, ::childKnown,
            { secrets.save("signer", it.toString()) })
    }
    private val qrstStore = Store(object : KeyValue {
        private val prefs = context.getSharedPreferences("qrst", Context.MODE_PRIVATE)
        override fun get(key: String): String? = prefs.getString(key, null)
        override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
    })
    private var transfer: Transfer<SignerTicket>? = null
    private var connecting: PairingParams? = null
    private var connectPasted = false
    private var digitsAnswer: CompletableFuture<Boolean>? = null
    /** A nostrconnect:// code waiting for a yes. */
    private var nostrConnect: NostrConnectCode? = null
    /** The sign-in is finishing while you're back in the app that asked. */
    @Volatile var connectInBackground = false

    /** Where sites reach this phone when they name no relay of their own (a bunker link). */
    private fun signerRelays(): List<String> = context.getSharedPreferences("keykin", 0).getString("signer-relays", null)?.split(',')?.filter { it.isNotBlank() } ?: DEFAULT_RELAYS
    /** A debug build's tests name a relay of their own (one on this machine), for bunker links and for what this phone publishes. */
    fun testRelays(urls: String) { if (debuggable) context.getSharedPreferences("keykin", 0).edit().putString("signer-relays", urls).apply() }
    /** Debug builds: the login-page pointer step again, as after joining a box. */
    fun pointerNow() { if (debuggable) held?.let { pointerCheck(it) } }

    private fun showSites() {
        val fromSites = try { sites.sites().map { Site(it.key, it.label, it.added, it.used, null, it.via, own = it.place != null, scoped = true, lists = it.lists, dms = it.dms) } } catch (_: Exception) { emptyList() }
        val fromApps = apps.all.keys.mapNotNull { appGrant(it) }.filter { it.pkg != context.packageName }.map { Site(it.pk, it.label, appTimes.getLong(it.pkg + ":added", 0), appTimes.getLong(it.pkg + ":used", 0), null, "App on this phone") }
        ui.update { u -> u.copy(sites = fromSites + fromApps, member = u.member?.let { m -> m.copy(group = m.group.copy(relays = try { sites.sites().flatMap { it.relays }.distinct() } catch (_: Exception) { emptyList() })) }) }
    }

    /**
     * Yes to a site's sign-in. [pick] answers the choice for a site new to this account: "new" signs it in
     * with an account of its own, anything else (or nothing: the web pane, older callers) with the main account.
     */
    /** The two switches from the sign-in card ("lists", "dms"), for the sign-in [confirmConnect] makes next. */
    @Volatile private var connectScopes = false to false
    fun setConnectScopes(lists: Boolean, dms: Boolean) { connectScopes = lists to dms }

    /** A signed-in site's switches, from its sheet. Turning DMs off forgets what it could read them with. */
    fun setSiteScopes(pk: String, lists: Boolean, dms: Boolean) {
        val was = sites.sites().firstOrNull { it.key == pk } ?: return
        SiteSwitches.set(sites, was, lists, dms, sharedXs::forget)
        showSites()
        note("${was.label}: private lists ${if (lists) "on" else "off"}, DMs ${if (dms) "on" else "off"}", "approved")
    }

    fun confirmConnect(pick: String? = null) {
        if (pendingLogin != null) return confirmLogin()
        val place = placeFor(choice, pick); choice = SiteChoice.Decision.Main
        val (lists, dms) = connectScopes; connectScopes = false to false
        if (nostrConnect != null) return confirmNostrConnect(place, lists, dms)
        val params = connecting ?: return
        val origin = params.origin ?: "a site"
        useCode(params.token)
        ui.update { it.copy(connect = Connect(origin, Connect.Stage.WORKING, "Sending to $origin…")) }
        val camera = !connectPasted
        work.execute {
            val deps = TransferDeps(SignerTicketProfile, qrstStore, env, "https://qrst.aaro.cc/", if (camera) CodeCheck.NONE else CodeCheck.COMPARE)
            val t = Transfer.join(deps, params, camera)
            transfer = t
            fun until(ms: Long, pred: (TransferView<SignerTicket>) -> Boolean): TransferView<SignerTicket> {
                val end = System.currentTimeMillis() + ms
                while (true) { val v = t.view(); if (pred(v)) return v; if (transfer !== t) throw KeykinException("cancelled"); if (System.currentTimeMillis() > end) throw KeykinException("site_silent"); Thread.sleep(80) }
            }
            try {
                val v = until(30_000) { it.session.phase == Phase.RELEASE || it.stage == TransferView.Stage.ENDED }
                if (v.stage == TransferView.Stage.ENDED) return@execute finishConnect(origin, v.session.outcome)
                // The ticket is made only now, at the moment it is released.
                // A site's own account is made (or found) first: with a box this asks it, once per place.
                place?.let { childFor(it) }
                fun ticket() = sites.mint(params.origin, params.relays.ifEmpty { signerRelays() }, place = place, lists = lists, dms = dms).let { j ->
                    SignerTicket(j.getString("pubkey"), j.getString("signer"), params.relays.ifEmpty { signerRelays() }, j.getString("t"), j.getLong("expires"))
                }
                when (v.session.check) {
                    CodeCheck.NONE -> t.release(ticket())
                    CodeCheck.COMPARE -> {
                        val f = CompletableFuture<Boolean>(); digitsAnswer = f
                        ui.update { it.copy(connect = Connect(origin, Connect.Stage.COMPARE, digits = v.session.compare ?: throw KeykinException("site_silent"))) }
                        val same = try { f.get(120, TimeUnit.SECONDS) } catch (_: Exception) { false }
                        if (!same) { t.rejectMatch(); throw KeykinException("digits_differ") }
                        ui.update { it.copy(connect = Connect(origin, Connect.Stage.WORKING, "Sending to $origin…")) }
                        t.confirmMatch(ticket())
                    }
                    else -> throw KeykinException("site_wants_typing")
                }
                finishConnect(origin, until(60_000) { it.stage == TransferView.Stage.ENDED }.session.outcome, place != null)
            } catch (e: Exception) {
                if ((e as? KeykinException)?.code != "cancelled") failConnect(origin, if ((e as? KeykinException)?.code == "site_silent") "$origin didn't answer. Ask it for a new code." else why(e))
            } finally { if (transfer === t) transfer = null; t.dispose() }
        }
    }
    // --- Which account a site signs in with (SiteChoice): a new one of its own by default, or the main one ---

    /** What the sign-in being asked about gets, worked out when its code was read. */
    @Volatile private var choice: SiteChoice.Decision = SiteChoice.Decision.Main
    private fun siteChoice(origin: String?, accountPage: Boolean) = SiteChoice.decide(origin, try { sites.sites() } catch (_: Exception) { emptyList() }, accountPage, movedSites())
    private fun confirmCard(origin: String, d: SiteChoice.Decision) = Connect(origin, Connect.Stage.CONFIRM, ask = d is SiteChoice.Decision.Ask, own = d is SiteChoice.Decision.Own, moved = (d as? SiteChoice.Decision.Own)?.moved == true, accountPage = d == SiteChoice.Decision.AccountPage)
    private fun placeFor(d: SiteChoice.Decision, pick: String?): String? = when (d) {
        is SiteChoice.Decision.Ask -> if (pick == "new") d.place else null
        is SiteChoice.Decision.Own -> d.place
        SiteChoice.Decision.Main, SiteChoice.Decision.AccountPage -> null
    }

    /** The five digits were compared with the site's: the same, or not. */
    fun digits(same: Boolean) { digitsAnswer?.complete(same) }

    private fun failConnect(origin: String, message: String) {
        if (connectInBackground) listener?.onNotice("Not signed in", message)
        connectInBackground = false; connecting = null
        ui.update { it.copy(connect = Connect(origin, Connect.Stage.FAILED, message)) }
    }
    private fun finishConnect(origin: String, outcome: Outcome?, own: Boolean = false) {
        when (outcome) {
            Outcome.DELIVERED, Outcome.SENT_UNCONFIRMED -> {
                note(if (own) "Connected $origin with a new account" else "Connected $origin", "approved")
                connectInBackground = false; connecting = null
                ui.update { it.copy(connect = Connect(origin, Connect.Stage.DONE, if (own) "$origin has its own account now. Remove it under Apps and sites any time." else "$origin can sign as you now. Remove it under Apps and sites any time.")) }
                // A success needs no tap to dismiss, and mustn't sit over an approval that arrives next.
                timer.schedule({ ui.update { u -> if (u.connect?.stage == Connect.Stage.DONE) u.copy(connect = null) else u } }, 2500, TimeUnit.MILLISECONDS)
                Cosign.host.joined(context)
            }
            Outcome.SECOND_RESPONDER -> failConnect(origin, "Two devices answered that code, so nothing was sent. Ask the site for a new code.")
            Outcome.PEER_ABORTED, Outcome.DECLINED -> failConnect(origin, "$origin cancelled.")
            Outcome.EXPIRED -> failConnect(origin, "That code expired. Ask the site for a new one.")
            else -> failConnect(origin, "Couldn't connect $origin (${outcome?.wire ?: "unknown"}).")
        }
    }

    /** Sign-in codes already used here (their token, or a nostrconnect site's key): a code is good once. */
    private val usedCodes = context.getSharedPreferences("used-codes", Context.MODE_PRIVATE)
    private fun usedCode(id: String) = usedCodes.contains(id)
    private fun useCode(id: String) {
        val all = usedCodes.all
        val e = usedCodes.edit().putLong(id, System.currentTimeMillis())
        if (all.size > 200) all.entries.sortedBy { it.value as? Long ?: 0 }.take(all.size - 200).forEach { e.remove(it.key) }
        e.apply()
    }

    fun closeConnect() {
        choice = SiteChoice.Decision.Main
        digitsAnswer?.complete(false)
        transfer?.let { transfer = null; try { it.cancel() } catch (_: Exception) { } }
        connecting = null; nostrConnect = null; pendingLogin = null
        ui.update { it.copy(connect = null, loginAsk = null) }
    }

    /**
     * A nostrconnect:// code, read: the site's key, its relays and secret, its `device=` label (Keykin SPEC 11.5), what
     * the site says it is (its web address if it gave one, else its name), its `url`, and whether it asks to decrypt.
     */
    private class NostrConnectCode(val client: String, val relays: List<String>, val secret: String, val device: String?, val site: String, val url: String?, val wantsLists: Boolean)
    /** [text] read, or the plain words for what's wrong with it. */
    private fun readNostrConnect(text: String): Pair<NostrConnectCode?, String?> {
        if (!isMember) return null to "Set up your account on this phone first."
        val uri = Uri.parse(text.replaceFirst(Regex("^nostrconnect:(?!//)"), "nostrconnect://"))
        val client = uri.host?.lowercase()
        val relayList = uri.getQueryParameters("relay").filter { it.startsWith("wss://") || (debuggable && it.startsWith("ws://")) }
        val secret = uri.getQueryParameter("secret")
        if (!isHex32(client) || relayList.isEmpty() || secret.isNullOrBlank()) return null to "That nostrconnect code is incomplete. Ask the site for a new one."
        if (usedCode(client!!)) return null to "You've already used that code. Ask the site for a new one."
        val url = uri.getQueryParameter("url")
        val site = url?.let { Uri.parse(it).let { u -> u.host?.let { h -> if (u.port > 0) "$h:${u.port}" else h } } }
            ?: uri.getQueryParameter("name")?.take(40)?.trim()?.ifBlank { null } ?: "This app"
        // "Read your private lists" starts on when the site asks for decrypting (NIP-46 perms); DMs never do.
        return NostrConnectCode(client, relayList, secret, uri.getQueryParameter("device"), site, url, SiteScopes.asksLists(uri.getQueryParameter("perms"))) to null
    }
    /** [accountPage]: the code that carried this link was marked as a Keykin account page's. */
    private fun scannedNostrConnect(text: String, accountPage: Boolean = false) {
        val (nc, wrong) = readNostrConnect(text)
        if (nc == null) return ui.update { it.copy(error = wrong) }
        nostrConnect = nc; connecting = null; pendingLogin = null
        choice = siteChoice(nc.url, accountPage || SiteChoice.marked(text))
        ui.update { it.copy(error = null, connect = confirmCard(nc.site, choice).copy(wantsLists = nc.wantsLists)) }
    }
    private fun confirmNostrConnect(place: String? = null, lists: Boolean = false, dms: Boolean = false) {
        val nc = nostrConnect ?: return
        nostrConnect = null
        acceptNostrConnect(nc, ui.value.connect?.origin ?: "a site", place, lists, dms, if (connectPasted) "paste" else "scan")
    }
    private fun acceptNostrConnect(nc: NostrConnectCode, origin: String, place: String?, lists: Boolean, dms: Boolean, how: String) {
        useCode(nc.client)
        ui.update { it.copy(error = null, connect = Connect(origin, Connect.Stage.WORKING, "Telling $origin…")) }
        work.execute {
            try { place?.let { childFor(it) }; sites.acceptNostrConnect(nc.client, nc.relays, nc.secret, origin, place, lists, dms, how, nc.device); finishConnect(origin, Outcome.DELIVERED, place != null); held?.let { pointerCheck(it) } }
            catch (e: Exception) { failConnect(origin, why(e)) }
        }
    }

    /**
     * A site signing in from the in-app browser, which already asked you (its own sheet): the nostrconnect [code] its
     * page showed, with the WebView's verified origin as the code's `url`. Straight to the sign-in, with no card of its
     * own to answer. [pick] "new": a site new to this account gets an account of its own; otherwise the main account
     * (SiteChoice). [lists], [dms]: the two switches the browser's sheet had.
     */
    fun connectSite(code: String, pick: String?, lists: Boolean, dms: Boolean) {
        val (nc, wrong) = readNostrConnect(code.trim())
        if (nc == null) return ui.update { it.copy(error = wrong) }
        acceptNostrConnect(nc, nc.site, placeFor(siteChoice(nc.url, SiteChoice.marked(code)), pick), lists, dms, "scan")
    }

    /** Log a browser in to the box's page, from the code that page shows. Fingerprint. */
    private fun confirmLogin() {
        val text = pendingLogin ?: return
        val h = held ?: return
        ui.update { it.copy(loginAsk = null, connect = Connect("your box's page", Connect.Stage.WORKING, "Waiting for your fingerprint…")) }
        work.execute {
            try {
                synchronized(boxLock) { Device.approveLogin(me(), h, text, fp("Log in to your box's page"), send(h)) }
                pendingLogin = null
                note("Logged a browser in to your box's page", "approved")
                ui.update { it.copy(connect = Connect("your box's page", Connect.Stage.DONE, "That browser is logged in.")) }
            } catch (e: Exception) { pendingLogin = null; blockedHere(e); ui.update { it.copy(connect = Connect("your box's page", Connect.Stage.FAILED, why(e))) } }
        }
    }

    /**
     * A bunker:// link to paste into a site. Shown by the signer process (the app only learns that there is one).
     * [name] is what the person said the site is, if anything; [lists] and [dms] its two switches.
     */
    fun makeBunker(name: String? = null, lists: Boolean = false, dms: Boolean = false) {
        if (!isMember) return
        work.execute {
            try {
                val link = sites.bunker(signerRelays(), SiteSigner.siteName(name), lists, dms)
                if (debuggable) android.util.Log.i("Keykin", "bunker link $link")     // for tests on an emulator; never in a release build
                ui.update { it.copy(bunker = link, error = null) }
            } catch (e: Exception) { ui.update { it.copy(error = why(e)) } }
        }
    }
    fun closeBunker() = ui.update { it.copy(bunker = null) }

    fun removeSite(site: Site) {
        val app = appByPk(site.pk)
        val grant = app?.let(::grantOf) ?: sites.sites().firstOrNull { it.key == site.pk }?.grant
        if (app != null) { apps.edit().remove(app.pkg).apply(); Nip55Guard.forget(context, app.pkg) } else sites.signOut(site.pk)
        // Revoked at the box too, so it sticks whichever device let it in. An older box has no such list.
        held?.let { h -> if (grant != null) { rememberRevoked(listOf(grant)); work.execute { try { Device.revoke(me(), h, grant, send(h)) } catch (_: Exception) { }; grantsChanged() } } }
        // Access has ended: what it could read with goes now, not when the screen does.
        sharedXs.forgetAll()
        showSites()
        note("Removed ${site.origin}", "denied")
    }

    private val refusedNoted = ConcurrentHashMap<String, Long>()

    /** One request from a site that is signed in. Anything destructive waits for you here first. */
    private fun siteAct(site: SiteSigner.Site, method: String, params: List<String>): String {
        val by = site.label
        // A site with an account of its own signs and reads as that account only.
        val own = site.place?.let { childFor(it) }
        // Its switches (SiteScopes): DMs and private lists only when they're on; refused outright, never asked.
        val me = own?.npub ?: accountHex() ?: error("$appName isn't set up yet")
        val kind = if (method == "sign_event") try { ((Json.parse(params[0]) as? Map<*, *>)?.get("kind") as? Long)?.toInt() } catch (_: Exception) { null } else null
        fun refuse(lacking: String): Nothing {
            // Said once an hour per site and switch: a page retrying its decrypts mustn't push everything else out of the log.
            val at = refusedNoted["${site.key}:$lacking"]
            if (at == null || env.now() - at > 3600) { refusedNoted["${site.key}:$lacking"] = env.now(); note("Refused ${if (lacking == "dms") "a DM" else "a private list"} for $by: off for this site", "denied") }
            throw KeykinException(SiteScopes.refusal(lacking))
        }
        SiteScopes.lacks(method, params, me, site.lists, site.dms, kind)?.let { lacking ->
            // Your own vaults' keys are sealed to you with a one-time key, so they arrive as someone else's: with private
            // lists on they're opened, and answered only if they are that (never a DM's text).
            if (SiteScopes.mayOpenAsVault(lacking, method, site.lists)) {
                val plain = nip44With(params[0], params[1], false, site.grant, own)
                if (SiteScopes.vaultData(plain, me)) return plain
            }
            refuse(lacking)
        }
        return when (method) {
            "sign_event" -> {
                // A change to your relay list or DM relays by a site on the main account: the question offers to give it its own account.
                val switch = if (own == null && kind in Policy.REVIEWED && SiteChoice.origin(site.origin) != null) { { switchSite(site) } } else null
                signChecked(labelled(appEvent(params[0], own?.npub), site.grant, own), by, approved = false, mayAsk = true, grant = site.grant, asChild = own, onSwitch = switch).toJson()
            }
            "nip44_encrypt" -> nip44With(params[0], params[1], true, site.grant, own)
            "nip44_decrypt" -> nip44With(params[0], params[1], false, site.grant, own)
            "nip04_encrypt" -> nip04With(params[0], params[1], true, site.grant, own)
            "nip04_decrypt" -> nip04With(params[0], params[1], false, site.grant, own)
            else -> throw KeykinException("unsupported")
        }
    }

    /**
     * A vault device cert a site asks this phone to sign (kind 4811, type "device") names the site's grant as its
     * `keykin` label (vaults §3.4, as of adb7f42): a page can't know its grant id, and the label lets your other devices
     * find the page's root when the grant is revoked. Only on a box account, and only as the account itself.
     */
    private fun labelled(e: Event, grant: String, asChild: Child?): Event {
        if (e.kind != 4811 || held == null || asChild != null) return e
        val o = try { JSONObject(e.content) } catch (_: Exception) { return e }
        if (o.optString("type") != "device") return e
        o.put("keykin", "grant:$grant")
        return Event(e.pubkey, e.createdAt, e.kind, e.tags, cc.aaro.keykin.core.jcs(o)).withId()
    }

    // --- Signing -----------------------------------------------------------------------------------

    /** What would be destroyed, if this needs you to approve it; else null. */
    fun holdFor(ev: Event): String? = questionFor(ev)?.says
    /** The same, with how you are asked: level 2 is Yes behind the fingerprint (Keykin SPEC 11.6, The tap). */
    fun questionFor(ev: Event): BoxAsk.Question? = Policy.question(ev, lists.latest(Policy.keyOf(ev)))

    /** The event an app or a site sent, as it will be signed: under your key, with its id. */
    fun appEvent(json: String, asKey: String? = null): Event {
        val pub = asKey ?: accountHex() ?: error("$appName isn't set up yet")
        val raw = Json.parse(json) as? Map<*, *> ?: throw IllegalArgumentException("not an event")
        val tags = (raw["tags"] as? List<*>)?.map { t -> (t as List<*>).map { it.toString() } } ?: emptyList()
        return Event(pub, raw["created_at"] as? Long ?: env.now(), (raw["kind"] as Long).toInt(), tags, raw["content"] as? String ?: "").withId()
    }

    /**
     * The signature itself: this phone's piece and the box's (or a helper's when the box is off). [fingerprint]: the
     * words of the fingerprint prompt, for something never done by accident (level 2). With a box the chip key signs the
     * request and the box checks it, as for an account change. With no box it is the phone's own prompt, the plain kind
     * (Keykin SPEC §4, fallback), as before showing the whole key; a phone with no fingerprint set up has none to show.
     */
    /**
     * The private part of a kept list rewritten with entries missing (Aaron, 2026-11-21: "having a way for noticing this
     * kind of stuff should be in scope"): read both versions to yourself and compare. Null when either cannot be read
     * (another way of sealing, the box out of reach): then the rest of the rules still apply.
     */
    private fun privateQuestion(ev: Event, prev: Event?): BoxAsk.Question? {
        if (prev == null || ev.kind !in Policy.ARCHIVED || !Policy.hasPrivate(prev) || !Policy.hasPrivate(ev) || prev.content == ev.content) return null
        val self = accountHex() ?: return null
        fun read(c: String): List<List<String>>? = try {
            val text = if ("?iv=" in c) nip04With(self, c, false) else nip44With(self, c, false)
            (Json.parse(text) as? List<*>)?.mapNotNull { t -> (t as? List<*>)?.map { it.toString() } }
        } catch (_: Exception) { null }
        val before = read(prev.content) ?: return null
        val after = read(ev.content) ?: return null
        return Policy.privateQuestion(ev.kind, before, after)
    }

    /**
     * Signed with the whole key on this phone: tier 1, or a box account whose box is away while the whole key is still
     * kept here ([BoxDown]). [fingerprint]: the words of the plain fingerprint prompt (level 2), when one is still to come.
     */
    private fun signWhole(ev: Event, asChild: Child?, fingerprint: String?): Event {
        if (fingerprint != null && me().chip != null) try { Chip.sign(context, slot, Asking.question(fingerprint), env.random(32), Asking.SIGNATURE) } catch (e: KeykinException) { throw IllegalStateException(why(e)) }
        val k = localKey() ?: error("$appName isn't set up yet")
        if (asChild != null) {
            // As a child: the key moved by the tweak, for this one signature, then wiped. Never kept or shown.
            val s = try { Children.localSecret(k, Children.tweakOf(asChild.t)) } finally { k.fill(0) }
            try {
                if (cc.aaro.qrst.core.publicKeyHex(s) != asChild.npub) throw KeykinException("wrong_account")
                return Event.sign(asChild.npub, ev.createdAt, ev.kind, ev.tags, ev.content, s, env)
            } finally { s.fill(0) }
        }
        try { return Event.sign(cc.aaro.qrst.core.publicKeyHex(k), ev.createdAt, ev.kind, ev.tags, ev.content, k, env) } finally { k.fill(0) }
    }

    /**
     * [f], to stand in for the box when it can't be reached ([BoxDown]): only while this phone still keeps the whole key
     * of this very account. A site or app the box revoked stays refused. Null when there is no whole key here.
     */
    private fun <T> wholeKeyOr(grant: String?, f: () -> T): (() -> T)? {
        val h = held ?: return null
        val k = localKey() ?: return null
        val pub = try { cc.aaro.qrst.core.publicKeyHex(k) } finally { k.fill(0) }
        if (pub != h.npub) return null
        return { if (grant != null && grant in revokedGrants()) throw Revoked(); f() }
    }
    @Volatile private var awaySaid = 0L
    /** The whole key stood in for the box: the box shows as away, and the log says so (once a minute at most). */
    private fun boxAway(e: Throwable) {
        ui.update { it.copy(relaysUp = 0) }
        val now = System.currentTimeMillis()
        if (now - awaySaid > 60_000) { awaySaid = now; ErrorLog.record("signer", e, "slot" to slot, "done" to "with the whole key on this phone, the box away") }
    }

    private fun signNow(ev: Event, grant: String? = null, tapped: Boolean = false, asChild: Child? = null, fingerprint: String? = null, prev: Event? = null): Event {
        val h = held ?: return signWhole(ev, asChild, fingerprint)
        // The box decides what is hard to undo and wants to hear that you said Yes (`tapped`). What this phone itself
        // signs to put something back (an undo, a repost) or at your own word is always that. Its `needs_tap`, with the
        // question in its own words, goes up to [BoxAsk], which asks you and sends this again; so does its
        // `needs_fingerprint` with words (level 2), sent again with the fingerprint. A phone with no chip key sends
        // none; the box then says `no_chip_key`, said below in plain words.
        // The prompt asks the same question as the card before it, with a line of its own for a signature.
        // With the box away and the whole key kept here, this phone signs alone; a fingerprint already given isn't asked again.
        var fingered = false
        val finger: cc.aaro.keykin.core.Fingerprint? = fingerprint?.takeIf { me().chip != null }?.let { fp(Asking.question(it), Asking.SIGNATURE) }?.let { f -> { b -> f(b).also { fingered = true } } }
        return try {
            BoxDown.orWhole({
                val j = synchronized(boxLock) { Device.sign(me(), h, ev.kind, ev.content, ev.tags, ev.createdAt, send(h), grant, tapped, asChild, finger, prev?.takeIf { asChild == null && it.sig.isNotEmpty() }?.let { JSONObject(it.toJson()) }) }
                Event.fromMap(Json.parse(j.toString())) ?: error("bad event from the box")
            }, { wholeKeyOr(grant) { signWhole(ev, asChild, fingerprint?.takeIf { !fingered }) } }, ::boxAway)
        } catch (e: KeykinException) {
            if (e.code == "needs_tap" || (e.code == "needs_fingerprint" && e.why != null)) throw e
            if (e.code == "revoked" && grant != null) { dropRevoked(setOf(grant)); throw Revoked() }
            blockedHere(e); if (e.code == "no_box") ui.update { it.copy(relaysUp = 0) }; throw IllegalStateException(why(e))
        }
    }

    /**
     * Sign for [by] (Marble itself, an app, a site), judging the event first: some things are never
     * signed, and anything destructive needs your yes. With [mayAsk] the question is put on screen and
     * waited for; without it the caller hears [NeedsApproval] and asks you itself.
     */
    private fun signChecked(ev: Event, by: String, approved: Boolean, mayAsk: Boolean, grant: String? = null, asChild: Child? = null, onSwitch: (() -> Unit)? = null): Event {
        Policy.refuse(ev)?.let { throw IllegalStateException(it) }
        // This phone's own rules first (against the last version of a list it saw), then the box's: it decides, and asks
        // through `needs_tap`. Either way you are asked once. A site's own account has no lists kept here: its change is
        // judged on its own, never against the main account's lists.
        // Its level goes with it even when you already said Yes: at level 2 the fingerprint is still to come.
        val prev = if (asChild == null) lists.latest(Policy.keyOf(ev)) else null
        val own = if (asChild == null) questionFor(ev) ?: privateQuestion(ev, prev) else Policy.question(ev, null, child = true)
        // The questions you said Yes to here stay in [answering] until this ends, so a screen that asked can stay up
        // for the fingerprint (Android opens it only over a screen of this app).
        val yeses = mutableListOf<String>()
        val (signed, held) = try {
            boxSays { BoxAsk.sign(own, approved, Asking.unsaid(ev), { q ->
                if (!mayAsk) throw NeedsApproval(q.says, q.level)
                askAndWait(by, ev, q, yeses, onSwitch != null).also { if (!it) note("Said no to $by: ${q.says}", "denied") }
            }) { tapped, finger -> signNow(ev, grant, tapped, asChild, finger, prev) } }
        } catch (_: SwitchChosen) {
            // Given its own account: this is not signed, and the site signs in again.
            onSwitch?.invoke()
            throw IllegalStateException("Moved to its own account: sign in again to use it")
        } finally { if (yeses.isNotEmpty()) answering.update { it - yeses.toSet() } }
        // What changed and what was deleted are kept for the main account only (their Undo signs as the main account).
        if (asChild == null) remember(signed, prev, by, held)
        // Relay logins happen once per relay an app connects to: not worth a line each.
        if (ev.kind != 22242 || held) note(Describe.signed(ev.kind, by), if (held) "approved" else "auto")
        return signed
    }

    /** What the box still said after [BoxAsk] did what it could, in plain words. */
    private fun <T> boxSays(f: () -> T): T = try { f() } catch (e: KeykinException) {
        if (e.code == "needs_tap" || e.code == "needs_fingerprint") throw IllegalStateException(why(e)) else throw e
    }
    private val answers = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    /** Questions you said Yes to whose signing is still under way (the fingerprint, the box). */
    val answering = MutableStateFlow<Set<String>>(emptySet())
    /** "Give it its own account" was the answer to a question that offered it. */
    private class SwitchChosen : Exception()
    /** Questions answered with "Give it its own account", until their wait ends. */
    private val switching: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private fun askAndWait(by: String, ev: Event, q: BoxAsk.Question, yeses: MutableList<String>, switch: Boolean = false): Boolean {
        val ask = Ask(env.random(8).toHex(), by, ev, q.says, System.currentTimeMillis() + ASK_LIFE, q.level, switch)
        val f = CompletableFuture<Boolean>(); answers[ask.id] = f
        ui.update { it.copy(asks = it.asks + ask) }
        listener?.onAsk(ask)
        Cosign.host.joined(context)
        return try {
            val yes = try { f.get(ASK_LIFE, TimeUnit.MILLISECONDS) } catch (_: Exception) { false }
            if (!yes && switching.remove(ask.id)) throw SwitchChosen()
            yes.also { if (it) { yeses += ask.id; answering.update { a -> a + ask.id } } }
        }
        finally { switching.remove(ask.id); answers.remove(ask.id); ui.update { it.copy(asks = it.asks.filter { a -> a.id != ask.id }) }; listener?.onAskGone(ask.id) }
    }
    /** Your answer to something that waited for you. */
    fun decide(id: String, approve: Boolean) { answers[id]?.complete(approve) }
    /** "Give it its own account" to a question that offers it: the site is moved, and this is not signed. */
    fun decideSwitch(id: String) { if (ui.value.asks.any { it.id == id && it.switch }) { switching += id; answers[id]?.complete(false) } }

    /** The latest version of one of your lists this phone has seen signed ("3": your follows). */
    fun latest(key: String): Event? = lists.latest(key)

    /** Sign something you did in Marble itself. Blocks for a moment; never call on the main thread. */
    fun signOwn(ev: Event, approved: Boolean = false): Event = signChecked(ev, appName, approved, mayAsk = false)

    // --- Message keys (NIP-44, NIP-04) ---------------------------------------------------------------

    /**
     * The shared secrets this phone has worked out with other people. Each one takes the box, so
     * they are kept while this phone is awake and this process lives. Never written down. They go
     * when the screen goes off, when an app's or a site's access ends, and when a device is blocked,
     * and the bytes are wiped, not merely dropped.
     */
    internal class Kept {
        private val by = ConcurrentHashMap<String, ByteArray>()
        val size get() = by.size
        operator fun get(peer: String): ByteArray? = by[peer]
        operator fun set(peer: String, x: ByteArray) { by.put(peer, x)?.let { java.util.Arrays.fill(it, 0) } }
        /** Forget the ones made for [grant] (a site's), for real. */
        fun forget(grant: String) { for (k in by.keys.filter { it.startsWith("$grant:") }) by.remove(k)?.let { java.util.Arrays.fill(it, 0) } }
        /** Forget them all, for real. Returns how many there were. */
        fun forgetAll(): Int {
            val n = by.size
            for (x in by.values) java.util.Arrays.fill(x, 0)
            by.clear()
            return n
        }
    }
    private val sharedXs = Kept()
    private var screenOff: android.content.BroadcastReceiver? = null

    /** The x of the shared point with [peer], from this phone's part and the box's. The key is never whole. */
    private fun sharedX(peer: String, grant: String?, asChild: Child? = null, keep: Boolean = true): ByteArray {
        // Kept per grant: a revoked site or app must not ride on a secret made for another. And per child.
        val slot = (grant ?: "") + ":" + (asChild?.npub?.let { "$it:" } ?: "") + peer
        if (keep) sharedXs[slot]?.let { return it.copyOf() }
        val h = held
        val x = if (h == null) wholeX(peer, asChild) else try {
            BoxDown.orWhole({ synchronized(boxLock) { Device.sharedX(me(), h, peer, send(h), grant, asChild) } }, { wholeKeyOr(grant) { wholeX(peer, asChild) } }, ::boxAway)
        } catch (e: KeykinException) {
            if (e.code == "revoked" && grant != null) { dropRevoked(setOf(grant)); throw Revoked() }
            blockedHere(e); if (e.code == "no_box") ui.update { it.copy(relaysUp = 0) }; throw IllegalStateException(why(e))
        }
        if (keep) sharedXs[slot] = x.copyOf()
        return x
    }
    /** The same x from the whole key on this phone (as a child: the key moved by the tweak for this one moment, then wiped). */
    private fun wholeX(peer: String, asChild: Child?): ByteArray {
        val k = localKey() ?: error("$appName isn't set up yet")
        if (asChild == null) try { return cc.aaro.keykin.core.Secp.ecdhX(k, peer) } finally { k.fill(0) }
        val s = try { Children.localSecret(k, Children.tweakOf(asChild.t)) } finally { k.fill(0) }
        try { return cc.aaro.keykin.core.Secp.ecdhX(s, peer) } finally { s.fill(0) }
    }
    // sharedX hands back a copy of its own: each of these wipes it, and the key made from it, once used.
    private fun nip44With(peer: String, text: String, encrypt: Boolean, grant: String? = null, asChild: Child? = null): String {
        val x = sharedX(peer, grant, asChild)
        val key = try { cc.aaro.keykin.core.Nip44.conversationKey(x) } finally { x.fill(0) }
        try { return if (encrypt) cc.aaro.keykin.core.Nip44.encrypt(text, key) else cc.aaro.keykin.core.Nip44.decrypt(text, key) } finally { key.fill(0) }
    }
    private fun nip04With(peer: String, text: String, encrypt: Boolean, grant: String? = null, asChild: Child? = null): String {
        val x = sharedX(peer, grant, asChild)
        val key = try { SecretKeySpec(x, "AES") } finally { x.fill(0) }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val b64 = Base64.getEncoder()
        if (encrypt) {
            val iv = env.random(16)
            c.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
            return b64.encodeToString(c.doFinal(text.toByteArray())) + "?iv=" + b64.encodeToString(iv)
        }
        val (ct, iv) = text.split("?iv=").let { it[0] to it.getOrElse(1) { "" } }
        c.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(Base64.getDecoder().decode(iv)))
        return String(c.doFinal(Base64.getDecoder().decode(ct)))
    }

    /**
     * Marble's own data, encrypted to this account itself (NIP-44 to self): what it keeps in app data
     * (NIP-78). The other side is always this account's own key, so this reads nobody else's messages.
     */
    fun nip44Self(text: String, encrypt: Boolean): String = nip44With(accountHex() ?: error("$appName isn't set up yet"), text, encrypt)

    // --- Vaults (~/vaults/vaults.md §3.6, §12.2) --------------------------------------------
    //
    // A vault's keyring entry is sealed to this account with a one-time key: opening it is one `ecdh` with the box,
    // between the account and that key. The ECDH output is used once and wiped, never kept (§3.2), and only a vault
    // keyring payload comes back, so this can't be used to read anyone's messages.

    /** The keyring payload sealed in `{eph, ct}`, or null if it doesn't open or isn't one. Blocks. */
    fun openVaultSeal(eph: String, ct: String): String? {
        if (!isHex32(eph)) return null
        val x = sharedX(eph, null, keep = false)
        val key = try { cc.aaro.keykin.core.Nip44.conversationKey(x) } finally { x.fill(0) }
        val text = try { cc.aaro.keykin.core.Nip44.decrypt(ct, key) } catch (_: Exception) { return null } finally { key.fill(0) }
        val o = try { JSONObject(text) } catch (_: Exception) { return null }
        val hex64 = Regex("^[0-9a-f]{64}$"); val hex32 = Regex("^[0-9a-f]{32}$")
        return text.takeIf { hex64.matches(o.optString("vault")) && hex64.matches(o.optString("genesis")) && hex32.matches(o.optString("d")) && o.has("role") }
    }

    /**
     * Keykin's view for vaults, as JSON: this device's member key, the account's key epoch, the members (key → blocked)
     * or null when the box can't be asked now, and every grant id the box has reported revoked to this phone. Null for
     * an account with no box (the key on this phone). Blocks.
     */
    fun vaultKeykin(): String? {
        val h = held ?: return null
        val o = JSONObject().put("me", me().key).put("epoch", h.epoch).put("revokedGrants", JSONArray(revokedGrants().sorted()))
        try {
            val (list, epoch) = synchronized(boxLock) { Device.membersWithEpoch(me(), h, send(h)) }
            o.put("epoch", epoch).put("members", JSONObject().apply { list.filter { it.kind != "box" }.forEach { put(it.key, it.blocked) } })
        } catch (e: Exception) { blockedHere(e) }
        return o.toString()
    }
    private fun revokedGrants(): Set<String> = secrets.load("revokedGrants")?.let { JSONArray(it) }?.let { a -> List(a.length()) { a.getString(it) }.toSet() } ?: emptySet()
    private fun rememberRevoked(ids: Collection<String>) = synchronized(childLock) { secrets.save("revokedGrants", JSONArray((revokedGrants() + ids).sorted()).toString()) }

    // --- Child keys, one per place (Keykin SPEC 8k) -------------------------------------------------
    //
    // Engine only; no screen uses it yet. A place (a site, an app: any name) can get a child of this
    // account: another public key, which nothing published ties to this one. The same place always gives
    // the same child, from the key on this phone (tier 1) or with the box (tier 2), and the child is
    // remembered for this account (sealed: its name, tweak and public key) so it is made only once.
    // The child signs and makes message keys through this account, moved by its tweak for that one
    // moment. Its secret is never kept, shown or offered for export: with the tweak it gives this account's.

    private val childLock = Any()
    private fun children(): JSONObject = secrets.load("children")?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: JSONObject()

    /** The child for [place]: the one this account remembers, or made now and remembered. Blocks (the box may take part). */
    fun childFor(place: String): Child {
        if (accountHex() == null) error("$appName isn't set up yet")
        synchronized(childLock) {
            val all = children()
            all.optJSONObject(place)?.let { o -> return Child(place, o.getString("t"), o.getString("npub")) }
            val c = makeChild(place)
            secrets.save("children", all.put(place, JSONObject().put("t", c.t).put("npub", c.npub)).toString())
            homesSoon()   // a new child goes into the account's home (HomeLetIn)
            return c
        }
    }
    /** The public key (x-only hex) of [place]'s child, if this account has made one. Asks nothing. */
    fun childKnown(place: String): String? = children().optJSONObject(place)?.optString("npub")?.ifEmpty { null }
    /** Forget the child remembered for [place]. Nothing is lost: the same place makes the same child again. */
    fun forgetChild(place: String) = synchronized(childLock) { secrets.save("children", children().apply { remove(place) }.toString()) }
    /** The child for a place: from the whole key here (tier 1), or with the box (tier 2). The same either way. */
    private fun makeChild(place: String): Child {
        val h = held
        if (h == null) {
            val k = localKey() ?: error("$appName isn't set up yet")
            try { return Children.local(k, place) } finally { k.fill(0) }
        }
        // The whole key kept here makes the same child, so a box that is away doesn't stop it.
        return try { BoxDown.orWhole({ synchronized(boxLock) { Device.makeChild(me(), h, place, send(h)) } }, { wholeKeyOr(null) { localKey()!!.let { k -> try { Children.local(k, place) } finally { k.fill(0) } } } }, ::boxAway) }
            catch (e: KeykinException) { blockedHere(e); throw IllegalStateException(why(e)) }
    }

    /**
     * Sign [ev] as [place]'s child (its pubkey is replaced by the child's). Some things are never signed;
     * anything hard to undo throws [NeedsApproval] unless [approved]. No list of the child's is kept here, so
     * a change is judged on its own. Blocks; never call on the main thread.
     */
    fun signAs(place: String, ev: Event, approved: Boolean = false, grant: String? = null): Event {
        val c = childFor(place)
        val e = Event(c.npub, ev.createdAt, ev.kind, ev.tags, ev.content).withId()
        Policy.refuse(e)?.let { throw IllegalStateException(it) }
        return boxSays { BoxAsk.sign(Policy.question(e, null, child = true), approved, Asking.unsaid(e), { throw NeedsApproval(it.says, it.level) }) { tapped, finger -> signNow(e, grant, tapped, c, finger) }.value }
    }
    /** NIP-44 as [place]'s child, with [peer]. */
    fun nip44As(place: String, peer: String, text: String, encrypt: Boolean, grant: String? = null): String = nip44With(peer, text, encrypt, grant, childFor(place))
    /** NIP-04 as [place]'s child, with [peer]. */
    fun nip04As(place: String, peer: String, text: String, encrypt: Boolean, grant: String? = null): String = nip04With(peer, text, encrypt, grant, childFor(place))
    /** NIP-44 to [place]'s child itself: that place's own data, readable by nothing else. */
    fun nip44SelfAs(place: String, text: String, encrypt: Boolean): String { val c = childFor(place); return nip44With(c.npub, text, encrypt, null, c) }

    /**
     * Debug builds only, for tests on an emulator: make (or find) [place]'s child, sign a note as it and
     * encrypt to itself, and log both (never the tweak) under MarbleState, for a computer to check.
     * "-" before the place forgets the remembered child first.
     */
    fun testChild(arg: String) {
        if (!debuggable) return
        val forget = arg.startsWith("-"); val place = arg.removePrefix("-")
        work.execute {
            try {
                if (forget) forgetChild(place)
                val known = childKnown(place)
                val c = childFor(place)
                val ev = signAs(place, Event(c.npub, Clock.now(), 1, emptyList(), "as $place").withId())
                val enc = nip44SelfAs(place, "hello $place", true)
                android.util.Log.i("MarbleState", "child place=$place remembered=${known != null} npub=${c.npub} account=${accountHex()} tier=${if (held == null) 1 else 2} signed=${ev.toJson()} verifies=${ev.verify()} nip44=$enc back=${nip44SelfAs(place, enc, false)}")
            } catch (e: Exception) { android.util.Log.i("MarbleState", "child failed: $e") }
        }
    }

    // --- Apps on this phone (Android signer, NIP-55) -------------------------------------------------

    private val apps = context.getSharedPreferences(named("apps"), Context.MODE_PRIVATE)
    /** When each app was connected and last answered, in seconds: for the list only. */
    private val appTimes = context.getSharedPreferences(named("app-times"), Context.MODE_PRIVATE)
    private fun usedApp(g: AppGrant) { if (Clock.now() - appTimes.getLong(g.pkg + ":used", 0) > 60) appTimes.edit().putLong(g.pkg + ":used", Clock.now()).apply() }
    fun appGrant(pkg: String): AppGrant? = apps.getString(pkg, null)?.let { j ->
        (Json.parse(j) as? Map<*, *>)?.let { AppGrant(pkg, it["pk"] as String, it["label"] as String, it["dm"] == true, it["place"] as? String) }
    }
    private fun appByPk(pk: String) = apps.all.keys.mapNotNull { appGrant(it) }.firstOrNull { it.pk == pk }
    private fun store(g: AppGrant) = apps.edit().putString(g.pkg, Json.stringify(mapOf("pk" to g.pk, "label" to g.label, "dm" to g.dm) + (g.place?.let { mapOf("place" to it) } ?: emptyMap()))).apply()

    fun connectApp(pkg: String, label: String): AppGrant {
        val had = appGrant(pkg)
        val g = had ?: AppGrant(pkg, env.random(32).toHex(), label, false).also(::store)
        if (had == null) grantsChanged()
        if (had == null) { appTimes.edit().putLong(pkg + ":added", Clock.now()).putLong(pkg + ":used", Clock.now()).apply(); note("Connected ${g.label}", "approved"); showSites() }
        return g
    }
    fun allowDms(g: AppGrant): AppGrant = g.copy(dm = true).also { store(it); note("${g.label} may read and send your messages", "approved") }

    /** The key [g] signs as: its own child, or the main account. Blocks when the child has to be made. */
    fun appKey(g: AppGrant): String = g.place?.let { childFor(it).npub } ?: accountHex() ?: error("$appName isn't set up yet")
    /** The child [g] signs as, if it has one. */
    private fun appChild(g: AppGrant): Child? = g.place?.let { childFor(it) }

    /** Sign for an app, with the box, as the key it has (its own child, or the main account). Blocks for a moment; never call on the main thread. */
    fun signForApp(g: AppGrant, ev: Event, approved: Boolean): Event {
        val now = appGrant(g.pkg) ?: throw Revoked()
        usedApp(now)
        val child = appChild(now) ?: return signChecked(ev, now.label, approved, mayAsk = false, grant = grantOf(now))
        return signChecked(Event(child.npub, ev.createdAt, ev.kind, ev.tags, ev.content).withId(), now.label, approved, mayAsk = false, grant = grantOf(now), asChild = child)
    }
    fun nip44(g: AppGrant, peer: String, text: String, encrypt: Boolean): String { val now = appGrant(g.pkg) ?: throw Revoked(); usedApp(now); return nip44With(peer, text, encrypt, grantOf(now), appChild(now)) }
    fun nip04(g: AppGrant, peer: String, text: String, encrypt: Boolean): String { val now = appGrant(g.pkg) ?: throw Revoked(); usedApp(now); return nip04With(peer, text, encrypt, grantOf(now), appChild(now)) }
    /**
     * NIP-55's decrypt_zap_event: the zap inside a private zap request to the app's key (who zapped, and their note), as
     * JSON; null when it can't be opened here: not to you, or sent by you (see [PrivateZap]), or damaged.
     */
    fun decryptZap(g: AppGrant, json: String): String? {
        val ev = try { cc.aaro.qrst.core.Json.parse(json) as? Map<*, *> } catch (_: Exception) { null } ?: return null
        val (payload, from) = PrivateZap.forMe(ev, appKey(g)) ?: return null
        val text = try { nip04(g, from, payload, false) } catch (e: Exception) { if (unreadable(e)) return null else throw e }
        return text.takeIf { it.trimStart().startsWith("{") }
    }

    /**
     * Whether [ev] (signed for an app) is one whose question offers to move the app to a key of its own: a change to the
     * relay list or the DM relays, by an app on the main account (Aaron, 2026-11-21).
     */
    fun offersSwitch(g: AppGrant, ev: Event): Boolean = g.place == null && g.pkg != context.packageName && ev.kind in Policy.REVIEWED

    /**
     * Move [pkg] to a key of its own (Keykin SPEC 8k): make its child, end its access to the main account here and at the
     * box, and let it in again on the child, under a new grant. Its changes to the relay list and DM relays are put back
     * as they were before it (Undo). The app still holds the main account's key as "you" until it signs in again: until
     * then its requests are refused with a hint ([moved]). Blocks; never call on the main thread. How many lists it put back.
     */
    fun switchApp(pkg: String): Int {
        val g = appGrant(pkg) ?: throw Revoked()
        if (g.place != null) return 0
        val place = pkg
        childFor(place)   // made first: if the box can't be asked, nothing has changed
        val old = grantOf(g)
        val moved = AppGrant(pkg, env.random(32).toHex(), g.label, g.dm, place)
        store(moved)
        appTimes.edit().putLong(pkg + ":added", Clock.now()).putLong(pkg + ":moved", Clock.now()).apply()
        rememberRevoked(listOf(old))
        held?.let { h -> try { synchronized(boxLock) { Device.revoke(me(), h, old, send(h)) } } catch (_: Exception) { } }
        sharedXs.forgetAll()
        grantsChanged()
        val back = putBackRelays(g.label)
        note("Gave ${g.label} its own account", "approved"); showSites()
        return back
    }
    /** Undo what [by] did to your relay list and DM relays: the oldest change it made to each holds what it was before. How many lists. */
    private fun putBackRelays(by: String): Int {
        val rows = objects(readArray(history)).filter { it.optString("by") == by && !it.optBoolean("undone") && it.optString("key") in Policy.REVIEWED.map(Int::toString) }
        for (group in rows.groupBy { it.getString("key") }.values) {
            val r = group.last()
            undo(Change(r.getString("id"), r.getString("text"), by, r.getLong("at"), false, false), group.map { it.getString("id") }.toSet() - r.getString("id"))
        }
        return rows.map { it.getString("key") }.distinct().size
    }
    /** Sites given their own account this way (their web origins): when one signs in again it gets that account, with no question. */
    private fun movedSites(): Set<String> = secrets.load("movedSites")?.let { JSONArray(it) }?.let { a -> List(a.length()) { a.getString(it) }.toSet() } ?: emptySet()
    /**
     * Give a site (NIP-46) its own account, as [switchApp] does for an app: make its child (the one SiteChoice gives its
     * origin), sign it out here and at the box, and put back what it did to your relay lists. When it signs in again it
     * gets the child, and the sign-in card says why. Blocks.
     */
    private fun switchSite(site: SiteSigner.Site) {
        val place = SiteChoice.origin(site.origin) ?: return
        childFor(place)   // made first: if the box can't be asked, nothing has changed
        synchronized(childLock) { secrets.save("movedSites", JSONArray((movedSites() + place).sorted()).toString()) }
        sites.signOut(site.key)
        rememberRevoked(listOf(site.grant))
        held?.let { h -> try { synchronized(boxLock) { Device.revoke(me(), h, site.grant, send(h)) } } catch (_: Exception) { } }
        sharedXs.forgetAll()
        grantsChanged()
        putBackRelays(site.label)
        note("Gave ${site.label} its own account. It gets it when it signs in again.", "approved"); showSites()
    }
    /** Set while an app moved to a key of its own has not signed in again: when it was moved (seconds). */
    fun moved(pkg: String): Long? = appTimes.getLong(pkg + ":moved", 0).takeIf { it > 0 }
    /** The app signed in again on its new key: no more hint. */
    fun signedInAgain(pkg: String) = appTimes.edit().remove(pkg + ":moved").apply()

    // --- What changed, with Undo; what was deleted, with its copy ------------------------------------
    //
    // The old servers kept these. Now this phone keeps them, for what was signed through this phone:
    // the version of a list that a change replaced, and a copy of each thing it signed, so a deletion
    // can be put back. Changes to your lists made somewhere else (another app with your key, another
    // device with your box) are found on your relays and shown here too, one row for all of them
    // since this phone last saw that list ([seen]).

    private val history = File(context.filesDir, named("changes") + ".json")
    private val kept = File(context.filesDir, named("signed") + ".json")
    private fun readArray(f: File) = try { JSONArray(f.readText()) } catch (_: Exception) { JSONArray() }
    private fun objects(a: JSONArray) = List(a.length()) { a.getJSONObject(it) }

    @Synchronized private fun remember(signed: Event, prev: Event?, by: String, held: Boolean) {
        val pub = accountHex() ?: return
        val recorded = lists.record(signed, pub)
        // A list's change gets a row with Undo: with the version it replaced when this phone had seen one, else (an app
        // or a site writing a list this phone had not seen yet) with the change alone, and Undo finds the version before
        // on your relays. Marble's own first version of a list is no change.
        val row = when {
            recorded && prev != null && prev.id != signed.id -> JSONObject().put("text", changeText(prev, signed)).put("prev", prev.toJson())
            Undoing.replaceable(signed.kind) && prev == null && by != appName -> JSONObject().put("text", Policy.replacedText(signed))
            else -> null
        }
        if (row != null) {
            row.put("id", signed.id).put("by", by).put("at", System.currentTimeMillis()).put("held", held).put("undone", false).put("key", Policy.keyOf(signed)).put("event", signed.toJson())
            history.writeText(JSONArray((listOf(row) + objects(readArray(history))).take(40)).toString())
        }
        // Copies of what was signed, so a deletion can be put back. Never a list: only its newest version counts, and a
        // list is put back by Undo, never deleted by id.
        if (!Undoing.replaceable(signed.kind) && signed.kind !in 20000 until 30000 && signed.kind != 22242 && signed.kind != 5) {
            val all = objects(readArray(kept))
            kept.writeText(JSONArray((listOf(JSONObject().put("by", by).put("event", signed.toJson())) + all).take(300)).toString())
        }
        if (signed.kind == 5) {
            val gone = signed.tags.filter { it.size > 1 && it[0] == "e" }.map { it[1] }.toSet()
            val all = objects(readArray(kept))
            if (all.any { Event.fromMap(Json.parse(it.getString("event")))?.id in gone }) {
                kept.writeText(JSONArray(all.map { o -> if (Event.fromMap(Json.parse(o.getString("event")))?.id in gone) o.put("deleted", System.currentTimeMillis()) else o }).toString())
            }
        }
        showHistory()
    }
    private fun changeText(prev: Event, now: Event): String {
        val name = Describe.kind(now.kind).replaceFirstChar { it.uppercase() }
        if (now.kind == 0) return "$name changed"
        Policy.relayChange(prev, now)?.let { return "$name: ${if (it.startsWith("from ")) "changed $it" else it}" }
        val before = prev.tags.map { Json.stringify(it) }.toSet(); val after = now.tags.map { Json.stringify(it) }.toSet()
        val added = (after - before).size; val removed = (before - after).size
        return "$name: " + listOfNotNull("$added added".takeIf { added > 0 }, "$removed removed".takeIf { removed > 0 }).joinToString(", ").ifEmpty { "changed" }
    }
    /**
     * Before 2026-11-21 a list this phone did not keep (the DM relays, say) that an app signed went among the copies of
     * posts, and Undo all deleted it by id, which most relays ignore for a list. Each such list signed by an app or a
     * site becomes a row in Recent changes, with Undo, even one already "deleted" that way.
     */
    @Synchronized private fun listsOutOfKept() {
        val all = objects(readArray(kept))
        val (moving, staying) = all.partition { o -> o.optString("by") != appName && Event.fromMap(Json.parse(o.getString("event")))?.kind?.let(Undoing::replaceable) == true }
        if (moving.isEmpty()) return
        val have = objects(readArray(history)).map { it.getString("id") }.toSet()
        val rows = moving.mapNotNull { o -> Event.fromMap(Json.parse(o.getString("event")))?.takeIf { it.id !in have }?.let { e ->
            JSONObject().put("id", e.id).put("text", Policy.replacedText(e)).put("by", o.getString("by")).put("at", e.createdAt * 1000).put("held", false).put("undone", false)
                .put("key", Policy.keyOf(e)).put("event", e.toJson())
        } }
        history.writeText(JSONArray((rows + objects(readArray(history))).sortedByDescending { it.getLong("at") }.take(40)).toString())
        kept.writeText(JSONArray(staying).toString())
    }
    private fun showHistory() {
        val changes = objects(readArray(history)).map { Change(it.getString("id"), it.getString("text"), it.getString("by"), it.getLong("at"), it.optBoolean("held"), it.optBoolean("undone"), it.optBoolean("outside"), it.optLong("since")) }
        val deleted = objects(readArray(kept)).filter { it.has("deleted") }.mapNotNull { o ->
            Event.fromMap(Json.parse(o.getString("event")))?.let { e -> Deleted(e.id, Describe.kind(e.kind), o.getLong("deleted"), e.content.take(140)) }
        }
        ui.update { it.copy(changes = changes, deleted = deleted) }
    }

    /**
     * A version of one of your lists found on a relay, by the app's reader or by [checkLists]. Only the account's own key
     * counts (a site's own account is never watched). The first version of a list this phone sees is kept to compare with;
     * a newer one than the last seen is a row in Recent changes covering everything since, and a notification when
     * something was lost (Policy.outside). What this phone signed itself comes back with the same id, and is passed over.
     */
    fun seen(e: Event) {
        val pub = accountHex() ?: return
        val key = Policy.keyOf(e)
        val row = synchronized(this) {
            val prev = lists.latest(key)
            when (Policy.found(e, pub, prev)) {
                Policy.Found.IGNORE -> return
                Policy.Found.BASELINE -> { lists.record(e, pub); return }
                Policy.Found.CHANGED -> {
                    if (!lists.record(e, pub)) return
                    val o = Policy.outside(prev!!, e) ?: return
                    // Its time is when the change was made, not when this phone found it.
                    val r = JSONObject().put("id", e.id).put("text", o.text).put("by", ELSEWHERE).put("at", e.createdAt * 1000).put("held", o.alarm != null).put("undone", false)
                        .put("key", key).put("prev", prev.toJson()).put("outside", true).put("since", prev.createdAt)
                    history.writeText(JSONArray((listOf(r) + objects(readArray(history))).sortedByDescending { it.getLong("at") }.take(40)).toString())
                    o
                }
            }
        }
        showHistory()
        note("Changed in another app or device: ${row.text}")
        row.alarm?.let { listener?.onNotice(row.title, "$it Tap to see or undo.", "changes") }
    }
    /** The same, from the app's process: one list, as JSON. Off this process's main thread (it checks a signature and writes). */
    fun seen(json: String) = work.execute { try { Event.fromMap(Json.parse(json))?.let(::seen) } catch (_: Exception) { } }

    private val checking = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var checkedAt = 0L
    /**
     * Ask your relays (and two profile indexes) for the newest of each of your lists, and pass each through [seen]. Every
     * 30 minutes while the signer runs, and when the app opens. This process's own small client, as [publish] is: the
     * app's reader stays out of the signer. Blocks for a few seconds at most; nothing found offline is nothing said.
     */
    fun checkLists() {
        val pub = accountHex() ?: return
        if (System.currentTimeMillis() - checkedAt < 60_000 || !checking.compareAndSet(false, true)) return
        try {
            checkedAt = System.currentTimeMillis()
            val relays = (writeRelays().map { it.trimEnd('/') } + if (testingRelays()) emptyList() else INDEX_RELAYS).distinct()
            val filter = Json.stringify(mapOf("kinds" to Policy.ARCHIVED.sorted(), "authors" to listOf(pub), "limit" to 200))
            val found = query(relays, filter).filter { it.pubkey == pub && it.kind in Policy.ARCHIVED && it.verify() }
            for (newest in found.groupBy { Policy.keyOf(it) }.values.map { l -> l.maxBy { it.createdAt } }) seen(newest)
            if (debuggable) android.util.Log.i("MarbleState", "checkLists: ${found.size} versions from ${relays.size} relays")
        } catch (_: Exception) { } finally { checking.set(false) }
    }
    /** Debug builds and the app opening: check now (at most once a minute). */
    fun checkListsSoon() = work.execute { checkLists() }

    // --- Children in the account's home (core/HomeLetIn) ----------------------------------------------

    private val homing = java.util.concurrent.atomic.AtomicBoolean(false)
    /** A new child: into the home now. */
    private fun homesSoon() { prefs.edit().putBoolean("homes-retry", true).apply(); work.execute { homesDue() } }
    /** Once a day, or again after a try that reached nothing (every 30 minutes, with the list check). */
    fun homesDue() {
        val last = prefs.getLong("homes-at", 0)
        if (!prefs.getBoolean("homes-retry", false) && System.currentTimeMillis() - last < 24 * 3600_000L) return
        letChildrenIn()
    }
    /** Let every child this phone knows into each home the account owns, administers or is in. Never on the main thread. */
    private fun letChildrenIn() {
        val pub = accountHex() ?: return
        if (!homing.compareAndSet(false, true)) return
        try {
            val kids = children().let { all -> all.keys().asSequence().mapNotNull { all.optJSONObject(it)?.optString("npub")?.ifEmpty { null }?.let { k -> k to it } }.toMap() }
            if (kids.isEmpty()) { prefs.edit().putLong("homes-at", System.currentTimeMillis()).putBoolean("homes-retry", false).apply(); return }
            // The account's inbox list as this phone keeps it first (profiles and inbox lists may go private),
            // the published one only when none is kept; each child's as published (no child's lists are kept here).
            val relays = (writeRelays().map { it.trimEnd('/') } + if (testingRelays()) emptyList() else INDEX_RELAYS).distinct()
            val mine = lists.latest("10050") ?: query(relays, Json.stringify(mapOf("kinds" to listOf(10050), "authors" to listOf(pub), "limit" to 5)))
                .filter { it.pubkey == pub && it.kind == 10050 && it.verify() }.maxByOrNull { it.createdAt }
            val theirs = query(relays, Json.stringify(mapOf("kinds" to listOf(10050), "authors" to kids.keys.toList(), "limit" to 50)))
                .filter { it.pubkey in kids && it.kind == 10050 && it.verify() }.groupBy { it.pubkey }.values.map { l -> l.maxBy { it.createdAt } }
            val homes = (HomeLetIn.inboxHomes(mine) + theirs.flatMap { HomeLetIn.inboxHomes(it) }).distinct()
            val said = HomeLetIn.run(pub, kids.keys, homes, homeNet(pub, kids), homeMemory)
            said.forEach { note(it) }
            prefs.edit().putLong("homes-at", System.currentTimeMillis()).putBoolean("homes-retry", false).apply()
            if (debuggable) android.util.Log.i("MarbleHome", "children in homes: ${kids.size} children, ${homes.size} inbox relays")
        } catch (e: Exception) {
            if (debuggable) android.util.Log.i("MarbleHome", "children in homes: try again later (${e.javaClass.simpleName})")
        } finally { homing.set(false) }
    }
    /** Which children this phone has seen in each home, sealed with the rest. A child seen once is never let in again by this phone. */
    private val homeMemory = object : HomeLetIn.Memory {
        private fun all() = secrets.load("homes")?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: JSONObject()
        override fun seen(home: String): Set<String> = all().optJSONArray(home)?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet()
        override fun markSeen(home: String, child: String) = synchronized(this) {
            val o = all(); val a = o.optJSONArray(home) ?: org.json.JSONArray().also { o.put(home, it) }
            if ((0 until a.length()).none { a.getString(it) == child }) { a.put(child); secrets.save("homes", o.toString()) }
        }
    }
    /** NIP-11 and NIP-86 to a home, each call a kind 27235 signed as the account (or as one of [kids]) without asking. */
    private fun homeNet(pub: String, kids: Map<String, String>) = object : HomeLetIn.Net {
        override fun proof(home: String, member: String, child: String): Map<String, Any?> {
            val c = childFor(kids[child] ?: error("not a child here"))
            val ev = signChecked(Event(c.npub, Clock.now(), 21236, listOf(listOf("p", member), listOf("relay", home)), "").withId(), appName, approved = false, mayAsk = false, asChild = c)
            @Suppress("UNCHECKED_CAST") return Json.parse(ev.toJson()) as Map<String, Any?>
        }
        val http = okhttp3.OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        // Offline throws (so the day's try is made again later); a relay that answers with something else is no home.
        override fun info(home: String): Map<*, *>? =
            http.newCall(okhttp3.Request.Builder().url(home).header("Accept", "application/nostr+json").build()).execute().use { r ->
                if (r.isSuccessful) try { Json.parse(r.body?.string() ?: "") as? Map<*, *> } catch (_: Exception) { null } else null
            }
        override fun call(home: String, method: String, params: List<Any?>, asChild: String?): Any? {
            val body = Json.stringify(mapOf("method" to method, "params" to params))
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).joinToString("") { "%02x".format(it) }
            val tags = listOf(listOf("u", home), listOf("method", "POST"), listOf("payload", hash))
            val auth = if (asChild == null) signChecked(Event(pub, Clock.now(), 27235, tags, "").withId(), appName, approved = false, mayAsk = false)
                else { val c = childFor(kids[asChild] ?: error("not a child here")); signChecked(Event(c.npub, Clock.now(), 27235, tags, "").withId(), appName, approved = false, mayAsk = false, asChild = c) }
            val req = okhttp3.Request.Builder().url(home)
                .header("Authorization", "Nostr " + java.util.Base64.getEncoder().encodeToString(auth.toJson().toByteArray()))
                .post(okhttp3.RequestBody.create("application/nostr+json+rpc".toMediaType(), body)).build()
            return http.newCall(req).execute().use { r ->
                val o = try { Json.parse(r.body?.string() ?: "") as? Map<*, *> } catch (_: Exception) { null }
                (o?.get("error") as? String)?.let { throw HomeLetIn.Refused(it) }
                if (!r.isSuccessful || o == null || !o.containsKey("result")) throw IllegalStateException("${r.code}")
                o["result"]
            }
        }
    }

    /** One REQ to each of [relays], until each says it has sent all (or a few seconds pass): every event that came. */
    /** [query], relay by relay: what each relay that answered (sent EOSE) had. A relay missing from the map didn't answer. */
    private fun queryEach(relays: List<String>, filter: String): Map<String, List<Event>> {
        val per = ConcurrentHashMap<String, List<Event>>()
        query(relays, filter, perRelay = per)
        return per.toMap()
    }
    private fun query(relays: List<String>, filter: String, seconds: Long = 6, perRelay: ConcurrentHashMap<String, List<Event>>? = null): List<Event> {
        val http = okhttp3.OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build()
        val got = ConcurrentHashMap<String, Event>()
        val done = java.util.concurrent.CountDownLatch(relays.size)
        for (url in relays) try {
            val over = java.util.concurrent.atomic.AtomicBoolean(false)
            val mine = java.util.Collections.synchronizedList(mutableListOf<Event>())
            fun finish(ws: okhttp3.WebSocket?) { if (over.compareAndSet(false, true)) { done.countDown(); ws?.close(1000, null) } }
            http.newWebSocket(okhttp3.Request.Builder().url(url).build(), object : okhttp3.WebSocketListener() {
                override fun onOpen(ws: okhttp3.WebSocket, response: okhttp3.Response) { ws.send("[\"REQ\",\"lists\",$filter]") }
                override fun onMessage(ws: okhttp3.WebSocket, text: String) {
                    val m = try { Json.parse(text) as? List<*> } catch (_: Exception) { null } ?: return
                    when (m.getOrNull(0)) {
                        "EVENT" -> Event.fromMap(m.getOrNull(2))?.let { got.putIfAbsent(it.id, it); mine.add(it) }
                        "EOSE" -> { perRelay?.put(url, mine.toList()); finish(ws) }
                        "CLOSED" -> finish(ws)
                    }
                }
                override fun onFailure(ws: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) { if (debuggable && !over.get()) android.util.Log.i("Keykin", "query $url failed: $t"); finish(null) }
                override fun onClosed(ws: okhttp3.WebSocket, code: Int, reason: String) = finish(null)
            })
        } catch (_: Exception) { done.countDown() }
        done.await(seconds, TimeUnit.SECONDS)
        http.dispatcher.cancelAll(); http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
        return got.values.toList()
    }

    /** Debug builds pointed at a test's own relays: nothing goes to or comes from the public ones. */
    private fun testingRelays() = debuggable && context.getSharedPreferences("keykin", 0).getString("signer-relays", null) != null
    /** Where this account's own events go: its write relays if this phone has seen its relay list, else a few well-known ones. */
    private fun writeRelays(): List<String> = (if (debuggable) context.getSharedPreferences("keykin", 0).getString("signer-relays", null)?.split(',')?.filter { it.isNotBlank() } else null) ?: lists.latest("10002")?.tags?.filter { it.size > 1 && it[0] == "r" && (it.size < 3 || it[2] == "write") }?.map { it[1] }?.take(6)?.ifEmpty { null } ?: DEFAULT_RELAYS
    private fun publish(e: Event, relays: List<String> = writeRelays()) {
        val http = okhttp3.OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).build()
        val done = java.util.concurrent.CountDownLatch(1)
        for (url in relays) try {
            http.newWebSocket(okhttp3.Request.Builder().url(url).build(), object : okhttp3.WebSocketListener() {
                override fun onOpen(ws: okhttp3.WebSocket, response: okhttp3.Response) { ws.send("[\"EVENT\",${e.toJson()}]") }
                override fun onMessage(ws: okhttp3.WebSocket, text: String) { if (text.startsWith("[\"OK\"")) { done.countDown(); ws.close(1000, null) } }
            })
        } catch (_: Exception) { }
        done.await(6, TimeUnit.SECONDS)
        timer.schedule({ http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll() }, 10, TimeUnit.SECONDS)
    }

    /**
     * Put a list back as it was before a change: the version it replaced, signed again as the newest (a list keeps only
     * its newest version, so sending the old one as it was, or deleting the change, would lose to the change). When this
     * phone never saw the version before (an app wrote a list this phone had not read yet), it is found on your relays,
     * and Undo stops if the list changed again since. [together]: later changes to the same list undone with this one
     * (Undo all), whose rows are marked undone with it.
     */
    fun undo(change: Change, together: Set<String> = emptySet()) {
        val pub = accountHex() ?: return
        work.execute {
            try {
                val row = objects(readArray(history)).firstOrNull { it.getString("id") == change.id } ?: return@execute
                val replaced = row.optString("event").ifEmpty { null }?.let { Event.fromMap(Json.parse(it)) }
                val name = Describe.kind(replaced?.kind ?: 0)
                var also = emptyList<String>()
                val prev = row.optString("prev").ifEmpty { null }?.let { Event.fromMap(Json.parse(it)) } ?: run {
                    replaced ?: return@execute
                    val d = replaced.firstTag("d")
                    val filter = Json.stringify(mapOf("kinds" to listOf(replaced.kind), "authors" to listOf(pub), "limit" to 100) + (if (d != null) mapOf("#d" to listOf(d)) else emptyMap()))
                    val per = queryEach((writeRelays().map { it.trimEnd('/') } + if (testingRelays()) emptyList() else INDEX_RELAYS + KEEP_OLD).distinct(), filter)
                    // Put back on the relays that hold the change too, so the copy replaces it there.
                    also = per.filterValues { l -> l.any { it.id == replaced.id } }.keys.toList()
                    when (val b = Undoing.before(per.values.flatten(), replaced, together)) {
                        is Undoing.Before.Found -> b.version
                        is Undoing.Before.ChangedSince -> throw IllegalStateException("your $name changed again after this, so it was left as it is")
                        Undoing.Before.NotFound -> throw IllegalStateException("your $name from before this change isn't on your relays")
                    }
                }
                val at = Undoing.at(Clock.now(), lists.latest(Policy.keyOf(prev))?.createdAt, replaced?.createdAt, prev.createdAt)
                val signed = signNow(Event(pub, at, prev.kind, prev.tags, prev.content).withId(), tapped = true)
                lists.record(signed, pub)
                // A relay list put back goes where the change went too: the relays both versions name (an app writes its own
                // defaults and then reads them from its own relays) and the big general ones, or the app keeps seeing its version.
                val wide = if (testingRelays() || !Policy.isRelayList(prev.kind)) emptyList()
                    else Policy.relaysIn(prev) + (replaced?.let(Policy::relaysIn) ?: emptyList()) + WIDE_RELAYS
                publish(signed, (writeRelays() + (if (testingRelays()) emptyList() else INDEX_RELAYS) + also + wide).map { it.trimEnd('/') }.distinct())
                val done = together + change.id
                synchronized(this) { history.writeText(JSONArray(objects(readArray(history)).map { if (it.getString("id") in done) it.put("undone", true) else it }).toString()) }
                note("Undid: ${change.text}", "approved"); showHistory()
            } catch (e: Exception) { ui.update { it.copy(error = "Couldn't undo that: ${why(e)}") } }
        }
    }

    /** Post a deleted thing again, from the copy this phone kept. It gets a new date; the old one stays deleted. */
    fun repost(d: Deleted) {
        val pub = accountHex() ?: return
        work.execute {
            try {
                val old = objects(readArray(kept)).mapNotNull { Event.fromMap(Json.parse(it.getString("event"))) }.firstOrNull { it.id == d.id } ?: return@execute
                val signed = signNow(Event(pub, Clock.now(), old.kind, old.tags, old.content).withId(), tapped = true)
                publish(signed)
                synchronized(this) { kept.writeText(JSONArray(objects(readArray(kept)).filter { Event.fromMap(Json.parse(it.getString("event")))?.id != d.id }).toString()) }
                remember(signed, null, appName, true)
                note("Posted a deleted ${d.kind} again", "approved")
            } catch (e: Exception) { ui.update { it.copy(error = "Couldn't post that again: ${why(e)}") } }
        }
    }

    /** What a site or an app did through this phone, before taking it all back. */
    fun askUndoSite(site: Site) {
        val events = objects(readArray(kept)).filter { it.optString("by") == site.origin && !it.has("deleted") }.mapNotNull { Event.fromMap(Json.parse(it.getString("event"))) }
        val listsChanged = objects(readArray(history)).filter { it.optString("by") == site.origin && !it.optBoolean("undone") }
        ui.update { it.copy(summary = SiteSummary(site.pk, site.origin, events.size + listsChanged.size, events.groupingBy { e -> Describe.kind(e.kind) }.eachCount(),
            listsChanged.map { r -> r.getString("text") }, events.size)) }
    }
    fun closeSummary() = ui.update { it.copy(summary = null) }
    /** Delete what it posted, put back the lists it changed, and sign it out. */
    fun confirmUndoSite() {
        val s = ui.value.summary ?: return
        val pub = accountHex() ?: return
        ui.update { it.copy(summary = null) }
        sharedXs.forgetAll()
        work.execute {
            try {
                val events = objects(readArray(kept)).filter { it.optString("by") == s.origin && !it.has("deleted") }.mapNotNull { Event.fromMap(Json.parse(it.getString("event"))) }
                if (events.isNotEmpty()) {
                    val del = signNow(Event(pub, Clock.now(), 5, events.map { listOf("e", it.id) }, "").withId(), tapped = true)
                    publish(del); remember(del, null, appName, true)
                }
                // The oldest change it made to each list holds what the list was before it.
                val rows = objects(readArray(history)).filter { it.optString("by") == s.origin && !it.optBoolean("undone") }
                for (group in rows.groupBy { it.getString("key") }.values) {
                    val r = group.last()
                    undo(Change(r.getString("id"), r.getString("text"), s.origin, r.getLong("at"), false, false), group.map { it.getString("id") }.toSet() - r.getString("id"))
                }
                ui.value.sites.firstOrNull { it.pk == s.pk }?.let(::removeSite)
                note("Took back what ${s.origin} did", "approved")
            } catch (e: Exception) { ui.update { it.copy(error = "Couldn't take that back: ${why(e)}") } }
        }
    }

    private fun note(text: String, kind: String = "info") {
        ui.update { it.copy(log = (listOf(Line(System.currentTimeMillis(), text, kind)) + it.log).take(60)) }
        secrets.saveLog(Json.stringify(ui.value.log.map { mapOf("ts" to it.ts, "text" to it.text, "kind" to it.kind) }))
    }

    // Last, once everything above exists: what this phone kept from before.
    init {
        secrets.load("held")?.let { try { Held.of(JSONObject(it)) } catch (_: Exception) { null } }?.let { h ->
            held = h; h.changed = { secrets.save("held", it.json().toString()) }
            val cached = secrets.load("members")?.let { try { JSONArray(it) } catch (_: Exception) { null } }
            ui.update { it.copy(member = membership(h, cached?.let(::membersFrom) ?: emptyList())) }
        }
        secrets.loadLog()?.let { Json.parse(it) as? List<*> }?.let { lines ->
            ui.update { u -> u.copy(log = lines.mapNotNull { (it as? Map<*, *>)?.let { m -> Line(m["ts"] as Long, m["text"] as String, m["kind"] as? String ?: "info") } }) }
        }
        listsOutOfKept()
        if (held != null) { showSites(); showHistory() }
        localKey()?.let { k -> localPub = cc.aaro.qrst.core.publicKeyHex(k); k.fill(0) }
        if (localPub != null) ui.update { it.copy(keptKey = true) }
        if (held == null) localPub?.let { pub -> ui.update { it.copy(member = localMembership(pub)) }; showSites(); showHistory() }
        // A request to a box that was still waiting when the app stopped: keep checking it.
        if (held == null) prefs.getString("ask", null)?.let(::JSONObject)?.let { o -> ui.update { it.copy(asking = Asking(o.getString("box"), o.optString("note"), 2)) }; watchAsk() }
        ui.update { it.copy(username = prefs.getString("username", null), loginPage = prefs.getString("login-page", null)?.ifEmpty { null }) }
    }

    companion object {
        /** How long something destructive waits for your answer before the app or site is told no. */
        const val ASK_LIFE = 120_000L
        val DEFAULT_RELAYS = listOf("wss://syb.lol", "wss://nos.lol", "wss://relay.primal.net")
        /** Marble Web, which finds an account's sign-in page for "Use my name". */
        const val MARBLE_WEB = "https://marble.syb.lol"
        /** Where a new device's one code points (an App Link to Marble). */
        const val ADD_BASE = "https://marble.syb.lol/add"
        /** Where the account page sends this phone's approval back (an App Link to Marble; Keykin SPEC 11.6). */
        const val NAMED_RETURN = "https://marble.syb.lol/joined"
        /** Where apps look up anyone's lists, asked too when [checkLists] looks for yours. */
        val INDEX_RELAYS = listOf("wss://purplepag.es", "wss://user.kindpag.es")
        /** Who made a change found on your relays, for its row: any app with your key, or another device with your box. */
        const val ELSEWHERE = "another app or device"
        /** Relays that keep every version of a list, not only the newest: where Undo finds the version before a change. */
        val KEEP_OLD = listOf("wss://relay.ditto.pub", "wss://relay.mostr.pub")
        /** Big general relays many apps read a person's lists from. */
        val WIDE_RELAYS = listOf("wss://relay.damus.io", "wss://nos.lol", "wss://relay.primal.net")
    }
}
