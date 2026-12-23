package wireless.usb

import java.io.DataInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeEngine : UsbEngine {
    val submitted = LinkedBlockingQueue<Int>()
    val cancelled = LinkedBlockingQueue<Int>()
    private val waiting = ConcurrentHashMap<Int, (Completion) -> Unit>()

    override fun submit(request: Command.Submit, done: (Completion) -> Unit) {
        waiting[request.seqnum] = done
        submitted.put(request.seqnum)
    }

    override fun cancel(seqnum: Int) = cancelled.put(seqnum)

    fun finish(seqnum: Int, status: Int = 0, length: Int = 0, data: ByteArray = ByteArray(0)) =
        waiting.remove(seqnum)!!(Completion(status, length, data))

    fun nextSubmit(): Int = assertNotNull(submitted.poll(2, TimeUnit.SECONDS), "nothing submitted")
    fun nextCancel(): Int = assertNotNull(cancelled.poll(2, TimeUnit.SECONDS), "nothing cancelled")
}

private data class Ret(val command: Int, val seqnum: Int, val status: Int, val length: Int)

private class Harness(maxRequests: Int = 64, maxBytes: Int = 16 shl 20) : Exporter {
    val engine = FakeEngine()
    @Volatile var released = false
    private val toTv = PipedOutputStream()
    private val tvIn = PipedInputStream(toTv, 1 shl 16)
    private val tvOut = PipedOutputStream()
    private val fromTv = DataInputStream(PipedInputStream(tvOut, 1 shl 16))
    private val replies = LinkedBlockingQueue<Pair<Ret, ByteArray>>()
    private val session = thread {
        Session(tvIn, tvOut, this, maxRequests, maxBytes).run()
        tvOut.close()
    }
    private val inSeqnums = ConcurrentHashMap.newKeySet<Int>()

    override fun enabledDevices() = listOf(testDevice)
    override fun open(busid: String) =
        if (busid == testDevice.busid) ImportedDevice(testDevice, setOf(0x81, 0x82, 0x02), engine) else null
    override fun close(busid: String) { released = true }

    init {
        send(importRequest("1-15"))
        assertEquals(320, ByteArray(320).also(fromTv::readFully).size)
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val header = ByteArray(48).also(fromTv::readFully)
                    val f = DataInputStream(header.inputStream())
                    val command = f.readInt()
                    val seqnum = f.readInt()
                    f.skipNBytes(12)
                    val status = f.readInt()
                    val length = if (command == UsbIp.RET_SUBMIT) f.readInt() else 0
                    val data = ByteArray(if (seqnum in inSeqnums) length else 0).also(fromTv::readFully)
                    replies.put(Ret(command, seqnum, status, length) to data)
                }
            }
        }
    }

    fun send(bytes: ByteArray) {
        toTv.write(bytes)
        toTv.flush()
    }

    fun sendIn(seqnum: Int, ep: Int, length: Int = 64) {
        inSeqnums += seqnum
        send(submit(seqnum, UsbIp.DIR_IN, ep, length))
    }

    fun reply(): Pair<Ret, ByteArray> = assertNotNull(replies.poll(3, TimeUnit.SECONDS), "no reply")
    fun noReply() = assertNull(replies.poll(200, TimeUnit.MILLISECONDS))

    fun disconnect() {
        toTv.close()
        session.join(3000)
        assertTrue(!session.isAlive, "session did not end")
    }

    fun awaitEnd() {
        session.join(3000)
        assertTrue(!session.isAlive, "session did not end")
    }
}

class SessionTest {
    private val open = mutableListOf<Harness>()
    private fun harness(maxRequests: Int = 64, maxBytes: Int = 16 shl 20) =
        Harness(maxRequests, maxBytes).also(open::add)

    @AfterTest
    fun cleanUp() = open.forEach { it.disconnect() }

