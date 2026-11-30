package cc.aaro.cosign

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * What the Android signer (NIP-55) keeps about each app beyond its grant, all of it without asking you anything:
 * a "no" you gave it ([Nip55Memory]), which signing certificate it came with ([Nip55Caller]), how long its requests
 * may take ([Nip55Limits]) and how fast it may sign ([Nip55Burst]). One of each per signer process.
 */
object Nip55Guard {
    val limits = Nip55Limits()
    val burst = Nip55Burst()
    @Volatile private var memo: Nip55Memory? = null

    fun memory(c: Context): Nip55Memory = memo ?: synchronized(this) {
        memo ?: Nip55Memory(Nip55Memory.Prefs(c.applicationContext.getSharedPreferences("nip55-apps", Context.MODE_PRIVATE))).also { memo = it }
    }

    /** The app was removed under Apps and sites: whatever was kept about it goes too (a "no", its certificate). */
    fun forget(c: Context, pkg: String) = memory(c).forget(pkg)

    // --- The burst notification ------------------------------------------------------------------------------------

    private const val CHANNEL = "nip55-bursts"

    /** One quiet notification per app, updated as more come: "Primal wants to sign 63 things". */
    fun showBurst(c: Context, pkg: String, label: String, count: Int) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Apps signing a lot at once", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
            fun action(what: String, title: String) = Notification.Action.Builder(null as android.graphics.drawable.Icon?, title,
                PendingIntent.getBroadcast(c, (pkg + what).hashCode(),
                    Intent(c, Nip55BurstReceiver::class.java).putExtra("pkg", pkg).putExtra("what", what),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
            val icon = c.resources.getIdentifier("ic_stat", "drawable", c.packageName).takeIf { it != 0 } ?: c.applicationInfo.icon
            nm.notify(burstId(pkg), Notification.Builder(c, CHANNEL)
                .setSmallIcon(icon)
                .setContentTitle("$label wants to sign $count things")
                .setContentText("$appName paused it. Allow it for ${Nip55Burst.ALLOW_FOR_MS / 60_000} minutes, or stop it for now.")
                .setOnlyAlertOnce(true)
                .addAction(action("allow", "Allow for ${Nip55Burst.ALLOW_FOR_MS / 60_000} min"))
                .addAction(action("stop", "Stop"))
                .build())
        } catch (e: Exception) { ErrorLog.record("provider", e, "app" to pkg, "why" to "burst notification") }
    }

    internal fun burstId(pkg: String) = ("nip55-burst:$pkg").hashCode()
}

/** "Allow for 15 min" or "Stop" on the burst notification ([Nip55Guard.showBurst]). Runs in the signer process. */
class Nip55BurstReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        when (intent.getStringExtra("what")) {
            "allow" -> Nip55Guard.burst.allow(pkg)
            "stop" -> Nip55Guard.burst.stop(pkg)
            else -> return
        }
        context.getSystemService(NotificationManager::class.java)?.cancel(Nip55Guard.burstId(pkg))
    }
}

/**
 * A "no" to an app, kept so it isn't asked again and again (before 2026-11-30 a no was forgotten at once: the
 * provider answered null, and the app opened the sheet again on its next request). Kept for [DECLINE_FOR_MS], during
 * which the provider answers that app "rejected" quietly. Connecting and messages are kept apart.
 *
 * Undone by: a Yes (connect, allow messages), removing the app under Apps and sites ([forget]), the day passing, or
 * (for connecting) the app's own sign-in: a get_public_key Intent always shows the sheet, since the person started it.
 *
 * Also keeps each app's signing-certificate pin ([check], [pin]).
 */
class Nip55Memory(private val store: Store, private val now: () -> Long = System::currentTimeMillis) {
    interface Store { fun get(k: String): String?; fun put(k: String, v: String?) }

    class Prefs(private val p: android.content.SharedPreferences) : Store {
        override fun get(k: String): String? = p.getString(k, null)
        override fun put(k: String, v: String?) { p.edit().apply { if (v == null) remove(k) else putString(k, v) }.apply() }
    }

