package cc.aaro.cosign.web

import cc.aaro.cosign.Phone

/**
 * Signing a web pane's site in to [phone]'s account. The pane's own sheet (SitePrompt) already asked, named after the
 * WebView's verified origin, so the signer is told to sign it in directly (Phone.connectSite): no sign-in card of its
 * own, and no intent to MainActivity (whose sign-in handling sends Marble to the back).
 */
object SiteSignIn {
    /**
     * Sign [origin] in with the nostrconnect [code] its page showed. [pick] "new": a site new to this account gets an
     * account of its own; otherwise the main account (SiteChoice). [lists], [dms]: the prompt's switches ("Read your
     * private lists", "Read and send DMs"), kept with the sign-in.
     */
    fun connect(phone: Phone, origin: String, code: String, pick: String? = null, lists: Boolean = false, dms: Boolean = false) {
        if (!phone.isMember) return phone.showError("Set up your account before signing in to a site.")
        val label = WebRules.label(origin)
        val client = WebRules.clientOf(code)
        // One live pane sign-in per origin: only a sign-in this pane made on this phone, for this account, ends now (the
        // page asked again, so it lost it). Nothing else is touched: not a sign-in by code made anywhere else, not an
        // app's (PaneGrants keeps the record).
        val grants = PaneGrants.of(cc.aaro.cosign.CosignApp.instance)
        for (old in grants.toReplace(phone.slot, label, phone.ui.value.sites, client)) { phone.removeSite(old); grants.forget(phone.slot, label, old.pk) }
        phone.connectSite(WebRules.namedFor(code, origin), pick, lists, dms)
        grants.record(phone.slot, label, client)
    }
}

/**
 * The sign-ins the web pane made on this phone: per account (slot) and site, the site keys it connected. A new pane
 * sign-in for a site replaces only these, so a sign-in you made anywhere else (by code in a browser, on another phone,
 * the extension) is never ended by the pane. Kept on this phone only.
 */
class PaneGrants(private val get: (String) -> String?, private val put: (String, String?) -> Unit) {
    private fun key(slot: String, label: String) = "$slot|$label"
    /** The site keys the pane signed [label] in with, for this account (lower case). */
    fun of(slot: String, label: String) = read(slot, label)
    private fun read(slot: String, label: String) = get(key(slot, label))?.split(',')?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()

    @Synchronized fun record(slot: String, label: String, pk: String) {
        put(key(slot, label), (read(slot, label) + pk.lowercase()).joinToString(","))
    }

    @Synchronized fun forget(slot: String, label: String, pk: String) {
        val left = read(slot, label) - pk.lowercase()
        put(key(slot, label), left.takeIf { it.isNotEmpty() }?.joinToString(","))
    }

    /** The sign-ins a new pane sign-in for [label] with [client] ends: the pane's own earlier ones still listed. */
    @Synchronized fun toReplace(slot: String, label: String, sites: List<cc.aaro.cosign.Site>, client: String): List<cc.aaro.cosign.Site> {
        val mine = read(slot, label)
        return sites.filter { it.pk.lowercase() in mine && it.origin == label && it.parent == null && it.pk.lowercase() != client.lowercase() }
    }

    companion object {
        @Volatile private var made: PaneGrants? = null
        fun of(context: android.content.Context): PaneGrants = made ?: synchronized(this) {
            made ?: context.getSharedPreferences("web-pane-grants", android.content.Context.MODE_PRIVATE).let { p ->
                PaneGrants({ p.getString(it, null) }, { k, v -> p.edit().apply { if (v == null) remove(k) else putString(k, v) }.apply() })
            }.also { made = it }
        }
    }
}
