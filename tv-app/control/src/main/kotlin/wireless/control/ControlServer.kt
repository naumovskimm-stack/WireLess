package wireless.control

import wireless.usb.DeviceManager
import wireless.usb.DeviceView
import wireless.usb.RenameAnswer
import wireless.usb.SwitchAnswer
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

const val CONTROL_PORT = 47320

/** Protocol time limits in milliseconds; tests shorten them. */
data class Timing(
    val hello: Long = 5_000,
    val unpaired: Long = 10_000,
    val ping: Long = 5_000,
    val silence: Long = 15_000,
    val pairing: Long = 120_000,
    val detach: Long = 5_000,
    val linger: Long = 15_000,
    val tick: Long = 500,
)

interface ControlListener {
    /** The pairing screen or the connection to the PC changed. */
    fun changed() {}

    /** Close all data sessions. */
    fun dropSessions()
}

private const val MAX_UNPAIRED = 4
private const val MAX_FAILURES = 3

private fun now() = System.nanoTime() / 1_000_000

/**
 * The TV's control channel: TLS, pairing and device messages.
 *
 * Lock order is the device manager's lock, then [lock]; the manager is never called while [lock] is held.
 */
class ControlServer(
    port: Int,
    private val identity: Identity,
    private val tvId: String,
    private val tvName: String,
    private val appVersion: String,
    private val store: PairedStore,
    private val manager: DeviceManager,
    private val listener: ControlListener,
    private val log: (String) -> Unit = {},
    private val timing: Timing = Timing(),
) : AutoCloseable {
    private inner class Connection(val raw: Socket) {
        val address: InetAddress = raw.inetAddress
        val accepted = now()
        @Volatile var lastFrame = accepted
        @Volatile var helloDone = false
        @Volatile var paired = false
        var counted = true // among the unpaired
        var fingerprint: ByteArray = ByteArray(0)
        var name = ""
        var id = ""
        var lastPing = accepted
        /** Frames to write; an empty one ends the stream. */
        val outbox = LinkedBlockingQueue<ByteArray>(256)
        var closed = false

        fun send(type: String, vararg fields: Pair<String, Any?>) {
            if (!outbox.offer(frame(type, *fields))) close() // the peer stopped reading
        }

        /** Sends what is queued, then ends the connection. */
        fun finish() {
            outbox.offer(ByteArray(0))
            schedule(2_000) { close() }
        }

        /** Closes the plain socket: closing TLS could wait for a stuck write. */
        fun close() {
            runCatching { raw.close() }
        }
    }

    private class Attempt(val connection: Connection, val commit: ByteArray, val tvNonce: ByteArray) {
        var code: String? = null
        var confirmed = false
    }

    private val lock = Any()
    private val server = ServerSocket(port)
    private val connections = mutableSetOf<Connection>()
    private val random = SecureRandom()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    val port: Int get() = server.localPort

    private var current: Connection? = null
    private var lastAddress: InetAddress? = null
    private var linger: ScheduledFuture<*>? = null

    private var openUntil = 0L
    private var failures = 0
    private var attempt: Attempt? = null

    private var rev = 0
    private var last = emptyMap<String, DeviceView>()
    private var nextId = 0
    private val detaching = HashMap<Int, Pair<Connection, () -> Unit>>()

    /** The only address the data listener may serve. */
    val peer: InetAddress? get() = synchronized(lock) { current?.address }

    private val acceptor = thread(name = "control-accept") {
        while (!server.isClosed) {
            var accepted = false
            try {
                val socket = server.accept()
                accepted = true
                accept(socket)
            } catch (e: Exception) {
                if (!server.isClosed) {
                    log("control accept failed: ${e.javaClass.simpleName}")
                    // An error that stays, such as no free file handles, must not spin the processor.
                    if (!accepted) Thread.sleep(500)
                }
            }
        }
    }

    init {
        // A repeating task that throws is silently never run again.
        val safeTick = Runnable {
            try {
                tick()
            } catch (e: Exception) {
                log("control: timer failed: ${e.javaClass.simpleName}")
            }
        }
        timer.scheduleWithFixedDelay(safeTick, timing.tick, timing.tick, TimeUnit.MILLISECONDS)
    }

    private fun schedule(delayMs: Long, task: () -> Unit): ScheduledFuture<*>? =
        try {
            timer.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null // stopping
        }

    private fun accept(raw: Socket) {
        val connection = synchronized(lock) {
            if (connections.count { it.counted } >= MAX_UNPAIRED) null else Connection(raw).also { connections += it }
        }
        if (connection == null) {
            log("control: refused, too many unknown connections")
            return raw.close()
        }
        thread(name = "control-read") { serve(connection) }
    }

    private fun serve(connection: Connection) {
        var writer: Thread? = null
        try {
            connection.raw.tcpNoDelay = true
            val tls = serverHandshake(connection.raw, identity)
            val certificate = tls.session.peerCertificates.first().encoded
            connection.fingerprint = sha256(certificate)
            synchronized(lock) {
                connection.paired = store.paired?.fingerprint == connection.fingerprint.toHex()
                if (connection.paired) connection.counted = false
            }
            writer = thread(name = "control-write") {
                try {
                    val output = tls.outputStream
                    while (true) {
                        val next = connection.outbox.take()
                        if (next.isEmpty()) break
                        output.write(next)
                        output.flush()
                    }
                    connection.raw.shutdownOutput()
                } catch (_: InterruptedException) {
                } catch (_: Exception) {
                    connection.close()
                }
            }
            connection.send(
                "hello", "v" to VERSION, "device_id" to tvId, "name" to tvName,
                "app_version" to appVersion, "paired" to connection.paired,
            )
            val input = DataInputStream(tls.inputStream)
            var open = true
            while (open) {
                val message = readMessage(input, if (connection.paired) MAX_FRAME else MAX_UNPAIRED_FRAME)
                connection.lastFrame = now()
                open = handle(connection, message)
            }
            // Keep reading until the peer closes, so that the last reply is not lost.
            while (input.read() >= 0) {}
        } catch (e: Exception) {
            // Anything uncaught here would end the whole app. Keystore and certificate code can throw
            // unchecked exceptions for an unknown peer, so only the type is logged.
            if (!connection.closed) log("control: ${connection.address.hostAddress} ${e.javaClass.simpleName}")
        } finally {
            writer?.interrupt()
            connection.close()
            writer?.join()
            gone(connection)
        }
    }

    /** False when the connection is to end. */
    private fun handle(connection: Connection, message: Message): Boolean {
        if (!connection.helloDone) {
            if (message.type != "hello") return false
            if (message.int("v") != VERSION) {
                connection.send("error", "code" to "version", "message" to "protocol version $VERSION is needed")
                connection.finish()
                return false
            }
            connection.id = message.string("device_id").orEmpty().take(64)
            connection.name = message.string("name").orEmpty().filterNot(Char::isISOControl).take(64)
            connection.helloDone = true
            if (connection.paired) activate(connection)
            return true
        }
        return when (message.type) {
            "hello", "pong" -> true
            "ping" -> true.also { connection.send("pong") }
            "pair_request", "pair_reveal", "pair_confirm" -> pair(connection, message)
            else -> if (connection.paired) {
                command(connection, message)
                true
            } else {
                connection.send("error", "re" to message.int("id"), "code" to "not_paired", "message" to "pair first")
                connection.finish()
                false
            }
        }
    }

    private fun command(connection: Connection, message: Message) {
        if (synchronized(lock) { current !== connection }) return
        when (message.type) {
            "attach_result" -> {
                val busid = message.string("busid") ?: return
                manager.attachResult(busid, message.bool("ok") ?: return, message.string("reason"))
            }
            "detach_result" -> message.int("re")?.let { finishDetach(it, connection) }
            "set_enabled" -> {
                val id = message.int("id") ?: return
                val key = message.string("key")
                val busid = message.string("busid")
                val enabled = message.bool("enabled")
                if (key == null || busid == null || enabled == null) {
                    answerSwitch(connection, id, false, SwitchAnswer.Unknown)
                } else {
                    manager.setDevice(key, busid, enabled) { answer -> answerSwitch(connection, id, enabled, answer) }
                }
            }
            "set_name" -> {
                val id = message.int("id") ?: return
                val name = message.string("name")
                if (name == null && !message.isNull("name")) {
                    connection.send("error", "re" to id, "code" to "bad_name", "message" to "no name")
                    return
                }
                val key = message.string("key")
                val busid = message.string("busid")
                if (key == null || busid == null) {
                    answerRename(connection, id, RenameAnswer.Unknown)
                } else {
                    manager.setName(key, busid, name) { answer -> answerRename(connection, id, answer) }
                }
            }
            "set_rumble" -> {
                val id = message.int("id") ?: return
                val key = message.string("key")
                val busid = message.string("busid")
                val on = message.bool("on")
                if (key == null || busid == null || on == null) {
                    answerRename(connection, id, RenameAnswer.Unknown)
                } else {
                    manager.setRumble(key, busid, on) { answer -> answerRename(connection, id, answer, "cannot_rumble") }
                }
            }
            "error" -> log("control: PC reports ${message.string("code")}")
            else -> connection.send(
                "error", "re" to message.int("id"), "code" to "unknown_type", "message" to "unknown message",
            )
        }
    }

    /** Called under the manager's lock; updating `last` keeps the change from being sent twice. */
    private fun answerRename(connection: Connection, id: Int, answer: RenameAnswer, cannot: String = "cannot_rename") =
        synchronized(lock) {
            if (current !== connection) return@synchronized
            when (answer) {
                RenameAnswer.Unknown ->
                    connection.send("error", "re" to id, "code" to "unknown_device", "message" to "no such device")
                RenameAnswer.CannotRename ->
                    connection.send("error", "re" to id, "code" to cannot, "message" to "not possible now")
                is RenameAnswer.Device -> {
                    last = last + (answer.view.busid to answer.view)
                    connection.send(
                        "device_changed", "re" to id, "rev" to ++rev,
                        "change" to "state", "device" to deviceJson(answer.view),
                    )
                }
            }
        }

    /** Called under the manager's lock. */
    private fun answerSwitch(connection: Connection, id: Int, enabled: Boolean, answer: SwitchAnswer) =
        synchronized(lock) {
            if (current !== connection) return@synchronized
            when (answer) {
                SwitchAnswer.Unknown ->
                    connection.send("error", "re" to id, "code" to "unknown_device", "message" to "no such device")
                is SwitchAnswer.Device -> {
                    last = last + (answer.view.busid to answer.view)
                    connection.send(
                        "device_changed", "re" to id, "rev" to ++rev,
                        "change" to if (enabled) "enabled" else "disabled", "device" to deviceJson(answer.view),
                    )
                }
            }
        }

    /** A paired connection takes over; an older one is closed. */
    private fun activate(connection: Connection) {
        var active = false
        var moved = false
        manager.read { devices ->
            synchronized(lock) {
                // It may have dropped, or been replaced or forgotten, since it was found to be paired.
                if (connection.closed || !connection.paired ||
                    store.paired?.fingerprint != connection.fingerprint.toHex()
                ) return@read
                active = true
                if (current !== connection) current?.close()
                current = connection
                linger?.cancel(false)
                linger = null
                moved = lastAddress != null && lastAddress != connection.address
                lastAddress = connection.address
                last = devices.associateBy { it.busid }
                connection.send("device_list", "rev" to rev, "devices" to devices.map(::deviceJson))
            }
        }
        if (!active) return
        // Sessions from the old address cannot belong to this connection.
        if (moved) listener.dropSessions()
        log("control: PC connected from ${connection.address.hostAddress}")
        listener.changed()
    }

    /** To be called whenever the device manager changed. */
    fun devicesChanged() = manager.read { devices ->
        synchronized(lock) {
            val now = devices.associateBy { it.busid }
            val changes = (last.keys + now.keys).mapNotNull { busid ->
                val before = last[busid]
                val after = now[busid]
                when {
                    before == after -> null
                    before == null -> "plugged" to after!!
                    after == null -> "unplugged" to before
                    before.state != after.state && after.state == "available" -> "disabled" to after
                    before.state == "available" && after.state in setOf("enabled", "needs_permission") -> "enabled" to after
                    else -> "state" to after
                }
            }
            last = now
            val connection = current ?: return@synchronized
            for ((change, device) in changes) {
                connection.send("device_changed", "rev" to ++rev, "change" to change, "device" to deviceJson(device))
            }
        }
    }

    /** Asks the PC to detach; `done` runs once, when it answers, goes away or takes too long. */
    fun detach(key: String, busid: String, done: () -> Unit) {
        val id = synchronized(lock) {
            val connection = current ?: return@synchronized null
            val id = ++nextId
            detaching[id] = connection to done
            connection.send("detach_request", "id" to id, "key" to key, "busid" to busid)
            id
        }
        if (id == null) done() else schedule(timing.detach) { finishDetach(id, null) }
    }

    private fun finishDetach(id: Int, from: Connection?) {
        val done = synchronized(lock) {
            val waiting = detaching[id] ?: return
            if (from != null && waiting.first !== from) return
            detaching.remove(id)
            waiting.second
        }
        done()
    }

    private fun gone(connection: Connection) {
        var lost = false
        val waiting = synchronized(lock) {
            connection.closed = true
            connections -= connection
            if (attempt?.connection === connection) failAttempt(null, counts = true)
            if (current === connection) {
                current = null
                lost = true
                linger = schedule(timing.linger) {
                    if (synchronized(lock) { current == null }) listener.dropSessions()
                }
            }
            detaching.filterValues { it.first === connection }.keys.toList()
        }
        waiting.forEach { finishDetach(it, null) }
        if (lost) log("control: PC disconnected")
        listener.changed()
    }

    private fun tick() {
        val time = now()
        var expired = false
        synchronized(lock) {
            if (openUntil != 0L && time >= openUntil) {
                failAttempt("timeout", counts = true)
                openUntil = 0
                expired = true
            }
            for (c in connections) {
                val silent = time - c.lastFrame >= timing.silence
                val noHello = !c.helloDone && time - c.accepted >= timing.hello
                val stranger = !c.paired && openUntil == 0L && time - c.accepted >= timing.unpaired
                if (silent || noHello || stranger) {
                    c.close()
                } else if (c.helloDone && time - c.lastPing >= timing.ping) {
                    c.lastPing = time
                    c.send("ping")
                }
            }
        }
        if (expired) listener.changed()
    }

    // Pairing

    val pairing: PairingView
        get() = synchronized(lock) {
            val now = attempt
            val code = now?.code
            when {
                openUntil == 0L -> PairingView.Closed
                code == null -> PairingView.Waiting
                !now.confirmed -> PairingView.Code(code, now.connection.name)
                else -> PairingView.Confirm(
                    code, now.connection.name,
                    store.paired?.takeIf { it.fingerprint != now.connection.fingerprint.toHex() }?.name,
                )
            }
        }

    fun openPairing() {
        synchronized(lock) {
            openUntil = now() + timing.pairing
            failures = 0
        }
        listener.changed()
    }

    fun closePairing() {
        synchronized(lock) {
            failAttempt("closed", counts = false)
            openUntil = 0
        }
        listener.changed()
    }

    private fun pair(connection: Connection, message: Message): Boolean {
        val open = synchronized(lock) {
            val mine = attempt?.takeIf { it.connection === connection }
            when (message.type) {
                "pair_request" -> {
                    val commit = hex32(message.string("commit"))
                    when {
                        mine != null -> outOfOrder(connection)
                        openUntil == 0L -> refuse(connection, "closed")
                        attempt != null -> refuse(connection, "busy")
                        commit == null -> refuse(connection, "bad_commit")
                        else -> {
                            val nonce = ByteArray(32).also(random::nextBytes)
                            attempt = Attempt(connection, commit, nonce)
                            connection.send("pair_nonce", "nonce" to nonce.toHex())
                            true
                        }
                    }
                }
                "pair_reveal" -> {
                    if (mine == null || mine.code != null) {
                        outOfOrder(connection)
                    } else {
                        val nonce = hex32(message.string("nonce"))
                        if (nonce == null || !sha256(nonce).contentEquals(mine.commit)) {
                            failAttempt("bad_commit", counts = true)
                            false
                        } else {
                            mine.code = pairingCode(identity.fingerprint, connection.fingerprint, mine.tvNonce, nonce)
                            true
                        }
                    }
                }
                else -> {
                    if (mine?.code == null || mine.confirmed) {
                        outOfOrder(connection)
                    } else {
                        mine.confirmed = true
                        true
                    }
                }
            }
        }
        listener.changed()
        return open
    }

    private fun refuse(connection: Connection, reason: String): Boolean {
        connection.send("pair_result", "ok" to false, "reason" to reason)
        connection.finish()
        return false
    }

    private fun outOfOrder(connection: Connection): Boolean {
        if (attempt?.connection === connection) failAttempt(null, counts = true)
        connection.finish()
        return false
    }

    /** Ends the running attempt. `reason` null when there is nobody left to tell. */
    private fun failAttempt(reason: String?, counts: Boolean) {
        val failed = attempt ?: return
        attempt = null
        if (reason != null) refuse(failed.connection, reason)
        if (counts && ++failures >= MAX_FAILURES) openUntil = 0
    }

    /** The TV user chose Allow for the code on the screen. Ignored if that attempt is over. */
    fun allow(code: String) {
        var replaced: List<Connection> = emptyList()
        val connection = synchronized(lock) {
            val now = attempt?.takeIf { it.confirmed && it.code == code } ?: return
            val connection = now.connection
            val fingerprint = connection.fingerprint.toHex()
            val old = store.paired?.fingerprint
            // Stored before the PC is told.
            store.paired = PairedPc(connection.id, connection.name, fingerprint, System.currentTimeMillis())
            attempt = null
            openUntil = 0
            failures = 0
            if (old != null && old != fingerprint) {
                replaced = connections.filter { it !== connection && it.fingerprint.toHex() == old }
            }
            connection.paired = true
            connection.counted = false
            connection.send("pair_result", "ok" to true)
            connection
        }
        if (replaced.isNotEmpty()) {
            replaced.forEach { it.close() }
            listener.dropSessions()
        }
        activate(connection)
    }

    fun deny(code: String) {
        synchronized(lock) {
            if (attempt?.code != code) return
            failAttempt("denied", counts = true)
        }
        listener.changed()
    }

    /** "Forget this PC". */
    fun forget() {
        synchronized(lock) {
            store.paired = null
            connections.filter { it.paired }.forEach { it.close() }
            current = null
            linger?.cancel(false)
        }
        listener.dropSessions()
        listener.changed()
    }

    override fun close() {
        runCatching { server.close() }
        synchronized(lock) { connections.toList() }.forEach { it.close() }
        timer.shutdownNow()
        acceptor.join()
    }
}
