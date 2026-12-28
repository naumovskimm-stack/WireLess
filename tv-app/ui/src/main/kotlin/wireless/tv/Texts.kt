package wireless.tv

import wireless.usb.DeviceRow

/** The words under a device's name (docs/m3-look.md, the TV column). */
class Line(val text: String, val bad: Boolean = false)

/** `stalled`: on its way for more than 10 seconds. Protocol version 1 cannot say why. */
fun line(row: DeviceRow, pcName: String?, pcConnected: Boolean, stalled: Boolean): Line {
    val pc = pcName ?: "a PC"
    return when (row.code) {
        "available" -> Line("Not shared")
        "needs_permission" -> Line("Needs your OK. Switch off, then on")
        "enabled" -> Line(
            when {
                !pcConnected -> "Waiting for $pc"
                stalled -> "Ready"
                else -> "Connecting to $pc"
            },
        )
        "attached" -> Line("Shared with $pc")
        "error" -> Line(reasonText(row.reason), bad = true)
        "unsupported" -> Line("Not supported yet")
        "releasing" -> Line("Switching off")
        "controller_off" -> Line("Controller off")
        "away" -> Line("Not connected")
        else -> Line("Something went wrong", bad = true)
    }
}

fun reasonText(reason: String?) = when (reason) {
    "permission_denied" -> "Refused. Switch on to ask again"
    "claim_failed" -> "The TV is using this device"
    "storage_mounted" -> "Eject the drive on the TV first"
    "duplicate_key" -> "Two identical devices. Pick one here"
    "device_gone" -> "Unplugged"
    "refused", "timeout", "network" -> "Could not connect. Trying again"
    "driver_missing" -> "The USB driver is missing on the PC"
    "driver_error" -> "The PC's USB driver reported an error"
    "usb_stuck" -> "Unplug it and plug it in again"
    else -> "Something went wrong"
}
