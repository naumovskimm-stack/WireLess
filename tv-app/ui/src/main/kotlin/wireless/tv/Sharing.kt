package wireless.tv

import wireless.control.PairingView
import wireless.usb.DeviceRow

/** What the screen shows. */
class Status(
    val rows: List<DeviceRow>,
    /** Name of the paired PC, or null. */
    val pcName: String?,
    val pcConnected: Boolean,
    val pairing: PairingView,
    val tvAddress: String,
    val problem: String?,
)

/** What the screen needs from the service; the preview and the tests use a fake. */
interface Sharing {
    fun status(): Status
    fun setEnabled(id: String, on: Boolean)
    fun openPairing()
    fun closePairing()
    fun allow(code: String)
    fun deny(code: String)
    fun forgetPc()

    /** The log for reading on screen, newest first. */
    fun recentEvents(): List<String>
}
