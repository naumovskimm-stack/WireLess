package wireless.usb

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeUrbDevice : UrbDevice {
    class Request(val handle: Long, val type: Int, val endpoint: Int, val flags: Int, val buffer: ByteArray)

    val submitted = LinkedBlockingQueue<Request>()
    val discarded = LinkedBlockingQueue<Long>()
    val alive = ConcurrentHashMap<Long, Request>()
    val calls = LinkedBlockingQueue<String>()
    private val finished = LinkedBlockingQueue<ReapResult>()
    private var next = 0L
    @Volatile var submitError = 0
    @Volatile var hung = false
    val freed = LinkedBlockingQueue<Long>()

    override fun endpointType(address: Int) = mapOf(0x81 to Urb.INTERRUPT, 0x02 to Urb.INTERRUPT)[address]
    override fun submit(type: Int, endpoint: Int, flags: Int, buffer: ByteArray): Long {
        if (submitError != 0) throw UsbError(submitError)
        val request = Request(--next, type, endpoint, flags, buffer.copyOf()) // negative, like tagged pointers
        alive[request.handle] = request
        submitted.put(request)
        return request.handle
    }

    override fun reap(timeoutMs: Int) = finished.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: ReapResult.Nothing
    override fun take(handle: Long) = alive.remove(handle)!!.buffer
    override fun discard(handle: Long) {
        check(alive.containsKey(handle)) { "discard of freed request" }
        discarded.put(handle)
        if (!hung) complete(handle, status = -Urb.ENOENT)
    }

    override fun free(handle: Long) {
        freed.put(handle)
        alive.remove(handle)
    }

    override fun clearHalt(endpoint: Int) = true.also { calls.put("clearHalt $endpoint") }
    override fun setConfiguration(value: Int) = true.also { calls.put("configuration $value") }
    override fun setInterface(number: Int, alternate: Int) = false.also { calls.put("interface $number $alternate") }

    private val done = ConcurrentHashMap.newKeySet<Long>()
    fun complete(handle: Long, status: Int = 0, data: ByteArray = ByteArray(0), length: Int = data.size) {
        val request = alive[handle] ?: return
        if (!done.add(handle)) return // the kernel finishes a request once
        data.copyInto(request.buffer, if (request.type == Urb.CONTROL) 8 else 0)
        finished.put(ReapResult.Done(handle, status, length))
    }

    fun unplug() = finished.put(ReapResult.Gone)
    fun take(): Request = assertNotNull(submitted.poll(2, TimeUnit.SECONDS), "nothing submitted")
}

private fun command(seqnum: Int, ep: Int, direction: Int, length: Int, setup: ByteArray = ByteArray(8), flags: Int = 0) =
    Command.Submit(
        seqnum, 0, direction, ep, flags, length, 0, 0, 0, setup,
        if (direction == UsbIp.DIR_OUT) ByteArray(length) { (it + 1).toByte() } else ByteArray(0),
    )

private fun setup(type: Int, request: Int, value: Int = 0, index: Int = 0, length: Int = 0) = byteArrayOf(
    type.toByte(), request.toByte(), value.toByte(), (value shr 8).toByte(),
    index.toByte(), (index shr 8).toByte(), length.toByte(), (length shr 8).toByte(),
)

class UrbEngineTest {
    private val device = FakeUrbDevice()
    private val engine = UrbEngine(device, drainMs = 500)
    private val results = LinkedBlockingQueue<Pair<Int, Completion>>()

    private fun submit(request: Command.Submit) = engine.submit(request) { results.put(request.seqnum to it) }
    private fun result() = assertNotNull(results.poll(2, TimeUnit.SECONDS), "no completion")
    private fun noResult() = assertNull(results.poll(200, TimeUnit.MILLISECONDS))

    @AfterTest
    fun close() = engine.close()

    @Test
    fun `short read returns only what arrived`() {
        submit(command(1, 1, UsbIp.DIR_IN, 32, flags = 0x0201))
        val request = device.take()
        assertEquals(listOf(Urb.INTERRUPT, 0x81, Urb.SHORT_NOT_OK), request.run { listOf(type, endpoint, flags) })
        device.complete(request.handle, data = byteArrayOf(5, 6, 7))
        val (seqnum, completion) = result()
        assertEquals(1, seqnum)
        assertEquals(3, completion.actualLength)
        assertContentEquals(byteArrayOf(5, 6, 7), completion.data)
    }

