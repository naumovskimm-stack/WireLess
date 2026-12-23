package wireless.usb

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class EventLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun theNewestComeFirstAlsoAcrossTheOldFile() {
        val file = File(folder.root, "wireless.log")
        File(file.path + ".1").writeText((1..150).joinToString("") { "old $it\n" })
        file.writeText((1..120).joinToString("") { "new $it\n" })
        val lines = EventLog(file).recent()
        assertEquals(200, lines.size)
        assertEquals("new 120", lines.first())
        assertEquals("old 71", lines.last())
        assertEquals(emptyList(), EventLog(File(folder.root, "none")).recent())
    }

    @Test
    fun serialsAndForeignAddressesAreLeftOut() {
        val at = "2026-12-22 10:11:12.345"
        fun shown(message: String) = forScreen("$at $message").removePrefix("2026-12-22 10:11:12 ")
        assertEquals("2dc8:310a attached", shown("2dc8:310a:…82 attached"))
        assertEquals("plugged 2dc8:310a /dev/bus/usb/001/038", shown("plugged 2dc8:310a:? /dev/bus/usb/001/038"))
        assertEquals("control: PC connected from 192.168.1.5", shown("control: PC connected from 192.168.1.5"))
        assertEquals("refused connection from …", shown("refused connection from 192.168.1.99"))
        assertEquals("accept failed: /[…]:3240", shown("accept failed: /[fe80::1ff:fe23:4567:890a%wlan0]:3240"))
        assertFalse("abcdef0123456789" in shown("something abcdef0123456789abcdef"))
    }
}
