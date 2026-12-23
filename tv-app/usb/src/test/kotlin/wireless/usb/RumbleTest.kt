package wireless.usb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RumbleTest {
    private val sent = mutableListOf<ByteArray>()
    private var quiet = false
    private val engine = RumbleEngine(object : ClosableEngine {
        override fun submit(request: Command.Submit, done: (Completion) -> Unit) { sent += request.data }
        override fun cancel(seqnum: Int) = Unit
        override fun close() = Unit
    }) { quiet }

    private fun send(data: ByteArray, ep: Int = 5) = engine.submit(
        Command.Submit(1, 1, UsbIp.DIR_OUT, ep, 0, data.size, 0, 0, 4, ByteArray(8), data),
    ) {}

    private val rumble = byteArrayOf(0, 8, 0, 0x7f, 0x40, 0, 0, 0)

    @Test
    fun `vibration passes while on and is silenced while off`() {
        send(rumble)
        quiet = true
        send(rumble)
        quiet = false
        send(rumble)
        assertContentEquals(rumble, sent[0])
        assertContentEquals(byteArrayOf(0, 8, 0, 0, 0, 0, 0, 0), sent[1])
        assertContentEquals(rumble, sent[2])
    }

    @Test
    fun `stopping sends both motors off, only after a vibration`() {
        engine.stop()
        assertEquals(0, sent.size)
        send(rumble)
        send(byteArrayOf(1, 3, 6))
        engine.stop()
        assertContentEquals(byteArrayOf(0, 8, 0, 0, 0, 0, 0, 0), sent.last())
        assertContentEquals(rumble, sent[0])
    }

    @Test
    fun `other messages are never changed`() {
        quiet = true
        val light = byteArrayOf(1, 3, 6)
        send(light)
        send(rumble, ep = 0)
        assertContentEquals(light, sent[0])
        assertContentEquals(rumble, sent[1])
    }

    @Test
    fun `only XInput controllers can be switched`() {
        fun info(vararg i: UsbInterface) = DeviceInfo("", "1-1", 1, 1, 2, 1, 1, 0, 0, 0, 0, 1, 1, i.toList())
        assertTrue(canRumble(info(UsbInterface(0xFF, 0x5D, 0x01))))
        assertFalse(canRumble(info(UsbInterface(3, 0, 0))))
    }
}

class RumbleSwitchTest {
    private class Store : RumbleStore {
        var saved = setOf<String>()
        override fun loadRumbleOff() = saved
        override fun saveRumbleOff(ids: Set<String>) { saved = ids }
    }

    private val name = "/dev/bus/usb/001/041"
    private val host = FakeHost().apply { interfaces = listOf(UsbInterface(0xFF, 0x5D, 0x01)) }
    private val store = Store()

    private fun connected(): DeviceManager {
        val manager = DeviceManager(host, MemoryStore(), rumbleStore = store)
        host.serials[name] = "AAA111"
        manager.plugged(dongle(name))
        manager.setEnabled(name, true)
        host.permitted += name
        manager.permission(name, true)
        return manager
    }

    private fun DeviceManager.switch(on: Boolean): RenameAnswer {
        var answer: RenameAnswer? = null
        setRumble(snapshot().single().key, "1-41", on) { answer = it }
        return answer!!
    }

    @Test
    fun `the choice is offered, saved and kept`() {
        val first = connected()
        assertEquals(true, first.snapshot().single().rumble)
        assertEquals(false, (first.switch(false) as RenameAnswer.Device).view.rumble)
        assertEquals(setOf("2dc8:AAA111"), store.saved)
        assertEquals(false, connected().snapshot().single().rumble, "after a restart")
        first.switch(true)
        assertEquals(emptySet<String>(), store.saved)
    }

    @Test
    fun `not offered for other devices`() {
        host.interfaces = listOf(UsbInterface(3, 0, 0))
        val manager = connected()
        assertEquals(null, manager.snapshot().single().rumble)
        assertEquals(RenameAnswer.CannotRename, manager.switch(false))
    }
}