    @Test
    fun `a waiting read does not delay other endpoints`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.send(submit(2, UsbIp.DIR_OUT, 2, 4))
        h.engine.nextSubmit(); h.engine.nextSubmit()
        h.engine.finish(2, length = 4)
        assertEquals(Ret(3, 2, 0, 4), h.reply().first)
        h.noReply()
    }

    @Test
    fun `short read and stall are reported`() {
        val h = harness()
        h.sendIn(1, ep = 2)
        h.engine.nextSubmit()
        h.engine.finish(1, length = 3, data = byteArrayOf(1, 2, 3, 0, 0))
        val (ret, data) = h.reply()
        assertEquals(Ret(3, 1, 0, 3), ret)
        assertContentEquals(byteArrayOf(1, 2, 3), data)

        h.sendIn(2, ep = 2)
        h.engine.nextSubmit()
        h.engine.finish(2, status = UsbIp.EPIPE)
        assertEquals(Ret(3, 2, UsbIp.EPIPE, 0), h.reply().first)
    }

    @Test
    fun `unknown endpoint stalls without reaching the device`() {
        val h = harness()
        h.sendIn(1, ep = 7)
        assertEquals(Ret(3, 1, UsbIp.EPIPE, 0), h.reply().first)
        assertNull(h.engine.submitted.poll())
    }

    @Test
    fun `cancelled request gets only the unlink reply`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.send(unlink(2, 1))
        assertEquals(1, h.engine.nextCancel())
        h.engine.finish(1, status = UsbIp.ECONNRESET)
        assertEquals(Ret(4, 2, UsbIp.ECONNRESET, 0), h.reply().first)
        h.noReply()
    }

    @Test
    fun `completion that beats the cancel is delivered, then unlink says 0`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.send(unlink(2, 1))
        h.engine.nextCancel()
        h.engine.finish(1, length = 1, data = byteArrayOf(9))
        assertEquals(Ret(3, 1, 0, 1), h.reply().first)
        assertEquals(Ret(4, 2, 0, 0), h.reply().first)
    }

    @Test
    fun `unlink after completion says 0`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.engine.nextSubmit()
        h.engine.finish(1)
        h.reply()
        h.send(unlink(2, 1))
        assertEquals(Ret(4, 2, 0, 0), h.reply().first)
    }

    @Test
    fun `request limits pause reading until a reply goes out`() {
        for (h in listOf(harness(maxRequests = 2), harness(maxBytes = 128))) {
            h.sendIn(1, ep = 1)
            h.sendIn(2, ep = 1)
            h.sendIn(3, ep = 1)
            assertEquals(1, h.engine.nextSubmit())
            assertEquals(2, h.engine.nextSubmit())
            assertNull(h.engine.submitted.poll(200, TimeUnit.MILLISECONDS))
            h.engine.finish(1)
            assertEquals(3, h.engine.nextSubmit())
        }
    }

    @Test
    fun `unplug reports device gone`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.engine.nextSubmit()
        h.engine.finish(1, status = UsbIp.ESHUTDOWN)
        assertEquals(Ret(3, 1, UsbIp.ESHUTDOWN, 0), h.reply().first)
    }

    @Test
    fun `disconnect cancels what is in flight and releases the device`() {
        val h = harness()
        h.sendIn(1, ep = 1)
        h.engine.nextSubmit()
        h.disconnect()
        assertEquals(1, h.engine.nextCancel())
        assertTrue(h.released)
        h.engine.finish(1) // late completion is ignored
    }

    @Test
    fun `malformed packet or wrong device closes the connection`() {
        for (bad in listOf(ints(99).copyOf(48), submit(1, UsbIp.DIR_IN, 1, 8, devid = 5))) {
            val h = harness()
            h.send(bad)
            h.awaitEnd()
            assertTrue(h.released)
        }
    }

    /** An early fault: the test app sent extra bytes after this reply and the PC hung up. */
    @Test
    fun `reply to a control OUT with data is exactly 48 bytes`() {
        assertEquals(48, encodeReply(Reply.Submit(1, 0, 4)).size)
        val h = harness()
        h.send(submit(1, UsbIp.DIR_OUT, 0, 4))
        h.engine.nextSubmit()
        h.engine.finish(1, length = 4, data = byteArrayOf(1, 2, 3, 4))
        assertEquals(Ret(3, 1, 0, 4), h.reply().first)
        // Any extra byte would shift this next header.
        h.send(unlink(2, 1))
        assertEquals(Ret(4, 2, 0, 0), h.reply().first)
        h.noReply()
    }

    /** An early fault: waiting reads blocked rumble commands. */
    @Test
    fun `six waiting reads do not delay one OUT command`() {
        val h = harness()
        for (seqnum in 1..6) h.sendIn(seqnum, ep = 1)
        h.send(submit(7, UsbIp.DIR_OUT, 2, 8))
        repeat(7) { h.engine.nextSubmit() }
        h.engine.finish(7, length = 8)
        assertEquals(Ret(3, 7, 0, 8), h.reply().first)
        h.noReply()
    }
}