    private fun declined(k: String) = store.get(k)?.toLongOrNull()?.let { it > now() } == true

    fun declineConnect(pkg: String) = store.put("$pkg:noConnect", (now() + DECLINE_FOR_MS).toString())
    fun declinedConnect(pkg: String) = declined("$pkg:noConnect")
    fun clearConnect(pkg: String) = store.put("$pkg:noConnect", null)

    fun declineDms(pkg: String) = store.put("$pkg:noDms", (now() + DECLINE_FOR_MS).toString())
    fun declinedDms(pkg: String) = declined("$pkg:noDms")
    fun clearDms(pkg: String) = store.put("$pkg:noDms", null)

    fun forget(pkg: String) { clearConnect(pkg); clearDms(pkg); store.put("$pkg:cert", null) }

    /**
     * Is this the same app that connected? Its certificate ([certs], null when it can't be read) against the one kept
     * when it connected. A connected app with none kept yet (connected before pins) is pinned now. A certificate that
     * Android says the app rotated to from the kept one is fine, and kept instead.
     */
    fun check(pkg: String, certs: Nip55Caller.Certs?, connected: Boolean): Boolean {
        if (certs == null || certs.current.isEmpty()) return true
        val kept = store.get("$pkg:cert")?.split(',')?.filter { it.isNotEmpty() }?.toSet()
        if (kept == null) { if (connected) pin(pkg, certs); return true }
        if (kept == certs.current) return true
        if (certs.current.size == 1 && kept.size == 1 && kept.first() in certs.history) { pin(pkg, certs); return true }
        return false
    }

    fun pin(pkg: String, certs: Nip55Caller.Certs?) {
        if (certs == null || certs.current.isEmpty()) return
        store.put("$pkg:cert", certs.current.sorted().joinToString(","))
    }

    companion object {
        /** How long a "no" holds before the app may ask again. */
        const val DECLINE_FOR_MS = 24 * 60 * 60 * 1000L
    }
}

/** Who is calling, as Android knows it (after Keep's nip55_caller.rs). */
object Nip55Caller {
    /** SHA-256 of the app's signing certificates: the ones it is signed with now, and (one signer) the ones it rotated from. */
    data class Certs(val current: Set<String>, val history: Set<String>)

    fun certs(pm: PackageManager, pkg: String): Certs? = try {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
        if (info == null) null else {
            fun digest(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
            if (info.hasMultipleSigners()) Certs(info.apkContentsSigners.map { digest(it.toByteArray()) }.toSet(), emptySet())
            else {
                val hist = info.signingCertificateHistory.map { digest(it.toByteArray()) }
                Certs(setOfNotNull(hist.lastOrNull()), hist.toSet())
            }
        }
    } catch (e: Exception) { ErrorLog.record("provider", e, "app" to pkg, "why" to "certificate unreadable"); null }

    /** Several apps share [uid]: which of them is asking can't be told, so none of them is answered. */
    fun sharedUid(pm: PackageManager, uid: Int): Boolean = (pm.getPackagesForUid(uid)?.size ?: 0) > 1

    fun uidOf(pm: PackageManager, pkg: String): Int? = try { pm.getApplicationInfo(pkg, 0).uid } catch (_: Exception) { null }
}

/**
 * Bounded background work for the provider: each app has at most one request being worked on at a time, the process
 * at most [global] at once, and no app waits more than [limitMs] for an answer. An answer that comes after that is
 * dropped and recorded as abandoned (the app was already answered without it).
 */
class Nip55Limits(private val limitMs: Long = LIMIT_MS, global: Int = GLOBAL_MAX) {
    sealed interface Outcome<out T> {
        data class Done<T>(val value: T) : Outcome<T>
        data object TimedOut : Outcome<Nothing>
    }

    private val perApp = ConcurrentHashMap<String, Semaphore>()
    private val all = Semaphore(global)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nip55-work").apply { isDaemon = true } }

