package com.vibelight.app

import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Keeps one TCP session to the PC plugin alive and turns its commands into UI events.
 *
 * Endpoint order: the USB tunnel (`127.0.0.1`, created by `adb reverse` on the PC) first,
 * then every paired LAN endpoint. The loop reconnects forever with capped backoff; the PC
 * replays its last light state in `welcome`, so a reconnecting phone is never stale.
 *
 * Wire format: docs/PROTOCOL.md.
 */
class LightClient(
    private val prefs: Prefs,
    private val listener: Listener,
    private val battery: () -> Int? = { null },
) {

    enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED }
    enum class Transport { USB, LAN }

    data class Ask(
        val id: String,
        val title: String,
        val detail: String?,
        val options: List<Option>,
    ) {
        data class Option(val id: String, val label: String)
    }

    /** One task's band. [doneAt] is 0 while the task is still live. */
    data class Lane(val id: String, val state: LightState, val doneAt: Long)

    interface Listener {
        fun onConnection(state: ConnState, transport: Transport?, serverName: String?)
        fun onLight(state: LightState, message: String?)
        fun onLanes(lanes: List<Lane>)
        fun onAsk(ask: Ask)
        fun onTaskDone(message: String?)
    }

    @Volatile
    var lightState: LightState = LightState.IDLE
        private set

    @Volatile
    var connState: ConnState = ConnState.DISCONNECTED
        private set

    @Volatile
    var transport: Transport? = null
        private set

    @Volatile
    var serverName: String? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private var scope: CoroutineScope? = null

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var lastRecv = 0L

    private val writeLock = Any()

    private val pendingAsk = java.util.concurrent.atomic.AtomicReference<Ask?>(null)

    private val answered = LinkedHashMap<String, String?>()

    private val laneLock = Any()
    private val laneMap = LinkedHashMap<String, Lane>()

    /** True while the screen is driven by the single-colour `state` message. */
    private var lanesFromSingle = true

    fun start() {
        if (scope != null) return
        val s = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = s
        s.launch { loop() }
        s.launch { laneTicker() }
    }

    fun stop() {
        scope?.cancel()
        scope = null
        closeQuietly()
    }

    /** Called from the UI when the user taps an option, or dismisses the ask. */
    fun submitAnswer(id: String, option: String?, dismissed: Boolean) {
        rememberAnswer(id, option)
        val frame = answerFrame(id, option, dismissed)
        android.util.Log.d(TAG, "answer $frame")
        send(frame)
        // One retry: an adb-reverse tunnel can swallow a write while it is being
        // replaced, and the same answer twice is harmless for the PC.
        scope?.launch {
            delay(600)
            send(frame)
        }
        pendingAsk.set(null)
        if (lightState == LightState.ATTENTION) {
            // the agent almost certainly continues; the server corrects this if not
            setLocalState(LightState.WORKING, null)
        }
    }

    private fun answerFrame(id: String, option: String?, dismissed: Boolean): String {
        val o = JSONObject().put("t", "answer").put("id", id)
        if (option != null) o.put("option", option) else o.put("option", JSONObject.NULL)
        if (dismissed) o.put("dismissed", true)
        return o.toString()
    }

    /** Keep the last answer per question so a replayed `ask` is answered at once. */
    private fun rememberAnswer(id: String, option: String?) {
        synchronized(answered) {
            answered[id] = option
            while (answered.size > 16) {
                val oldest = answered.keys.firstOrNull() ?: break
                answered.remove(oldest)
            }
        }
    }

    private fun priorAnswer(id: String): Pair<Boolean, String?> {
        synchronized(answered) {
            if (!answered.containsKey(id)) return false to null
            return true to answered[id]
        }
    }

    /** Force a reconnect (used after pairing a new PC). */
    fun kick() {
        closeQuietly()
    }

    // ---------------------------------------------------------------- internals

    private fun candidates(): List<Endpoint> {
        val out = ArrayList<Endpoint>()
        if (prefs.usbEnabled) {
            out.add(
                Endpoint(
                    id = "usb",
                    name = "USB 直连",
                    host = "127.0.0.1",
                    port = Prefs.DEFAULT_PORT,
                    token = "",
                    usb = true,
                )
            )
        }
        out.addAll(prefs.endpoints)
        return out
    }

    private suspend fun loop() {
        var backoff = 1000L
        while (currentCoroutineContext().isActive) {
            val endpoints = candidates()
            if (endpoints.isEmpty()) {
                postConnection(ConnState.DISCONNECTED, null, null)
                delay(2000)
                continue
            }
            var established = false
            for (endpoint in endpoints) {
                if (!currentCoroutineContext().isActive) return
                postConnection(ConnState.CONNECTING, null, null)
                established = serve(endpoint)
                if (established) break
            }
            postConnection(ConnState.DISCONNECTED, null, null)
            if (established) {
                // it worked a moment ago: come back quickly
                delay(400)
                backoff = 1000L
            } else {
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(10_000L)
            }
        }
    }

    /** Returns true when the handshake succeeded (the session may still have dropped later). */
    private suspend fun serve(endpoint: Endpoint): Boolean {
        val sock = Socket()
        var established = false
        var heartbeatJob: Job? = null
        try {
            sock.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            sock.tcpNoDelay = true
            socket = sock
            lastRecv = System.currentTimeMillis()

            val out = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
            writer = out
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

            sendLine(out, hello(endpoint))

            val first = reader.readLine() ?: return false
            lastRecv = System.currentTimeMillis()
            val greeting = runCatching { JSONObject(first) }.getOrNull() ?: return false

            when (greeting.optString("t")) {
                "welcome" -> {
                    established = true
                    val name = greeting.optJSONObject("server")?.optString("name")?.ifBlank { null }
                    postConnection(
                        ConnState.CONNECTED,
                        if (endpoint.usb) Transport.USB else Transport.LAN,
                        name,
                    )
                    applyState(greeting.optString("state"), greeting.optString("message"))
                    heartbeatJob = scope?.launch { heartbeat(sock) }
                    sendLine(out, statusLine())
                }
                else -> {
                    // "denied" or anything unexpected: this endpoint is not usable
                    return false
                }
            }

            while (true) {
                val line = reader.readLine() ?: break
                lastRecv = System.currentTimeMillis()
                handleLine(line, out)
            }
        } catch (_: Throwable) {
            // connection refused, reset, timeout, close from the heartbeat: all mean "retry"
        } finally {
            heartbeatJob?.cancel()
            writer = null
            socket = null
            runCatching { sock.close() }
        }
        return established
    }

    private suspend fun heartbeat(sock: Socket) {
        while (currentCoroutineContext().isActive) {
            delay(STATUS_INTERVAL_MS)
            send(statusLine())
            if (System.currentTimeMillis() - lastRecv > SILENCE_TIMEOUT_MS) {
                runCatching { sock.close() }
                return
            }
        }
    }

    private fun handleLine(line: String, out: BufferedWriter) {
        val obj = runCatching { JSONObject(line) }.getOrNull() ?: run {
            android.util.Log.w(TAG, "rx unparsable: ${line.take(120)}")
            return
        }
        val type = obj.optString("t")
        if (type == "ping") return
        android.util.Log.d(TAG, "rx $type: ${line.take(200)}")
        when (type) {
            "ping" -> sendLine(
                out,
                JSONObject().put("t", "pong").put("ts", obj.optLong("ts")).toString(),
            )
            "state" -> applyState(obj.optString("state"), obj.optString("message"))
            "lanes" -> applyLanes(obj)
            "ask" -> {
                val ask = parseAsk(obj) ?: return
                val (seen, option) = priorAnswer(ask.id)
                if (seen) {
                    // the PC replayed a question we already answered (reconnect)
                    send(answerFrame(ask.id, option, option == null))
                    return
                }
                pendingAsk.set(ask)
                postLight(LightState.ATTENTION, ask.title)
                main.post { listener.onAsk(ask) }
            }
            "notify" -> {
                val kind = obj.optString("kind", "task_done")
                val message = obj.optString("message").ifBlank { null }
                if (kind == "task_done") {
                    postLight(LightState.IDLE, message)
                    main.post { listener.onTaskDone(message) }
                }
            }
        }
    }

    private fun parseAsk(obj: JSONObject): Ask? {
        val id = obj.optString("id").ifBlank { return null }
        val title = obj.optString("title").ifBlank { "需要确认" }
        val detail = obj.optString("detail").ifBlank { null }
        val options = ArrayList<Ask.Option>()
        val arr: JSONArray? = obj.optJSONArray("options")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val oid = o.optString("id").ifBlank { "o$i" }
                options.add(Ask.Option(oid, o.optString("label").ifBlank { oid }))
            }
        }
        return Ask(id, title, detail, options)
    }

    private fun applyState(rawState: String?, rawMessage: String?) {
        val message = rawMessage?.ifBlank { null }
        val state = LightState.fromWire(rawState)
        // the single-lane form is authoritative: it replaces whatever was on screen
        applyLaneUpdate(listOf("default" to state), retainMissing = false, single = true)
        setLocalState(state, message)
    }

    /**
     * Multi-task form: one band per lane. Lanes that leave the list are finished tasks,
     * so their band turns green and stays for [DONE_RETENTION_MS] before disappearing.
     */
    private fun applyLanes(obj: JSONObject) {
        val array = obj.optJSONArray("lanes") ?: return
        val entries = ArrayList<Pair<String, LightState>>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id").ifBlank { "lane-$i" }
            entries.add(id to LightState.fromWire(item.optString("state")))
        }
        applyLaneUpdate(entries, retainMissing = true, single = false)
    }

    private fun applyLaneUpdate(
        entries: List<Pair<String, LightState>>,
        retainMissing: Boolean,
        single: Boolean,
    ) {
        val now = System.currentTimeMillis()
        synchronized(laneLock) {
            // Switching between one-lamp mode and band mode starts from a clean slate:
            // otherwise the sentinel lane would linger as a "finished task" band.
            if (single || lanesFromSingle) laneMap.clear()
            lanesFromSingle = single
            val incoming = HashSet<String>(entries.size * 2)
            for ((id, state) in entries) {
                incoming.add(id)
                val previous = laneMap[id]
                if (state == LightState.DONE) {
                    val doneAt = previous?.doneAt?.takeIf { it > 0 } ?: now
                    laneMap[id] = Lane(id, LightState.DONE, doneAt)
                } else {
                    laneMap[id] = Lane(id, state, 0L)
                }
            }
            for ((id, lane) in laneMap.entries.toList()) {
                if (incoming.contains(id)) continue
                if (retainMissing) {
                    if (lane.state == LightState.DONE) continue // still counting down
                    laneMap[id] = Lane(id, LightState.DONE, now)
                } else {
                    laneMap.remove(id)
                }
            }
            pruneLocked(now)
        }
        publishLanes()
    }

    private fun pruneLocked(now: Long) {
        val iterator = laneMap.entries.iterator()
        while (iterator.hasNext()) {
            val lane = iterator.next().value
            if (lane.state == LightState.DONE && now - lane.doneAt > DONE_RETENTION_MS) {
                iterator.remove()
            }
        }
    }

    private fun publishLanes() {
        val snapshot = synchronized(laneLock) { laneMap.values.toList() }
        main.post { listener.onLanes(snapshot) }
    }

    /** Expires finished bands even while no PC message arrives. */
    private suspend fun laneTicker() {
        while (currentCoroutineContext().isActive) {
            delay(1000)
            val dropped = synchronized(laneLock) {
                val before = laneMap.size
                pruneLocked(System.currentTimeMillis())
                laneMap.size != before
            }
            if (dropped) publishLanes()
        }
    }

    private fun setLocalState(state: LightState, message: String?) {
        lightState = state
        postLight(state, message)
    }

    private fun postLight(state: LightState, message: String?) {
        main.post { listener.onLight(state, message) }
    }

    private fun postConnection(state: ConnState, transport: Transport?, name: String?) {
        connState = state
        this.transport = transport
        serverName = name
        main.post { listener.onConnection(state, transport, name) }
    }

    private fun hello(endpoint: Endpoint): String = JSONObject().apply {
        put("t", "hello")
        put("v", 1)
        put("token", endpoint.token)
        put(
            "device",
            JSONObject()
                .put("name", Build.MODEL)
                .put("model", Build.MANUFACTURER + " " + Build.MODEL)
                .put("android", Build.VERSION.RELEASE)
        )
    }.toString()

    private fun statusLine(): String = JSONObject().apply {
        put("t", "status")
        put("connected", true)
        put("state", lightState.wire)
        battery()?.let { put("battery", it) }
    }.toString()

    private fun send(payload: String) {
        val w = writer
        val sock = socket
        if (w == null || sock == null) {
            android.util.Log.w(TAG, "tx dropped, no session: $payload")
            return
        }
        android.util.Log.d(TAG, "tx $payload")
        runCatching {
            synchronized(writeLock) {
                w.write(payload)
                w.write("\n")
                w.flush()
            }
        }.onFailure { runCatching { sock.close() } }
    }

    private fun sendLine(out: BufferedWriter, payload: String) {
        synchronized(writeLock) {
            out.write(payload)
            out.write("\n")
            out.flush()
        }
    }

    private fun closeQuietly() {
        runCatching { socket?.close() }
        writer = null
        socket = null
    }

    companion object {
        private const val TAG = "VibeLight"
        private const val CONNECT_TIMEOUT_MS = 3_500
        private const val STATUS_INTERVAL_MS = 15_000L
        private const val SILENCE_TIMEOUT_MS = 35_000L

        /** How long a finished task keeps its band on screen. */
        const val DONE_RETENTION_MS = 10 * 60 * 1000L
    }
}
