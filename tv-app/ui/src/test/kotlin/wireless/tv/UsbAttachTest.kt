package wireless.tv

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Waking the controller must not bring a WireLess screen over what the user is watching. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbAttachTest {
    @Test
    fun anAttachedDeviceGoesToTheServiceAndNoScreenOpens() {
        val device = Shadow.newInstanceOf(UsbDevice::class.java)
        val intent = Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

        val activity = Robolectric.buildActivity(UsbAttachActivity::class.java, intent).create().get()

        assertTrue(activity.isFinishing)
        val started = shadowOf(activity.application)
        val service = started.nextStartedService
        assertEquals(ShareService::class.java.name, service.component?.className)
        assertSame(device, service.device())
        assertNull(started.nextStartedActivity)
    }
}