    @Test
    fun `stall is passed on`() {
        submit(command(1, 2, UsbIp.DIR_OUT, 4))
        device.complete(device.take().handle, status = UsbIp.EPIPE)
        assertEquals(UsbIp.EPIPE, result().second.status)
    }

    @Test
    fun `control transfers carry the setup packet and data`() {
        submit(command(1, 0, UsbIp.DIR_IN, 18, setup(0x80, 6, 0x0100, length = 18)))
        val read = device.take()
        assertEquals(Urb.CONTROL, read.type)
        assertEquals(26, read.buffer.size)
        device.complete(read.handle, data = byteArrayOf(18, 1))
        assertContentEquals(byteArrayOf(18, 1), result().second.data)

        submit(command(2, 0, UsbIp.DIR_OUT, 4, setup(0x21, 9, length = 4)))
        val write = device.take()
        assertContentEquals(byteArrayOf(1, 2, 3, 4), write.buffer.copyOfRange(8, 12))
        device.complete(write.handle, length = 4)
        val completion = result().second
        assertEquals(4, completion.actualLength)
        assertEquals(0, completion.data.size)
    }

    @Test
    fun `state changing requests do not use the raw control path`() {
        submit(command(1, 0, UsbIp.DIR_OUT, 0, setup(0x00, 9, value = 1)))
        submit(command(2, 0, UsbIp.DIR_OUT, 0, setup(0x01, 11, value = 2, index = 3)))
        submit(command(3, 0, UsbIp.DIR_OUT, 0, setup(0x02, 1, index = 0x81)))
        assertEquals(listOf(0, UsbIp.EPIPE, 0), List(3) { result().second.status })
        assertEquals(listOf("configuration 1", "interface 3 2", "clearHalt 129"), device.calls.toList())
        assertNull(device.submitted.poll())
    }

    @Test
    fun `cancel discards the request and reports it cancelled`() {
        submit(command(1, 1, UsbIp.DIR_IN, 8))
        val request = device.take()
        engine.cancel(1)
        assertEquals(request.handle, device.discarded.poll())
        assertEquals(UsbIp.ECONNRESET, result().second.status)
        noResult()
    }

    @Test
    fun `cancel racing completion gives one outcome and never touches freed memory`() {
        for (seqnum in 1..200) {
            submit(command(seqnum, 1, UsbIp.DIR_IN, 8))
            val handle = device.take().handle
            val other = kotlin.concurrent.thread { device.complete(handle) }
            engine.cancel(seqnum)
            other.join()
            assertEquals(seqnum, result().first)
            engine.cancel(seqnum) // late cancel does nothing
        }
        noResult()
        assertTrue(device.alive.isEmpty())
    }

    @Test
    fun `unplug finishes everything as device gone`() {
        submit(command(1, 1, UsbIp.DIR_IN, 8))
        submit(command(2, 2, UsbIp.DIR_OUT, 8))
        device.unplug()
        assertEquals(listOf(1, 2), List(2) { result().also { assertEquals(UsbIp.ESHUTDOWN, it.second.status) }.first })
        submit(command(3, 1, UsbIp.DIR_IN, 8))
        assertEquals(UsbIp.ESHUTDOWN, result().second.status)
        assertTrue(device.alive.isEmpty())
    }

    @Test
    fun `submit failure is reported`() {
        device.submitError = Urb.ENODEV
        submit(command(1, 1, UsbIp.DIR_IN, 8))
        assertEquals(UsbIp.ESHUTDOWN, result().second.status)
    }

    @Test
    fun `close cancels and collects what is in flight`() {
        repeat(6) { submit(command(it, 1, UsbIp.DIR_IN, 8)) }
        engine.close()
        assertEquals(6, results.size)
        assertTrue(device.alive.isEmpty())
    }

    @Test
    fun `cancels that never complete are leaked, not freed`() {
        device.hung = true
        repeat(2) { submit(command(it, 1, UsbIp.DIR_IN, 8)) }
        engine.close()
        assertTrue(engine.leaked)
        assertTrue(device.freed.isEmpty())
        assertEquals(2, device.alive.size)
        assertEquals(List(2) { UsbIp.ESHUTDOWN }, List(2) { result().second.status })
        noResult()
    }

    @Test
    fun `six waiting reads do not delay one OUT command`() {
        repeat(6) { submit(command(it, 1, UsbIp.DIR_IN, 8)) }
        repeat(6) { device.take() }
        submit(command(9, 2, UsbIp.DIR_OUT, 8))
        device.complete(device.take().handle, length = 8)
        assertEquals(9, result().first)
        noResult()
    }
}
