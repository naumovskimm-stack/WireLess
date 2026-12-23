package wireless.control

import wireless.usb.ClaimedDevice
import wireless.usb.ClosableEngine
import wireless.usb.Command
import wireless.usb.Completion
import wireless.usb.DeviceInfo
import wireless.usb.EnabledStore
import wireless.usb.UsbInterface
import wireless.usb.UsbDesc
import wireless.usb.UsbHost
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap

/** Throwaway test keys made with keytool; never used outside tests. */
fun testKeys(name: String): Pair<PrivateKey, X509Certificate> {
    val store = KeyStore.getInstance("PKCS12")
    FakeUsb::class.java.getResourceAsStream("/$name.p12")!!.use { store.load(it, "testtest".toCharArray()) }
    return store.getKey("identity", "testtest".toCharArray()) as PrivateKey to
        store.getCertificate("identity") as X509Certificate
}

fun testIdentity(name: String) = testKeys(name).let { (key, certificate) ->
    Identity(arrayOf(FixedKey(key, certificate)), certificate)
}

class MemoryPaired : PairedStore {
    @Volatile override var paired: PairedPc? = null
}

class MemoryEnabled : EnabledStore {
    @Volatile private var saved = mapOf<String, String>()
    override fun load() = saved
    override fun save(devices: Map<String, String>) {
        saved = devices
    }
}

/** USB devices that exist only in memory. A control transfer answers with zero bytes. */
class FakeUsb : UsbHost {
    val devices = ConcurrentHashMap<String, UsbDesc>()
    val serials = ConcurrentHashMap<String, String>()

    fun device(bus: Int, dev: Int, productId: Int = 0x310a, name: String = "Test controller"): UsbDesc {
        val desc = UsbDesc("/dev/bus/usb/%03d/%03d".format(bus, dev), 0x2dc8, productId, name)
        devices[desc.name] = desc
        return desc
    }

    override fun isPresent(name: String) = devices.containsKey(name)
    override fun hasPermission(name: String) = true
    override fun requestPermission(name: String) {}
    override fun systemAsksOnAttach(vendorId: Int, productId: Int) = false
    override fun serial(name: String) = serials[name]

    override fun claim(name: String): ClaimedDevice {
        val desc = devices.getValue(name)
        val (bus, dev) = name.split('/').takeLast(2).map(String::toInt)
        return object : ClaimedDevice {
            override val info = DeviceInfo(
                path = name, busid = "$bus-$dev", busnum = bus, devnum = dev, speed = 2,
                vendorId = desc.vendorId, productId = desc.productId, bcdDevice = 0x0100,
                deviceClass = 0, deviceSubClass = 0, deviceProtocol = 0, configurationValue = 1,
                numConfigurations = 1, interfaces = listOf(UsbInterface(3, 0, 0)),
            )
            override val endpoints = setOf(0x81, 0x02)
            override fun newEngine() = object : ClosableEngine {
                override val leaked = false
                override fun submit(request: Command.Submit, done: (Completion) -> Unit) = done(Completion(0, 0))
                override fun cancel(seqnum: Int) {}
                override fun close() {}
            }

            override fun close() {}
        }
    }
}