    /** Runs [block] for [pkg] within the limits; what it throws is thrown here. */
    fun <T> run(pkg: String, type: String, block: () -> T): Outcome<T> {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs)
        fun left() = (until - System.nanoTime()).coerceAtLeast(0)
        val mine = perApp.getOrPut(pkg) { Semaphore(1) }
        if (!mine.tryAcquire(left(), TimeUnit.NANOSECONDS)) return timedOut(pkg, type, "waited for its earlier request")
        if (!all.tryAcquire(left(), TimeUnit.NANOSECONDS)) { mine.release(); return timedOut(pkg, type, "waited for other apps") }
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        val f = try {
            pool.submit<T> {
                try { block() } finally {
                    all.release(); mine.release()
                    if (abandoned.get()) ErrorLog.record("provider", null, "app" to pkg, "type" to type, "why" to "answer came too late, abandoned")
                }
            }
        } catch (e: Exception) { all.release(); mine.release(); throw e }
        return try { Outcome.Done(f.get(left(), TimeUnit.NANOSECONDS)) }
        catch (_: TimeoutException) { abandoned.set(true); timedOut(pkg, type, "took too long") }
        catch (e: ExecutionException) { throw e.cause ?: e }
    }

    private fun timedOut(pkg: String, type: String, why: String): Outcome<Nothing> {
        ErrorLog.record("provider", null, "app" to pkg, "type" to type, "why" to why)
        return Outcome.TimedOut
    }

    companion object {
        /** The longest an app waits for one answer. */
        const val LIMIT_MS = 30_000L
        /** Requests worked on at once, across all apps. */
        const val GLOBAL_MAX = 4
    }
}

/**
 * An app signing a great many things at once (more than [MAX] in [WINDOW_MS]) is paused, quietly: its signatures are
 * refused in the background and one quiet notification asks whether to let it ("Allow for 15 min") or not ("Stop", which
 * refuses its signing for [STOP_FOR_MS]). Only signing counts: decrypting, private zaps and its key don't.
 */
class Nip55Burst(private val now: () -> Long = System::currentTimeMillis) {
    enum class Verdict { SIGN, PAUSED, STOPPED }
    /** [count]: how many it has asked for since it was paused, for the notification. */
    data class Answer(val verdict: Verdict, val count: Int = 0)

    private class App {
        val times = ArrayDeque<Long>()
        var allowUntil = 0L
        var stopUntil = 0L
        /** Paused, waiting on the notification: how many it asked since, and when it last asked. */
        var paused = 0
        var pausedAt = 0L
    }
    private val apps = HashMap<String, App>()

    @Synchronized fun signing(pkg: String): Answer {
        val t = now()
        val a = apps.getOrPut(pkg) { App() }
        if (a.stopUntil > t) return Answer(Verdict.STOPPED)
        while (a.times.isNotEmpty() && a.times.first() <= t - WINDOW_MS) a.times.removeFirst()
        // A pause nobody answered ends once the app has been quiet for a window.
        if (a.paused > 0 && t - a.pausedAt > WINDOW_MS) a.paused = 0
        a.times.addLast(t)
        if (a.allowUntil > t) return Answer(Verdict.SIGN)
        if (a.paused > 0) { a.paused++; a.pausedAt = t; return Answer(Verdict.PAUSED, a.paused) }
        if (a.times.size > MAX) { a.paused = a.times.size; a.pausedAt = t; return Answer(Verdict.PAUSED, a.paused) }
        return Answer(Verdict.SIGN)
    }

    @Synchronized fun allow(pkg: String) { apps.getOrPut(pkg) { App() }.apply { allowUntil = now() + ALLOW_FOR_MS; stopUntil = 0; paused = 0; times.clear() } }
    @Synchronized fun stop(pkg: String) { apps.getOrPut(pkg) { App() }.apply { stopUntil = now() + STOP_FOR_MS; allowUntil = 0; paused = 0; times.clear() } }

    companion object {
        /** More signatures than this in [WINDOW_MS] from one app pauses it. */
        const val MAX = 50
        const val WINDOW_MS = 60_000L
        /** "Allow for 15 min". */
        const val ALLOW_FOR_MS = 15 * 60_000L
        /** "Stop": its signing is refused this long. */
        const val STOP_FOR_MS = 60 * 60_000L
    }
}
