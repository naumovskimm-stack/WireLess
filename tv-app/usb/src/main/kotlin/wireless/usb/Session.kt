package wireless.usb

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

class Completion(val status: Int, val actualLength: Int, val data: ByteArray = ByteArray(0))

/**
 * One claimed device. `done` is called exactly once per submit, from any thread,
 * in order within an endpoint. A cancelled request completes with ECONNRESET.
 * Cancelling a finished request does nothing.
 */
interface UsbEngine {
    fun submit(request: Command.Submit, done: (Completion) -> Unit)
    fun cancel(seqnum: Int)
}

class ImportedDevice(
    val info: DeviceInfo,
    /** Endpoint addresses (bit 7 set for IN), without endpoint 0. */
    val endpoints: Set<Int>,
    val engine: UsbEngine,
)

interface Exporter {
    fun enabledDevices(): List<DeviceInfo>
    /** Null unless the device is enabled and has no session. */
    fun open(busid: String): ImportedDevice?
    fun close(busid: String)
}

/**
 * Serves one data connection. Access rules (peer address, header time limit,
 * connection count) belong to the listener that creates it.
 */
class Session(
    private val input: InputStream,
    private val output: OutputStream,
    private val exporter: Exporter,
    private val maxRequests: Int = 64,
    private val maxBytes: Int = 16 shl 20,
    /** Called once a complete OP_* request has arrived, to end the header time limit. */
    private val onRequest: () -> Unit = {},
    /** Runs first on the writer thread; the platform raises its priority here. */
    private val urgent: () -> Unit = {},
) {
    private class Pending(val length: Int) {
        val unlinks = mutableListOf<Int>()
    }

    private class Outgoing(val bytes: ByteArray, val releases: Int?)

    private val lock = Object()
    private val pending = HashMap<Int, Pending>()
    private val queue = LinkedBlockingQueue<Outgoing>()
    private var requests = 0
    private var bytes = 0
    private var closed = false

    /** Blocks until the connection ends. Never throws for bad input. */
    fun run() {
        try {
            val op = readOpRequest(input)
            if (op != null) onRequest()
            when (op) {
                null -> return
                OpRequest.DevList -> send(encodeDevList(exporter.enabledDevices()))
                is OpRequest.Import -> {
                    val device = exporter.open(op.busid)
                    if (device == null) {
                        send(encodeImport(null))
                        return
                    }
                    try {
                        send(encodeImport(device.info))
                        serve(device)
                    } finally {
                        exporter.close(op.busid)
                    }
                }
            }
        } catch (_: IOException) {
            // Bad or broken connection: drop it.
        }
    }

    private fun send(data: ByteArray) {
        output.write(data)
        output.flush()
    }

    private fun serve(device: ImportedDevice) {
        val writer = thread(name = "usbip-writer") {
            urgent()
            writeReplies()
        }
        try {
            while (true) {
                when (val command = readCommand(input) ?: break) {
                    is Command.Submit -> if (!submit(device, command)) break
                    is Command.Unlink -> unlink(device, command)
                }
            }
        } finally {
            val outstanding = synchronized(lock) {
                closed = true
                lock.notifyAll()
                pending.keys.toList()
            }
            outstanding.forEach(device.engine::cancel)
            writer.interrupt()
            runCatching { output.close() } // a socket write cannot be interrupted
            writer.join()
        }
    }

    /** False when the session is closing. */
    private fun submit(device: ImportedDevice, request: Command.Submit): Boolean {
        if (request.devid != device.info.devid) throw ProtocolException("wrong device")
        synchronized(lock) {
            // Full: stop reading the socket until replies have gone out.
            while (!closed && (requests >= maxRequests || bytes + request.length > maxBytes)) lock.wait()
            if (closed) return false
            if (request.seqnum in pending) throw ProtocolException("repeated seqnum")
            requests++
            bytes += request.length
            pending[request.seqnum] = Pending(request.length)
        }
        val address = request.ep or if (request.direction == UsbIp.DIR_IN) 0x80 else 0
        if (request.ep != 0 && address !in device.endpoints) {
            complete(request, Completion(UsbIp.EPIPE, 0))
        } else {
            device.engine.submit(request) { complete(request, it) }
        }
        return true
    }

    private fun complete(request: Command.Submit, result: Completion) = synchronized(lock) {
        val entry = pending.remove(request.seqnum) ?: return@synchronized
        if (closed) return@synchronized
        if (entry.unlinks.isNotEmpty() && result.status == UsbIp.ECONNRESET) {
            // Cancelled: only the unlink replies, no RET_SUBMIT.
            entry.unlinks.forEachIndexed { index, seqnum ->
                queue(Reply.Unlink(seqnum, UsbIp.ECONNRESET), entry.length.takeIf { index == 0 })
            }
        } else {
            val data = if (request.direction == UsbIp.DIR_IN) {
                val size = result.actualLength.coerceIn(0, minOf(request.length, result.data.size))
                if (size == result.data.size) result.data else result.data.copyOf(size)
            } else {
                ByteArray(0)
            }
            val actual = if (request.direction == UsbIp.DIR_IN) data.size else result.actualLength
            queue(Reply.Submit(request.seqnum, result.status, actual, data), entry.length)
            entry.unlinks.forEach { queue(Reply.Unlink(it, 0), null) }
        }
    }

    private fun unlink(device: ImportedDevice, command: Command.Unlink) {
        if (command.devid != device.info.devid) throw ProtocolException("wrong device")
        val running = synchronized(lock) {
            // A client that sends unlinks but never reads must not grow the queue.
            while (!closed && queue.size >= maxRequests * 4) lock.wait()
            val entry = pending[command.unlinkSeqnum]
            if (entry == null) queue(Reply.Unlink(command.seqnum, 0), null) else entry.unlinks += command.seqnum
            entry != null
        }
        if (running) device.engine.cancel(command.unlinkSeqnum)
    }

    private fun queue(reply: Reply, releases: Int?) {
        queue.put(Outgoing(encodeReply(reply), releases))
    }

    private fun writeReplies() {
        try {
            while (true) {
                val next = queue.take()
                send(next.bytes)
                synchronized(lock) {
                    if (next.releases != null) {
                        requests--
                        bytes -= next.releases
                    }
                    lock.notifyAll()
                }
            }
        } catch (_: InterruptedException) {
            // Session over.
        } catch (_: IOException) {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
            runCatching { input.close() } // unblocks the reader
        }
    }
}
