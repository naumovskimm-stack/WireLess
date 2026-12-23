package wireless.usb

import kotlin.concurrent.thread

/** USB request block types, as usbfs numbers them. */
object Urb {
    const val INTERRUPT = 1
    const val CONTROL = 2
    const val BULK = 3

    const val SHORT_NOT_OK = 0x01
    const val ZERO_PACKET = 0x40

    const val ENOENT = 2
    const val ENODEV = 19
}

class UsbError(val errno: Int) : RuntimeException("usb error $errno")

sealed interface ReapResult {
    data object Nothing : ReapResult
    data object Gone : ReapResult
    class Done(val handle: Long, val status: Int, val actualLength: Int) : ReapResult
}

/** One opened and claimed device, as the engine needs it. Real code uses usbfs, tests a fake. */
interface UrbDevice {
    /** Transfer type of an endpoint address, or null if there is no such endpoint. */
    fun endpointType(address: Int): Int?

    /** Returns a handle. Throws [UsbError]. */
    fun submit(type: Int, endpoint: Int, flags: Int, buffer: ByteArray): Long
    fun reap(timeoutMs: Int): ReapResult

    /** Buffer of a reaped handle; releases it. */
    fun take(handle: Long): ByteArray
    fun discard(handle: Long)

    /** Releases a handle that will never be reaped. */
    fun free(handle: Long)

    fun clearHalt(endpoint: Int): Boolean
    fun setConfiguration(value: Int): Boolean
    fun setInterface(number: Int, alternate: Int): Boolean
}

/** Turns USB/IP submits into USB requests. One reaper thread keeps completions in order. */
class UrbEngine(
    private val device: UrbDevice,
    private val drainMs: Long = 1000,
    /** Runs first on the reaper thread; the platform raises its priority here. */
    private val urgent: () -> Unit = {},
) : ClosableEngine {
    private class Pending(
        val seqnum: Int,
        val offset: Int,
        val isIn: Boolean,
        val done: (Completion) -> Unit,
    )

    private val lock = Any()
    private val byHandle = LinkedHashMap<Long, Pending>()
    private val bySeqnum = HashMap<Int, Long>()
    private var closing = false
    private var gone = false

    @Volatile
    override var leaked = false
        private set

    @Volatile
    private var deadline = Long.MAX_VALUE
    private val reaper = thread(name = "usb-reaper") { reapLoop() }

    override fun submit(request: Command.Submit, done: (Completion) -> Unit) {
        val immediate = synchronized(lock) {
            if (closing || gone) return@synchronized Completion(UsbIp.ESHUTDOWN, 0)
            try {
                if (request.ep == 0) control(request, done) else transfer(request, done)
            } catch (e: UsbError) {
                Completion(if (e.errno == Urb.ENODEV) UsbIp.ESHUTDOWN else -e.errno, 0)
            }
        }
        immediate?.let(done)
    }

    /** Non-null when the request is already finished. */
    private fun control(request: Command.Submit, done: (Completion) -> Unit): Completion? {
        val setup = request.setup
        fun u8(i: Int) = setup[i].toInt() and 0xff
        val type = u8(0)
        val code = u8(1)
        val value = u8(2) or (u8(3) shl 8)
        val index = u8(4) or (u8(5) shl 8)

        // These three change kernel state, so they must not go through the raw control path.
        val handled = when {
            type == 0x00 && code == 0x09 -> device.setConfiguration(value)
            type == 0x01 && code == 0x0B -> device.setInterface(index, value)
            type == 0x02 && code == 0x01 && value == 0 -> device.clearHalt(index and 0xff)
            else -> null
        }
        if (handled != null) return Completion(if (handled) 0 else UsbIp.EPIPE, 0)

        val isIn = type and 0x80 != 0
        val length = request.wLength
        if (!isIn && request.data.size < length) return Completion(UsbIp.EPIPE, 0)
        val buffer = setup.copyOf(8 + length)
        if (!isIn) request.data.copyInto(buffer, 8, 0, length)
        start(Urb.CONTROL, 0, 0, buffer, Pending(request.seqnum, 8, isIn, done))
        return null
    }

    private fun transfer(request: Command.Submit, done: (Completion) -> Unit): Completion? {
        val isIn = request.direction == UsbIp.DIR_IN
        val address = request.ep or if (isIn) 0x80 else 0
        val type = device.endpointType(address) ?: return Completion(UsbIp.EPIPE, 0)
        val flags = request.transferFlags and if (isIn) Urb.SHORT_NOT_OK else Urb.ZERO_PACKET
        val buffer = if (isIn) ByteArray(request.length) else request.data
        start(type, address, flags, buffer, Pending(request.seqnum, 0, isIn, done))
        return null
    }

    private fun start(type: Int, address: Int, flags: Int, buffer: ByteArray, pending: Pending) {
        val handle = device.submit(type, address, flags, buffer)
        byHandle[handle] = pending
        bySeqnum[pending.seqnum] = handle
    }

    override fun cancel(seqnum: Int) = synchronized(lock) {
        // The handle is only in the map while its memory is alive.
        bySeqnum[seqnum]?.let(device::discard)
        Unit
    }

    private fun reapLoop() {
        urgent()
        while (true) {
            synchronized(lock) {
                if (closing && (byHandle.isEmpty() || System.nanoTime() > deadline)) return
            }
            when (val result = device.reap(REAP_MS)) {
                ReapResult.Nothing -> {}
                ReapResult.Gone -> return failAll()
                is ReapResult.Done -> finish(result)
            }
        }
    }

    private fun finish(result: ReapResult.Done) {
        val pending: Pending
        val buffer: ByteArray
        synchronized(lock) {
            pending = byHandle.remove(result.handle) ?: return
            bySeqnum.remove(pending.seqnum)
            buffer = device.take(result.handle)
        }
        val status = when (result.status) {
            -Urb.ENOENT, UsbIp.ECONNRESET -> UsbIp.ECONNRESET // cancelled
            -Urb.ENODEV, UsbIp.ESHUTDOWN -> UsbIp.ESHUTDOWN
            else -> result.status
        }
        val actual = result.actualLength.coerceIn(0, buffer.size - pending.offset)
        val data = when {
            !pending.isIn -> ByteArray(0)
            // A full read is already exactly the reply.
            pending.offset == 0 && actual == buffer.size -> buffer
            else -> buffer.copyOfRange(pending.offset, pending.offset + actual)
        }
        pending.done(Completion(status, actual, data))
    }

    /** `release` is false while the kernel may still write into the requests. */
    private fun failAll(release: Boolean = true) {
        val lost = synchronized(lock) {
            gone = true
            val all = byHandle.entries.map { it.key to it.value }
            byHandle.clear()
            bySeqnum.clear()
            if (release) all.forEach { device.free(it.first) } else if (all.isNotEmpty()) leaked = true
            all.map { it.second }
        }
        lost.forEach { it.done(Completion(UsbIp.ESHUTDOWN, 0)) }
    }

    /** Cancels and collects everything, so the next engine on this device starts clean. */
    override fun close() {
        synchronized(lock) {
            if (closing) return
            closing = true
            byHandle.keys.forEach(device::discard)
            // Counted from after the cancels, which can themselves be slow.
            deadline = System.nanoTime() + drainMs * 1_000_000
        }
        reaper.join()
        // Anything left was neither collected nor lost with the device: leak it.
        failAll(release = false)
    }

    private companion object {
        const val REAP_MS = 100
    }
}
