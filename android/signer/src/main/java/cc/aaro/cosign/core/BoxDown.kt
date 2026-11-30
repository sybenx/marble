package cc.aaro.cosign.core

import cc.aaro.keykin.core.KeykinException

/**
 * When the box can't be reached and this phone still keeps the whole key (brought in, and not forgotten), the phone
 * does the job alone, as it did before the box (tier 1), instead of failing. Only for the box being away: off, no
 * network, timed out, or something in the way that answers with no Keykin reply. Anything the box *said* (a Yes it
 * wants, a fingerprint, a revoked site, this phone blocked) stands, and nothing is done here.
 *
 * What the box would have asked about is asked here too: every signature goes through this phone's own rules first
 * ([Policy], in Signer.signChecked), the same rules the box keeps.
 */
object BoxDown {
    /** [e], from a request to the box, means the box wasn't reached: no answer at all, or an answer that isn't one. */
    fun unreachable(e: Throwable): Boolean = (e as? KeykinException)?.code == "no_box" || e is java.io.IOException || e is org.json.JSONException

    /**
     * [box]'s answer; if the box can't be reached, the answer of what [whole] gives, when it gives one (the whole key is
     * on this phone). [whole] is asked only then. The box's own failure is thrown otherwise, as it came. [away] hears
     * each time the whole key stood in.
     */
    fun <T> orWhole(box: () -> T, whole: () -> (() -> T)?, away: (Throwable) -> Unit = {}): T = try { box() } catch (e: Exception) {
        if (!unreachable(e)) throw e
        val f = whole() ?: throw e
        away(e)
        f()
    }
}
