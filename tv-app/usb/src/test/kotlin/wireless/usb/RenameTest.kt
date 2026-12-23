package wireless.usb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryNames : NameStore {
    var saved = linkedMapOf<String, String>()
    var saves = 0
    var fail = false
    override fun loadNames() = saved
    override fun saveNames(names: Map<String, String>) {
        if (fail) throw java.io.IOException("disk full")
        saves++
        saved = LinkedHashMap(names)
    }
}

private const val ONE = "/dev/bus/usb/001/041"
private const val TWO = "/dev/bus/usb/001/042"
private const val MAKER = "8BitDo Controller"
private const val AWAKE = "8BitDo Ultimate 2C Wireless Controller"

class RenameTest {
    private val host = FakeHost()
    private val store = MemoryStore()
    private val names = MemoryNames()
    private val log = mutableListOf<String>()
    private var changes = 0
    private fun newManager() = DeviceManager(host, store, log::add, { changes++ }, nameStore = names)
    private var manager = newManager()

    private fun on(name: String, serial: String?, productId: Int = 0x310a, title: String = MAKER) {
        if (serial != null) host.serials[name] = serial
        manager.plugged(UsbDesc(name, 0x2dc8, productId, title))
        manager.setEnabled(name, true)
        host.permitted += name
        manager.permission(name, true)
    }

    private fun device(name: String = ONE) = manager.snapshot().first { it.busid == "1-" + name.takeLast(3).toInt() }
    private fun title(id: String = ONE) = manager.rows().first { it.id == id }.title

    private fun rename(name: String?, at: String = ONE): RenameAnswer {
        val device = device(at)
        var answer: RenameAnswer? = null
        manager.setName(device.key, device.busid, name) { assertNull(answer); answer = it }
        return answer!!
    }

    @Test
    fun `set, clear, empty and the maker's own name`() {
        on(ONE, "AAA111")
        assertEquals(MAKER, device().originalName)
        for (clear in listOf(null, "", "  \t ", "\u200B", " $MAKER ")) {
            assertEquals("Blue", (rename("Blue") as RenameAnswer.Device).view.name)
            assertEquals("Blue", title())
            val view = (rename(clear) as RenameAnswer.Device).view
            assertEquals(MAKER to MAKER, view.name to view.originalName, "cleared by [$clear]")
            assertTrue(names.saved.isEmpty())
        }
        rename("Blue")
        val saves = names.saves
        rename("Blue")
        assertEquals(saves, names.saves, "nothing changed")
        assertEquals(mapOf("2dc8:AAA111" to "Blue"), names.saved.toMap())
        assertEquals(MAKER, store.saved["2dc8:310a:AAA111"], "the switch keeps the maker's name")
    }

    @Test
    fun `typed names are cleaned`() {
        assertEquals("a b c", cleanName("  a\t\nb \u00A0\u2028c  "))
        assertEquals("ab", cleanName("a\u0000\u202E\uE000\uD800\u0378b"))
        assertEquals("x".repeat(39), cleanName("x".repeat(39) + " tail"))
        assertEquals("\uD83C\uDFAE".repeat(40), cleanName("\uD83C\uDFAE".repeat(41)))
        assertEquals("<b>Żółw</b>", cleanName("<b>Żółw</b>"))
    }

    @Test
    fun `one serial has one name in both controller modes`() {
        on(ONE, "AAA111")
        rename("Blue")
        manager.unplugged(ONE)
        assertEquals("Blue", manager.rows().single().title, "also while it is away")
        on(TWO, "AAA111", 0x301c, AWAKE)
        assertEquals("Blue", device(TWO).name)
        assertEquals(AWAKE, device(TWO).originalName)
    }

    @Test
    fun `no rename without a usable serial`() {
        manager.plugged(UsbDesc(ONE, 0x2dc8, 0x310a, MAKER))
        assertNull(device().originalName)
        assertEquals(RenameAnswer.CannotRename, rename("Blue"), "serial not known yet")
        manager.unplugged(ONE)
        for (serial in listOf(null, "AB\tCD", "AB\u0007CD")) {
            host.serials.clear()
            on(ONE, serial)
            assertNull(device().originalName)
            assertEquals(RenameAnswer.CannotRename, rename("Blue"), "serial $serial")
            manager.unplugged(ONE)
        }
        assertTrue(names.saved.isEmpty())
    }

