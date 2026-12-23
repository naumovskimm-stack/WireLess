package wireless.tv

import wireless.control.PairingView
import wireless.usb.DeviceRow

/** Example data for the preview build and the tests. Nothing here touches USB or the network. */
class FakeSharing(
    var rows: List<DeviceRow> = typical,
    var pcName: String? = "Gaming PC",
    var pcConnected: Boolean = true,
    var pairing: PairingView = PairingView.Closed,
    var problem: String? = null,
) : Sharing {
    val calls = mutableListOf<String>()

    override fun status() = Status(rows, pcName, pcConnected, pairing, "192.168.1.20", problem)

    override fun setEnabled(id: String, on: Boolean) {
        calls += "set $id $on"
        rows = rows.map {
            if (it.id == id) row(it.id, it.title, if (on) "attached" else "available", on = on) else it
        }
    }

    override fun openPairing() {
        calls += "openPairing"
        pairing = PairingView.Waiting
    }

    override fun closePairing() {
        calls += "closePairing"
        pairing = PairingView.Closed
    }

    override fun allow(code: String) {
        calls += "allow"
        pairing = PairingView.Closed
    }

    override fun deny(code: String) {
        calls += "deny"
        pairing = PairingView.Closed
    }

    override fun forgetPc() {
        calls += "forget"
        pcName = null
        pcConnected = false
    }

    var events = (40 downTo 1).map { "2026-01-01 12:00:${"%02d".format(it)} example event $it" }

    override fun recentEvents() = events

    companion object {
        fun row(
            id: String,
            title: String,
            code: String,
            on: Boolean = code in setOf("needs_permission", "enabled", "attached", "error", "away"),
            reason: String? = null,
            switchable: Boolean = code !in setOf("unsupported", "releasing"),
            kind: String = "controller",
        ) = DeviceRow(id, title, "2dc8:310a", code, on, switchable, code, reason, kind)

        /** The devices of the design picture, for comparing the two. */
        val picture get() = listOf(
            row("k", "Keyboard", "attached", kind = "keyboard"),
            row("d", "Flash drive", "attached", kind = "drive"),
            row("c", "Controller", "available", kind = "controller"),
            row("s", "Serial adapter", "available", kind = "serial"),
        )

        val typical = listOf(
            row("a", "Game controller", "attached"),
            row("b", "Racing wheel", "available", kind = "other"),
            row("c", "Flight stick", "needs_permission"),
        )

        val states = listOf(
            row("a", "Switched off", "available"),
            row("b", "Waiting for permission", "needs_permission"),
            row("c", "On its way", "enabled"),
            row("d", "In use", "attached"),
            row("e", "Webcam", "unsupported", reason = "audio or video streaming", kind = "other"),
            row("f", "Being released", "releasing"),
            row("g", "Wireless receiver", "controller_off", on = true),
            row("h", "Unplugged pad", "away"),
        )

        val reasons = listOf(
            "permission_denied", "claim_failed", "storage_mounted", "duplicate_key", "device_gone",
            "timeout", "driver_missing", "driver_error", "usb_stuck", "anything_else",
        ).mapIndexed { i, reason ->
            row("r$i", "Device ${i + 1}", "error", on = reason != "permission_denied", reason = reason)
        }
    }
}
