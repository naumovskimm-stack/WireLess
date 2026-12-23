package wireless.usb

import kotlin.test.Test
import kotlin.test.assertEquals

class KindTest {
    private fun of(vendor: Int, vararg interfaces: UsbInterface) = kindOf(vendor, interfaces.toList())
    private fun i(cls: Int, subClass: Int = 0, protocol: Int = 0) = UsbInterface(cls, subClass, protocol)

    @Test
    fun `the real 8BitDo controller is a controller although it has a boot keyboard interface`() {
        // Interfaces of 2dc8:310a as Windows records them.
        assertEquals("controller", of(0x2dc8, i(0xff, 0x5d, 1), i(3, 1, 1), i(3)))
        // The same receiver with the controller off (2dc8:301c).
        assertEquals("controller", of(0x2dc8, i(3)))
    }

    @Test
    fun `each row of the table`() {
        assertEquals("controller", of(0x1234, i(0xff, 0x47, 0xd0)))
        assertEquals("controller", of(0x054c, i(3)))
        assertEquals("keyboard", of(0x046d, i(3, 1, 1), i(3)))
        assertEquals("drive", of(0x0781, i(8, 6, 80)))
        assertEquals("serial", of(0x2341, i(2, 2, 1), i(0x0a)))
        assertEquals("serial", of(0x1a86, i(0xff, 1, 2)))
    }

    @Test
    fun `anything else is other`() {
        assertEquals("other", of(0x1234, i(3)))
        assertEquals("other", of(0x045e, i(3, 1, 2)))
        assertEquals("other", of(0x1234, i(0xff, 0x01, 0x01)))
        assertEquals("other", of(0x1234))
    }

    @Test
    fun `away devices are guessed from the maker alone`() {
        assertEquals("controller", awayKind(0x2dc8))
        assertEquals("other", awayKind(0x046d))
    }
}
