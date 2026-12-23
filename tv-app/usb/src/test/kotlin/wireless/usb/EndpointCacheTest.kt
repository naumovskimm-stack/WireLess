package wireless.usb

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EndpointCacheTest {
    @Test
    fun `read once, and again after an interface change`() {
        var reads = 0
        var device = mapOf(0x81 to Urb.INTERRUPT)
        val cache = EndpointCache {
            reads++
            device
        }
        repeat(3) { assertEquals(Urb.INTERRUPT, cache[0x81]) }
        assertNull(cache[0x02])
        assertEquals(1, reads)

        device = mapOf(0x02 to Urb.BULK)
        cache.clear()
        assertNull(cache[0x81])
        assertEquals(Urb.BULK, cache[0x02])
        assertEquals(2, reads)
    }
}
