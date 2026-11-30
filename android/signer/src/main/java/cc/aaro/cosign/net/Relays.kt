package cc.aaro.cosign.net

import cc.aaro.qrst.core.Event
import cc.aaro.qrst.core.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The signer process's own small relay client: one REQ answered, or one event sent, then the sockets close. Your lists,
 * the login-page pointer, Undo. One OkHttp client for all of it, so its threads and connections are shared and kept,
 * not made again for every call. The app's reader stays out of the signer.
 */
object Relays {
    /** Also for the signer's plain HTTP to relays (NIP-11, NIP-86): the same threads and connections. */
    val client: OkHttpClient = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).build()
    private val later = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relays-close").apply { isDaemon = true } }

    /**
     * One REQ ([filter], JSON) to each of [relays], until each says it has sent all (or [seconds] pass): every event that
     * came, once each. [perRelay] gets what each relay that answered (sent EOSE) had. [log] hears a relay that failed.
     */
    fun query(relays: List<String>, filter: String, seconds: Long = 6, perRelay: MutableMap<String, List<Event>>? = null, log: ((String) -> Unit)? = null): List<Event> {
        val got = ConcurrentHashMap<String, Event>()
        val done = CountDownLatch(relays.size)
        val sockets = mutableListOf<WebSocket>()
        for (url in relays) try {
            val over = AtomicBoolean(false)
            val mine = java.util.Collections.synchronizedList(mutableListOf<Event>())
            fun finish(ws: WebSocket?) { if (over.compareAndSet(false, true)) { done.countDown(); ws?.close(1000, null) } }
            sockets += client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { ws.send("[\"REQ\",\"lists\",$filter]") }
                override fun onMessage(ws: WebSocket, text: String) {
                    val m = try { Json.parse(text) as? List<*> } catch (_: Exception) { null } ?: return
                    when (m.getOrNull(0)) {
                        "EVENT" -> Event.fromMap(m.getOrNull(2))?.let { got.putIfAbsent(it.id, it); mine.add(it) }
                        "EOSE" -> { perRelay?.put(url, mine.toList()); finish(ws) }
                        "CLOSED" -> finish(ws)
                    }
                }
                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { if (!over.get()) log?.invoke("query $url failed: $t"); finish(null) }
                override fun onClosed(ws: WebSocket, code: Int, reason: String) = finish(null)
            })
        } catch (_: Exception) { done.countDown() }
        done.await(seconds, TimeUnit.SECONDS)
        // The ones that never answered are let go now; the rest closed themselves.
        for (ws in sockets) ws.cancel()
        return got.values.toList()
    }

    /** Send [e] to each of [relays]. Returns at the first OK, or after 6 seconds; the sockets close 10 seconds on. */
    fun publish(e: Event, relays: List<String>) {
        val done = CountDownLatch(1)
        val sockets = mutableListOf<WebSocket>()
        for (url in relays) try {
            sockets += client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { ws.send("[\"EVENT\",${e.toJson()}]") }
                override fun onMessage(ws: WebSocket, text: String) { if (text.startsWith("[\"OK\"")) { done.countDown(); ws.close(1000, null) } }
            })
        } catch (_: Exception) { }
        done.await(6, TimeUnit.SECONDS)
        later.schedule({ for (ws in sockets) ws.cancel() }, 10, TimeUnit.SECONDS)
    }
}
