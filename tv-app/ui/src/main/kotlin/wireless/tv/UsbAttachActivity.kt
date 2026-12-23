package wireless.tv

import android.app.Activity
import android.hardware.usb.UsbManager
import android.os.Bundle

/**
 * Android can only hand over a plugged-in device by opening an activity. This one shows nothing,
 * passes the device to the service and closes, so the user stays on the screen they were on.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val attached = intent?.takeIf { it.action == UsbManager.ACTION_USB_DEVICE_ATTACHED }?.device()
        if (attached != null) ShareService.start(this, attached)
        finish() // Theme.NoDisplay requires this before onResume
    }
}
