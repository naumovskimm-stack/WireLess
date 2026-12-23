package wireless.usb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class FakeHost : UsbHost {
    val permitted = mutableSetOf<String>()
    val asked = mutableListOf<String>()
    val claims = mutableListOf<String>()
    var closedDevices = 0
    var closedEngines = 0
    var serials = mutableMapOf<String, String>()
    var failClaim = false
    var leak = false
    var engines = 0
    var interfaces = testDevice.interfaces

    val gone = mutableSetOf<String>()

    override fun isPresent(name: String) = name !in gone
    override fun hasPermission(name: String) = name in permitted
    override fun requestPermission(name: String) {
        asked += name
    }

    override fun systemAsksOnAttach(vendorId: Int, productId: Int) = productId == 0x310a
    override fun serial(name: String) = serials[name]
    override fun claim(name: String): ClaimedDevice? {
        if (failClaim) return null
        claims += name
        val (bus, dev) = name.split('/').takeLast(2).map(String::toInt)
        return object : ClaimedDevice {
            override val info = testDevice.copy(busid = "$bus-$dev", busnum = bus, devnum = dev, interfaces = interfaces)
            override val endpoints = setOf(0x81, 0x02)
            override fun newEngine(): ClosableEngine = object : ClosableEngine {
                init {
                    engines++
                }

                override val leaked get() = leak

                override fun submit(request: Command.Submit, done: (Completion) -> Unit) = done(Completion(0, 0))
                override fun cancel(seqnum: Int) {}
                override fun close() {
                    closedEngines++
                }
            }

            override fun close() {
                closedDevices++
            }
        }
    }
}

internal class MemoryStore : EnabledStore {
    var saved = mapOf<String, String>()
    override fun load() = saved
    override fun save(devices: Map<String, String>) {
        saved = devices
    }
}

internal fun dongle(name: String, productId: Int = 0x310a) =
    UsbDesc(name, 0x2dc8, productId, if (productId == 0x310a) "8BitDo Controller" else "IDLE")

private const val FIRST = "/dev/bus/usb/001/038"
private const val SECOND = "/dev/bus/usb/001/040"
private const val IDLE = "/dev/bus/usb/001/039"

class DeviceManagerTest {
    private val host = FakeHost()
    private val store = MemoryStore()
    private val log = mutableListOf<String>()
    private val manager = DeviceManager(host, store, log::add)

    private fun row() = manager.rows().single()

    private fun switchOnAndAllow(name: String) {
        manager.plugged(dongle(name), atStart = true)
        manager.setEnabled(name, true)
        host.permitted += name
        manager.permission(name, true)
    }

    @Test
    fun `switch on asks at once, then claims`() {
        manager.plugged(dongle(FIRST))
        assertEquals("off", row().state)
        manager.setEnabled(FIRST, true)
        assertEquals(listOf(FIRST), host.asked)
        assertTrue(row().state.startsWith("waiting for OK"))
        assertTrue(log.any { it.endsWith("-> needs_permission") })
        assertTrue(store.saved.isEmpty(), "a provisional key is never stored")
        host.permitted += FIRST
        manager.permission(FIRST, true)
        assertEquals("ready for the PC", row().state)
        assertEquals(setOf("2dc8:310a:-"), store.saved.keys)
        assertEquals(listOf("1-38"), manager.exported().map { it.busid })
    }

    @Test
    fun `denied and failed claim end in error, and switching off clears it`() {
        manager.plugged(dongle(FIRST))
        manager.setEnabled(FIRST, true)
        manager.permission(FIRST, false)
        assertEquals("problem: permission denied", row().state)
        manager.setEnabled(FIRST, false)
        assertEquals("off", row().state)
        host.permitted += FIRST
        host.failClaim = true
        manager.setEnabled(FIRST, true)
        assertEquals("problem: claim failed", row().state)
    }

