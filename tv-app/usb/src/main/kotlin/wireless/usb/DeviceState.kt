package wireless.usb

/** The state flow in docs/design.md, "State flow". */
sealed interface DeviceState {
    data object Available : DeviceState
    data object NeedsPermission : DeviceState
    data object Enabled : DeviceState
    data object Attached : DeviceState
    data class Error(val reason: String) : DeviceState
    data object Unsupported : DeviceState
    data object Gone : DeviceState
}

sealed interface DeviceEvent {
    data class SwitchOn(val permitted: Boolean) : DeviceEvent
    data object SwitchOff : DeviceEvent
    /** Permission allowed and the device claimed. */
    data object Claimed : DeviceEvent
    data object PermissionDenied : DeviceEvent
    data class Failed(val reason: String) : DeviceEvent
    data object AttachOk : DeviceEvent
    data object ConnectionLost : DeviceEvent
    data object Unplugged : DeviceEvent
}

fun initialState(isochronous: Boolean): DeviceState =
    if (isochronous) DeviceState.Unsupported else DeviceState.Available

/** Events that do not apply to a state leave it unchanged. */
fun DeviceState.on(event: DeviceEvent): DeviceState {
    if (event == DeviceEvent.Unplugged) return DeviceState.Gone
    return when (this) {
        DeviceState.Available -> when (event) {
            is DeviceEvent.SwitchOn -> if (event.permitted) DeviceState.Enabled else DeviceState.NeedsPermission
            else -> this
        }
        DeviceState.NeedsPermission -> when (event) {
            DeviceEvent.Claimed -> DeviceState.Enabled
            DeviceEvent.PermissionDenied -> DeviceState.Error("permission_denied")
            is DeviceEvent.Failed -> DeviceState.Error(event.reason)
            DeviceEvent.SwitchOff -> DeviceState.Available
            else -> this
        }
        DeviceState.Enabled -> when (event) {
            DeviceEvent.AttachOk -> DeviceState.Attached
            DeviceEvent.SwitchOff -> DeviceState.Available
            is DeviceEvent.Failed -> DeviceState.Error(event.reason)
            else -> this
        }
        DeviceState.Attached -> when (event) {
            DeviceEvent.ConnectionLost -> DeviceState.Enabled
            DeviceEvent.SwitchOff -> DeviceState.Available
            else -> this
        }
        is DeviceState.Error -> when (event) {
            DeviceEvent.SwitchOff -> DeviceState.Available
            DeviceEvent.AttachOk -> DeviceState.Attached // a later attach worked
            is DeviceEvent.Failed -> DeviceState.Error(event.reason) // a later attach failed differently
            else -> this
        }
        DeviceState.Unsupported, DeviceState.Gone -> this
    }
}
