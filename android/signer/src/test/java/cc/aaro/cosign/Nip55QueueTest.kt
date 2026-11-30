package cc.aaro.cosign

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sheet's requests in turn (Nip55Queue): each answer goes to the request it is for, and all go back together. */
class Nip55QueueTest {
    private fun req(id: String, type: String = "sign_event", pkg: String = "com.app") = Nip55Req(type, "{}", "", null, id, pkg, "App")

    private val started = mutableListOf<Nip55Req>()
    private var finished: List<Map<String, Any>>? = null
    private val queue = Nip55Queue(start = { started += it }, toPage = { _, _ -> }, finish = { finished = it })

    @Test fun waitsInTurnAndAnswersEachWithItsId() {
        val a = req("a"); val b = req("b")
        queue.add(a); queue.add(b)
        assertEquals(listOf(a), started)
        assertTrue(queue.answer(a, mapOf("result" to "sigA")))
        assertEquals(listOf(a, b), started)
        assertNull(finished)
        assertTrue(queue.answer(b, mapOf("result" to "sigB")))
        assertEquals(listOf(mapOf("id" to "a", "result" to "sigA"), mapOf("id" to "b", "result" to "sigB")), finished)
        val results = JSONArray(Nip55Request.replyExtras(finished!!)["results"] as String)
        assertEquals("a", results.getJSONObject(0).getString("id"))
        assertEquals("sigB", results.getJSONObject(1).getString("result"))
    }

    @Test fun oneAnswerGoesBackAsItsOwnExtras() {
        val a = req("a")
        queue.add(a)
        queue.answer(a, mapOf("result" to "sig", "signature" to "sig"))
        assertEquals(mapOf("id" to "a", "result" to "sig", "signature" to "sig"), Nip55Request.replyExtras(finished!!))
    }

    @Test fun rejectTurnsDownTheLikeOnesWaiting() {
        val a = req("a", "nip44_decrypt"); val b = req("b", "nip04_decrypt"); val c = req("c", "sign_event"); val d = req("d", "nip44_decrypt", pkg = "other")
        listOf(a, b, c, d).forEach(queue::add)
        queue.reject(a) { it.pkg == a.pkg && it.type.startsWith("nip") }
        assertEquals(listOf(a, c), started)
        queue.answer(c, mapOf("result" to "sigC"))
        queue.answer(d, mapOf("result" to "plain"))
        assertEquals(listOf("a", "b", "c", "d"), finished!!.map { it["id"] })
        assertEquals(true, finished!![0]["rejected"]); assertEquals(true, finished!![1]["rejected"])
    }

    /**
     * Back while A was being signed with the box: A is rejected and B comes up. A's signature, when it arrives, must not
     * be filed under B's id, and A must not be answered twice.
     */
    @Test fun lateResultForAnAnsweredRequestIsDropped() {
        val a = req("a"); val b = req("b")
        queue.add(a); queue.add(b)
        queue.reject(a) { false }
        assertEquals(b, queue.current)
        assertFalse(queue.live(a))
        assertFalse(queue.answer(a, mapOf("result" to "sigA")))   // the worker comes back late
        assertTrue(queue.live(b))
        queue.answer(b, mapOf("result" to "sigB"))
        assertEquals(listOf(mapOf("id" to "a", "rejected" to true), mapOf("id" to "b", "result" to "sigB")), finished)
    }
}