    @Test
    fun `one session at a time, and switch off drops it`() {
        switchOnAndAllow(FIRST)
        var dropped = false
        val open = assertNotNull(manager.open("1-38") { dropped = true })
        assertNull(manager.open("1-38") {})
        assertEquals("ready for the PC", row().state, "not attached until the PC says so")
        manager.attachResult("1-38", true, null)
        assertEquals("in use by the PC", row().state)
        assertTrue(manager.attached)
        manager.setEnabled(FIRST, false)
        assertTrue(dropped)
        assertEquals(1, host.closedEngines)
        assertEquals(1, host.closedDevices)
        open.close() // the session ends afterwards
        assertEquals("off", row().state)
        assertEquals(1, host.closedEngines)
        assertTrue(manager.exported().isEmpty())
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun `lost connection goes back to ready`() {
        switchOnAndAllow(FIRST)
        assertNotNull(manager.open("1-38") {}).close()
        assertEquals("ready for the PC", row().state)
        assertTrue(!manager.attached)
    }

    @Test
    fun `a claimed device with leaked requests is not reused`() {
        switchOnAndAllow(FIRST)
        host.leak = true
        assertNotNull(manager.open("1-38") {}).close()
        assertEquals("problem: usb stuck", row().state)
        assertEquals(1, host.closedDevices)
        assertNull(manager.open("1-38") {})
        assertEquals(1, host.engines)

        host.leak = false
        manager.setEnabled(FIRST, false)
        manager.setEnabled(FIRST, true)
        assertEquals("ready for the PC", row().state)
        assertEquals(2, host.claims.size)
    }

    @Test
    fun `attached needs both a session and the PC's confirmation`() {
        switchOnAndAllow(FIRST)
        manager.attachResult("1-38", true, null) // no session yet
        assertEquals("enabled", manager.snapshot().single().state)
        val open = assertNotNull(manager.open("1-38") {})
        manager.attachResult("1-38", true, null)
        assertEquals("attached", manager.snapshot().single().state)
        open.close()
        assertEquals("enabled", manager.snapshot().single().state)
    }

    @Test
    fun `a failed attach is shown and can be retried`() {
        switchOnAndAllow(FIRST)
        manager.attachResult("1-38", false, "nonsense")
        assertEquals("driver_error", manager.snapshot().single().reason)
        assertEquals(1, manager.exported().size)
        assertNotNull(manager.open("1-38") {})
        manager.attachResult("1-38", true, null)
        assertEquals("attached", manager.snapshot().single().state)
    }

    @Test
    fun `switching off asks the PC to detach first`() {
        var answer: (() -> Unit)? = null
        manager.detacher = { _, _, done -> answer = done }
        switchOnAndAllow(FIRST)
        var dropped = false
        assertNotNull(manager.open("1-38") { dropped = true })
        manager.setEnabled(FIRST, false)
        assertEquals("switching off", row().state)
        assertTrue(!dropped)
        assertTrue(manager.exported().isEmpty())
        assertTrue(store.saved.isEmpty())
        manager.setEnabled(FIRST, true) // ignored until the release is done
        assertNotNull(answer).invoke()
        assertTrue(dropped)
        assertEquals("off", row().state)
    }

    @Test
    fun `closing a device does not block the caller`() {
        val queued = ArrayDeque<Runnable>()
        val slow = DeviceManager(host, store, worker = { queued.addLast(it) })
        host.permitted += FIRST
        slow.plugged(dongle(FIRST))
        slow.setEnabled(FIRST, true)
        assertNotNull(slow.open("1-38") {})
        slow.setEnabled(FIRST, false)
        assertEquals("switching off", slow.rows().single().state)
        assertEquals("releasing", slow.rows().single().code)
        assertEquals(0, host.closedEngines)
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertEquals("off", slow.rows().single().state)
        assertEquals(1, host.closedEngines)
        assertEquals(1, host.closedDevices)
    }

    @Test
    fun `an old attach message for a gone device adds no row`() {
        host.gone += FIRST
        manager.plugged(dongle(FIRST))
        assertTrue(manager.rows().isEmpty())
        assertTrue(host.asked.isEmpty())
    }

    @Test
    fun `the PC switches by busid, and the key must still match`() {
        val answers = mutableListOf<SwitchAnswer>()
        fun last() = (answers.last() as SwitchAnswer.Device).view
        host.permitted += listOf(FIRST, SECOND)
        manager.plugged(dongle(FIRST))
        manager.setDevice("2dc8:310a:?", "1-38", true, answers::add)
        assertEquals("enabled", last().state)
        manager.setDevice("2dc8:310a:?", "1-38", false, answers::add) // the key changed with the serial
        assertEquals(SwitchAnswer.Unknown, answers.last())
        manager.setDevice("2dc8:310a:-", "1-38", false, answers::add)
        assertEquals("available", last().state)
        manager.setDevice("2dc8:310a:-", "1-39", true, answers::add)
        assertEquals(SwitchAnswer.Unknown, answers.last())
        // Two units with the same key are told apart by busid.
        manager.plugged(dongle(SECOND))
        manager.setEnabled(SECOND, true)
        manager.setDevice("2dc8:310a:-", "1-40", false, answers::add)
        assertEquals("1-40", last().busid)
        assertEquals("available", last().state)
    }

    @Test
    fun `unplugged while being switched off answers unknown`() {
        val answers = mutableListOf<SwitchAnswer>()
        var detached: (() -> Unit)? = null
        manager.detacher = { _, _, done -> detached = done }
        switchOnAndAllow(FIRST)
        assertNotNull(manager.open("1-38") {})
        manager.setDevice("2dc8:310a:-", "1-38", false, answers::add)
        manager.unplugged(FIRST)
        detached!!()
        assertEquals(listOf<SwitchAnswer>(SwitchAnswer.Unknown), answers)
        assertEquals(1, host.closedDevices)
        assertEquals(1, host.closedEngines)
    }

    @Test
    fun `dongle goes idle and returns with a new bus ID`() {
        switchOnAndAllow(FIRST)
        var dropped = false
        assertNotNull(manager.open("1-38") { dropped = true })

        manager.unplugged(FIRST)
        assertTrue(dropped)
        assertEquals("not connected", row().state)

        manager.plugged(dongle(IDLE, 0x301c))
        assertEquals("controller off", row().state)
        assertTrue(row().on)
        assertTrue(manager.exported().isEmpty())

        manager.unplugged(IDLE)
        host.asked.clear()
        manager.plugged(dongle(SECOND))
        assertTrue(row().state.startsWith("waiting for OK"))
        assertTrue(host.asked.isEmpty(), "Android shows its own prompt for this device")
        host.permitted += SECOND
        manager.permission(SECOND, true)
        assertEquals(listOf("1-40"), manager.exported().map { it.busid })
    }

    @Test
    fun `stored switch is restored at start`() {
        store.saved = mapOf("2dc8:310a:-" to "8BitDo Controller")
        val restored = DeviceManager(host, store)
        restored.plugged(dongle(FIRST), atStart = true)
        assertEquals(listOf(FIRST), host.asked)
        host.permitted += FIRST
        restored.permission(FIRST, true)
        assertEquals("ready for the PC", restored.rows().single().state)
        assertEquals("enabled", restored.rows().single().code)
    }

    @Test
    fun `another unit of the same model stays off`() {
        store.saved = mapOf("2dc8:310a:AAA111" to "8BitDo Controller")
        val restored = DeviceManager(host, store)
        host.permitted += FIRST
        host.serials[FIRST] = "BBB222"
        restored.plugged(dongle(FIRST))
        assertTrue(host.claims.isEmpty())
        assertEquals("off", restored.rows().first { it.id == FIRST }.state)
    }

    @Test
    fun `away device can be switched off`() {
        switchOnAndAllow(FIRST)
        manager.unplugged(FIRST)
        manager.setEnabled(row().id, false)
        assertTrue(manager.rows().isEmpty())
        assertTrue(store.saved.isEmpty())
    }

    @Test
    fun `unsupported devices cannot be switched on`() {
        manager.plugged(UsbDesc(FIRST, 1, 2, "Webcam", "audio or video streaming"))
        manager.setEnabled(FIRST, true)
        assertEquals("not supported: audio or video streaming", row().state)
        assertTrue(!row().switchable)
        assertTrue(host.asked.isEmpty())
    }

    /** Two controllers of one model, each with its own serial, both switched on. */
    private fun twins() {
        host.serials[FIRST] = "AAA111"
        host.serials[SECOND] = "BBB222"
        switchOnAndAllow(FIRST)
        switchOnAndAllow(SECOND)
    }

    @Test
    fun `with both twins plugged, switching one off leaves the other stored`() {
        twins()
        manager.setEnabled(SECOND, false)
        assertEquals(setOf("2dc8:310a:AAA111"), store.saved.keys)
        assertEquals(2, manager.rows().size)
    }

    @Test
    fun `a twin that is away keeps its own row next to the one that is on`() {
        twins()
        manager.unplugged(SECOND)
        assertEquals(listOf(FIRST, "2dc8:310a:BBB222"), manager.rows().map { it.id })
        assertEquals("not connected", manager.rows()[1].state)

        // Its receiver takes over while the controller sleeps.
        manager.plugged(dongle(IDLE, 0x301c))
        assertEquals(listOf("ready for the PC", "controller off"), manager.rows().map { it.state })
        assertTrue(manager.rows().none { it.title == "IDLE" || it.maker == "IDLE" })
    }

    @Test
    fun `switching off a twin that was not approved yet keeps the other one's switch`() {
        host.serials[FIRST] = "AAA111"
        switchOnAndAllow(FIRST)
        manager.plugged(dongle(SECOND))
        manager.setEnabled(SECOND, true)
        manager.setEnabled(SECOND, false)
        assertEquals(setOf("2dc8:310a:AAA111"), store.saved.keys)
    }

    @Test
    fun `a receiver with nothing stored is not titled IDLE`() {
        manager.plugged(dongle(IDLE, 0x301c))
        assertEquals("Wireless receiver", row().title)
        assertEquals("controller off", row().state)
    }

    @Test
    fun `an unchanged device is not saved again`() {
        var saves = 0
        val counting = object : EnabledStore {
            override fun load() = mapOf("2dc8:310a:-" to "8BitDo Controller")
            override fun save(devices: Map<String, String>) {
                saves++
            }
        }
        val restored = DeviceManager(host, counting)
        host.permitted += FIRST
        restored.plugged(dongle(FIRST))
        assertEquals("ready for the PC", restored.rows().single().state)
        assertEquals(0, saves)
    }

    @Test
    fun `serial numbers are masked in the log`() {
        host.serials[FIRST] = "SECRET1234"
        switchOnAndAllow(FIRST)
        manager.open("1-38") {}
        assertTrue(log.none { "SECRET1234" in it })
        assertEquals("2dc8:310a:…34", redact("2dc8:310a:SECRET1234"))
    }
}
