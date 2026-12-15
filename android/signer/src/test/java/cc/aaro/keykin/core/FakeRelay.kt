package cc.aaro.keykin.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * A Nostr relay small enough for a unit test, over a real WebSocket on 127.0.0.1: it keeps every event it is
 * given, answers a REQ with the stored ones at or after its `since` (then EOSE), and passes new ones to open
 * subscriptions whose filter (since, kinds, authors, #p) it matches. Enough to see what the site signer asks for,
 * sends and misses. [forward]: what a client publishes is also stored and passed on, as a real relay does, so a
 * site and the signer can talk through it (Nip46RoundTripSmokeTest).
 */
class FakeRelay(private val forward: Boolean = false, port: Int = 0) : AutoCloseable {
    private val server = ServerSocket(port, 50, InetAddress.getLoopbackAddress())
    val url = "ws://127.0.0.1:${server.localPort}"
    /** Every REQ filter received. */
    val reqs = LinkedBlockingQueue<JSONObject>()
    /** Every EVENT a client published. */
    val published = LinkedBlockingQueue<JSONObject>()
    val stored = CopyOnWriteArrayList<JSONObject>()
    val connects = AtomicInteger()
    private val live = CopyOnWriteArrayList<Conn>()
    @Volatile private var closed = false

    private inner class Conn(val s: Socket) {
        val out: OutputStream = s.getOutputStream()
        @Volatile var sub: Pair<String, JSONObject>? = null
        @Synchronized fun send(text: String) = try { frame(out, 1, text.toByteArray()) } catch (_: Exception) { }
    }

    init { Thread { while (!closed) { val s = try { server.accept() } catch (_: Exception) { break }; Thread { serve(s) }.apply { isDaemon = true }.start() } }.apply { isDaemon = true }.start() }

    /** Live connections right now. */
    fun open() = live.size
    /** Drops every connection, as a relay going away does. */
    fun dropAll() { live.forEach { try { it.s.close() } catch (_: Exception) { } }; live.clear() }
    /** Stores [ev] and passes it to open subscriptions. */
    fun publish(ev: JSONObject) { stored += ev; live.forEach { c -> c.sub?.let { (id, f) -> if (matches(f, ev)) c.send(JSONArray().put("EVENT").put(id).put(ev).toString()) } } }
    override fun close() { closed = true; dropAll(); try { server.close() } catch (_: Exception) { } }

    private fun serve(s: Socket) {
        try {
            val inp = DataInputStream(s.getInputStream())
            var key: String? = null
            while (true) { val line = readLine(inp); if (line.isEmpty()) break; if (line.lowercase().startsWith("sec-websocket-key:")) key = line.substringAfter(':').trim() }
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            val c = Conn(s); live += c; connects.incrementAndGet()
            while (true) {
                val b0 = inp.readUnsignedByte(); val b1 = inp.readUnsignedByte()
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = inp.readUnsignedShort().toLong() else if (len == 127L) len = inp.readLong()
                val mask = if (b1 and 0x80 != 0) ByteArray(4).also { inp.readFully(it) } else null
                val data = ByteArray(len.toInt()).also { inp.readFully(it) }
                if (mask != null) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                when (b0 and 0x0f) {
                    1 -> onText(c, String(data))
                    8 -> { synchronized(c) { frame(c.out, 8, data) }; break }
                    9 -> synchronized(c) { frame(c.out, 10, data) }
                }
            }
        } catch (_: Exception) { }
        live.removeIf { it.s === s }
        try { s.close() } catch (_: Exception) { }
    }

    private fun onText(c: Conn, text: String) {
        val m = JSONArray(text)
        when (m.getString(0)) {
            "REQ" -> {
                val f = m.getJSONObject(2); reqs += f
                c.sub = m.getString(1) to f
                for (ev in stored) if (matches(f, ev)) c.send(JSONArray().put("EVENT").put(m.getString(1)).put(ev).toString())
                c.send(JSONArray().put("EOSE").put(m.getString(1)).toString())
            }
            "EVENT" -> { val ev = m.getJSONObject(1); published += ev; c.send(JSONArray().put("OK").put(ev.getString("id")).put(true).put("").toString()); if (forward) publish(ev) }
        }
    }

    private fun matches(f: JSONObject, ev: JSONObject): Boolean {
        fun any(a: JSONArray?, ok: (String) -> Boolean) = a == null || (0 until a.length()).any { ok(a.get(it).toString()) }
        if (ev.getLong("created_at") < f.optLong("since", 0)) return false
        if (!any(f.optJSONArray("kinds")) { it == ev.optInt("kind").toString() }) return false
        if (!any(f.optJSONArray("authors")) { it == ev.optString("pubkey") }) return false
        val tags = ev.optJSONArray("tags") ?: JSONArray()
        val ps = (0 until tags.length()).mapNotNull { tags.optJSONArray(it)?.takeIf { t -> t.optString(0) == "p" }?.optString(1) }
        return any(f.optJSONArray("#p")) { it in ps }
    }

    private fun readLine(inp: DataInputStream): String {
        val b = StringBuilder()
        while (true) { val ch = inp.readUnsignedByte(); if (ch == '\n'.code) break; if (ch != '\r'.code) b.append(ch.toChar()) }
        return b.toString()
    }
    private fun frame(out: OutputStream, op: Int, data: ByteArray) {
        out.write(0x80 or op)
        when { data.size < 126 -> out.write(data.size); data.size < 65536 -> { out.write(126); out.write(data.size ushr 8); out.write(data.size and 0xff) }
            else -> { out.write(127); for (i in 7 downTo 0) out.write(((data.size.toLong() ushr (8 * i)) and 0xff).toInt()) } }
        out.write(data); out.flush()
    }
}