    @Test
    fun `a wrong key or bus ID is unknown`() {
        on(ONE, "AAA111")
        var answer: RenameAnswer? = null
        manager.setName("2dc8:310a:OTHER", "1-41", "Blue") { answer = it }
        assertEquals(RenameAnswer.Unknown, answer)
        manager.setName(device().key, "1-99", "Blue") { answer = it }
        assertEquals(RenameAnswer.Unknown, answer)
    }

    @Test
    fun `twins show the maker's name until one leaves`() {
        on(ONE, "SAME")
        rename("Blue")
        on(TWO, "SAME")
        for (name in listOf(ONE, TWO)) {
            assertEquals(MAKER, device(name).name)
            assertNull(device(name).originalName)
            assertEquals(RenameAnswer.CannotRename, rename("Red", name))
        }
        manager.unplugged(TWO)
        assertEquals("Blue", device().name)
        assertEquals(MAKER, device().originalName)
    }

    @Test
    fun `two controllers keep their own names after replug, restart and permission`() {
        on(ONE, "AAA111")
        on(TWO, "BBB222")
        rename("Blue", ONE)
        rename("Red", TWO)
        manager = newManager()
        host.permitted.clear()
        manager.plugged(UsbDesc(TWO, 0x2dc8, 0x310a, MAKER), atStart = true)
        assertEquals(MAKER, device(TWO).name, "Android hides the serial until it is approved")
        host.serials[TWO] = "AAA111"
        host.permitted += TWO
        manager.permission(TWO, true)
        assertEquals("Blue", device(TWO).name)
    }

    @Test
    fun `the name set longest ago goes first`() {
        for (i in 1..101) {
            on(ONE, "S$i")
            rename("Pad $i")
            manager.unplugged(ONE)
        }
        assertEquals(100, names.saved.size)
        assertEquals("2dc8:S2", names.saved.keys.first())
        assertEquals("2dc8:S101", names.saved.keys.last())
    }

    @Test
    fun `renaming leaves state, claim and session alone`() {
        on(ONE, "AAA111")
        var dropped = false
        manager.open("1-41") { dropped = true }
        manager.attachResult("1-41", true, null)
        val before = device()
        changes = 0
        rename("Blue")
        assertEquals(before.copy(name = "Blue"), device())
        assertEquals(1, changes)
        assertEquals(1, host.claims.size)
        assertEquals(0, host.closedDevices + host.closedEngines)
        assertTrue(!dropped)
    }

    @Test
    fun `a failed save keeps the old name, and the typed name is never logged`() {
        on(ONE, "SECRET1234")
        rename("Blue")
        names.fail = true
        assertEquals(RenameAnswer.CannotRename, rename("Green"))
        assertEquals("Blue", device().name)
        assertTrue(log.any { it == "renamed 2dc8:310a:…34" })
        assertTrue(log.none { "Blue" in it || "Green" in it || "SECRET" in it })
    }

    @Test
    fun `an awake controller with the receiver's ID is not taken for off`() {
        manager.plugged(UsbDesc(ONE, 0x2dc8, 0x301c, "IDLE"))
        assertEquals("controller off", manager.rows().single().state)
        assertTrue(manager.snapshot().isEmpty())
        manager.unplugged(ONE)

        on(ONE, "AAA111")
        manager.open("1-41") {}
        manager.attachResult("1-41", true, null)
        host.asked.clear()
        manager.plugged(UsbDesc(TWO, 0x2dc8, 0x301c, AWAKE))
        val row = manager.rows().first { it.id == TWO }
        assertTrue(row.switchable)
        assertEquals("off", row.state)
        assertEquals(listOf("1-41", "1-42"), manager.snapshot().map { it.busid })
        manager.setEnabled(TWO, true)
        assertEquals(listOf(TWO), host.asked)
        host.serials[TWO] = "BBB222"
        host.permitted += TWO
        manager.permission(TWO, true)
        assertEquals("enabled", device(TWO).state)
        assertEquals("attached", device(ONE).state)
    }
}
