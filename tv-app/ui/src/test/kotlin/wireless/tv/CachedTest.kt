package wireless.tv

import org.junit.Test
import kotlin.test.assertEquals

class CachedTest {
    @Test
    fun `read once, and again after a change`() {
        var address = "192.168.1.2"
        var reads = 0
        val cached = Cached {
            reads++
            address
        }
        assertEquals("192.168.1.2", cached.get())
        address = "192.168.1.9"
        assertEquals("192.168.1.2", cached.get())
        cached.clear()
        assertEquals("192.168.1.9", cached.get())
        assertEquals(2, reads)
    }
}
