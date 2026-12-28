package wireless.usb

/** What a device is, only to pick its icon (docs/m3-look.md section 2). */
private val CONTROLLER_VENDORS = setOf(0x045e, 0x054c, 0x057e, 0x0e6f, 0x0f0d, 0x20d6, 0x28de, 0x2dc8)

/** Makers of wireless receivers whose controller can be off (see the idle IDs). */
private val RECEIVER_VENDORS = setOf(0x2dc8)

/** FTDI, Silicon Labs, QinHeng (CH340) and Prolific. */
private val SERIAL_VENDORS = setOf(0x0403, 0x10c4, 0x1a86, 0x067b)

private const val CLASS_CDC = 0x02
private const val CLASS_HID = 0x03
private const val CLASS_STORAGE = 0x08
private const val CLASS_CDC_DATA = 0x0a
private const val CLASS_VENDOR = 0xff

/** A HID boot interface: protocol 1 is a keyboard, 2 is a mouse. */
private fun UsbInterface.isBoot(protocol: Int) = cls == CLASS_HID && subClass == 1 && this.protocol == protocol

/**
 * One of "controller", "keyboard", "drive", "serial" or "other". The order matters: the 8BitDo
 * controller has an Xbox-type interface and also a boot keyboard one.
 */
fun kindOf(vendorId: Int, interfaces: List<UsbInterface>): String {
    val xbox = interfaces.any { it.cls == CLASS_VENDOR && (it.subClass == 0x5d || it.subClass == 0x47) }
    val plainHid = interfaces.any { it.cls == CLASS_HID } && interfaces.none { it.isBoot(1) || it.isBoot(2) }
    return when {
        xbox || (vendorId in CONTROLLER_VENDORS && plainHid) -> "controller"
        interfaces.any { it.isBoot(1) } -> "keyboard"
        interfaces.any { it.cls == CLASS_STORAGE } -> "drive"
        vendorId in SERIAL_VENDORS || interfaces.any { it.cls == CLASS_CDC || it.cls == CLASS_CDC_DATA } -> "serial"
        else -> "other"
    }
}

/** The icon for a device that is away, of which only the maker is known. */
fun awayKind(vendorId: Int) = if (vendorId in RECEIVER_VENDORS) "controller" else "other"
