package cc.aaro.cosign

import cc.aaro.qrst.core.Event
import cc.aaro.qrst.core.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * search/vectors.json: search's rules, shared with Marble Web (tools/search-vectors.test.mjs reads the same file).
 * Both must give the answers written there.
 */
class SearchVectorsTest {
    private val v = Json.parse(javaClass.getResource("/search/vectors.json")!!.readText()) as Map<*, *>
    private fun cases(part: String) = ((v[part] as Map<*, *>)["cases"] as List<*>).map { it as Map<*, *> }
    private fun pk(s: Any?) = (s as String).padEnd(64, '0')

    @Test fun words() {
        for (c in cases("words")) {
            val q = c["q"] as String
            val tags = ((c["tags"] as? List<*>).orEmpty().map { t -> (t as List<*>).map { it as String } }) +
                listOfNotNull((c["title"] as? String)?.let { listOf("title", it) }, (c["summary"] as? String)?.let { listOf("summary", it) })
            val e = Event("a".repeat(64), 1, 1, tags, c["text"] as String)
            val what = "\"$q\" in \"${c["text"]}\""
            assertEquals("every word: $what", c["all"], Words.has(Words.of(e), q, all = true))
            assertEquals("every word (mentions): $what", c["all"], SearchRank.mentions(e, q))
            (c["any"] as? Boolean)?.let { assertEquals("any word: $what", it, Words.has(Words.of(e), q, all = false)) }
        }
    }

    private fun people(c: Map<*, *>): Pair<List<Person>, Map<String, Hit>> {
        val ps = (c["people"] as List<*>).map { it as Map<*, *> }
        val persons = ps.map { Person(pk(it["pk"]), it["name"] as String?, null, it["about"] as String?, it["nip05"] as String?, 0) }
        val hits = ps.mapIndexed { i, m ->
            val p = persons[i]
            p.pubkey to Hit(p.pubkey, p.name, i, follow = m["follow"] == true, followers = (m["followers"] as? Number)?.toLong(),
                nip05 = if (m["verified"] == true) Nip05.Check.OK else Nip05.Check.NONE, bare = Hit.bare(p))
        }.toMap()
        return persons to hits
    }

    @Test fun people() {
        for (c in cases("people")) {
            val q = c["q"] as String
            val (persons, hits) = people(c)
            // As SearchRun.add: bridged copies stay out, unless you follow them.
            val shown = persons.filter { hits[it.pubkey]!!.follow || !SearchRank.bridged(it) }.map { hits[it.pubkey]!! }
            val order = SearchRank.sort(shown, q).map { it.pubkey }
            (c["dropped"] as? List<*>)?.forEach { assertFalse("\"$q\": $it isn't shown", pk(it) in order) }
            (c["before"] as? List<*>)?.forEach { pair ->
                val (a, b) = (pair as List<*>).map { pk(it) }
                assertTrue("\"$q\": ${pair[0]} before ${pair[1]} in $order", order.indexOf(a) in 0 until order.indexOf(b))
            }
        }
    }

    @Test fun from() {
        for (c in cases("from")) {
            val (persons, hits) = people(c)
            assertEquals("from:${c["name"]}", c["author"]?.let { pk(it) }, AuthorQuery.pick(c["name"] as String, "", persons, hits)?.author)
        }
    }
}
