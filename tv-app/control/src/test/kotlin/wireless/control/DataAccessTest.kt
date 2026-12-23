package wireless.control

import wireless.usb.DeviceManager
import wireless.usb.UsbServer
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The data port follows the control connection (protocol.md section 6). */
class DataAccessTest {
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
    }

    /** True if the data port answers a device list request. */
    private fun served(port: Int): Boolean = Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
        socket.soTimeout = 2_000
        try {
            socket.getOutputStream().write(byteArrayOf(0x01, 0x11, 0x80.toByte(), 0x05, 0, 0, 0, 0))
            socket.getInputStream().read() >= 0
        } catch (_: IOException) {
            false
        }
    }

    @Test
    fun `serves only while the paired PC is connected`() {
        val store = MemoryPaired()
        val manager = DeviceManager(FakeUsb(), MemoryEnabled())
        val listener = object : ControlListener {
            override fun dropSessions() {}
        }
        ControlServer(0, testIdentity("tv"), "tv-1", "TV", "t", store, manager, listener).use { control ->
            UsbServer(0, manager, { control.peer }).use { data ->
                assertFalse(served(data.port), "served with no PC")
                store.paired = PairedPc("pc-1", "PC", testIdentity("pc").fingerprint.toHex(), 0)
                val context = SSLContext.getInstance("TLSv1.3")
                context.init(testIdentity("pc").keys, arrayOf(trustAll), null)
                val pc = context.socketFactory.createSocket("127.0.0.1", control.port) as SSLSocket
                pc.outputStream.write(frame("hello", "v" to VERSION, "device_id" to "pc-1", "name" to "PC"))
                pc.outputStream.flush()
                repeat(200) { if (control.peer == null) Thread.sleep(10) }
                assertTrue(served(data.port), "refused the paired PC")
                pc.close()
                repeat(200) { if (control.peer != null) Thread.sleep(10) }
                assertFalse(served(data.port), "served after the control connection was lost")
            }
        }
        manager.shutdown()
    }
}
