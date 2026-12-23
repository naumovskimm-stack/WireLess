package wireless.usb

import wireless.usb.DeviceEvent.*
import wireless.usb.DeviceState.*
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceStateTest {
    private fun DeviceState.after(vararg events: DeviceEvent) = events.fold(this) { state, e -> state.on(e) }

    @Test
    fun `follows the spec state flow`() {
        assertEquals(Available, initialState(isochronous = false))
        assertEquals(Unsupported, initialState(isochronous = true))
        assertEquals(Unsupported, Unsupported.on(SwitchOn(true)))
        assertEquals(NeedsPermission, Available.on(SwitchOn(false)))
        assertEquals(Enabled, Available.on(SwitchOn(true)))
        assertEquals(Enabled, NeedsPermission.on(Claimed))
        assertEquals(Error("permission_denied"), NeedsPermission.on(PermissionDenied))
        assertEquals(Attached, Enabled.on(AttachOk))
        assertEquals(Enabled, Attached.on(ConnectionLost))
        assertEquals(Available, Attached.on(SwitchOff))
        assertEquals(Available, Enabled.on(SwitchOff))
        assertEquals(Error("claim_failed"), Enabled.on(Failed("claim_failed")))
        assertEquals(Available, Enabled.after(Failed("driver_error"), SwitchOff))
    }

    @Test
    fun `unplugging leaves any state`() {
        for (state in listOf(Available, NeedsPermission, Enabled, Attached, Error("x"), Unsupported)) {
            assertEquals(Gone, state.on(Unplugged))
        }
    }
}
