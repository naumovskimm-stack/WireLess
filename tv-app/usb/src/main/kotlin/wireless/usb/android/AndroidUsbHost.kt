package wireless.usb.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Process
import wireless.usb.ClaimedDevice
import wireless.usb.ClosableEngine
import wireless.usb.DeviceInfo
import wireless.usb.EndpointCache
import wireless.usb.ReapResult
import wireless.usb.Urb
import wireless.usb.UrbDevice
import wireless.usb.UrbEngine
import wireless.usb.UsbDesc
import wireless.usb.UsbError
import wireless.usb.UsbHost
import wireless.usb.kindOf

/** The TV's own Bluetooth chip. It must never be shared. */
private val TV_BLUETOOTH = 0x0e8d to 0x7663

/** For the threads that carry controller data, so the TV's other work does not make them wait. */
fun urgentThread() = Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
private const val EAGAIN = 11

private fun UsbDevice.interfaces() = (0 until interfaceCount).map(::getInterface)
private fun UsbInterface.endpoints() = (0 until endpointCount).map(::getEndpoint)
private fun UsbInterface.isBluetooth() = interfaceClass == 0xE0 && interfaceSubclass == 1 && interfaceProtocol == 1

/** Null for devices that are not listed at all: hubs and Bluetooth adapters. */
fun describe(device: UsbDevice): UsbDesc? {
    val interfaces = device.interfaces()
    if (device.vendorId to device.productId == TV_BLUETOOTH) return null
    if (device.deviceClass == UsbConstants.USB_CLASS_HUB || interfaces.any { it.isBluetooth() }) return null
    val unsupported = when {
        interfaces.any { i -> i.endpoints().any { it.type == UsbConstants.USB_ENDPOINT_XFER_ISOC } } ->
            "audio or video streaming"
        // The TV may have it mounted; sharing it could damage its files.
        interfaces.any { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE } -> "storage drives"
        else -> null
    }
    val title = device.productName?.takeIf { it.isNotBlank() }
        ?: "USB device %04x:%04x".format(device.vendorId, device.productId)
    val kind = kindOf(
        device.vendorId,
        interfaces.map { wireless.usb.UsbInterface(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol) },
    )
    return UsbDesc(device.deviceName, device.vendorId, device.productId, title, unsupported, kind)
}

class AndroidUsbHost(
    private val context: Context,
    /** Broadcast action for the answer to a permission prompt. */
    private val permissionAction: String,
    /** vendor/product pairs listed in the app's USB_DEVICE_ATTACHED filter. */
    private val attachFilter: Set<Pair<Int, Int>>,
    private val log: (String) -> Unit,
) : UsbHost {
    private val usb = context.getSystemService(UsbManager::class.java)

    fun devices(): List<UsbDesc> = usb.deviceList.values.mapNotNull(::describe)

    override fun hasPermission(name: String) = usb.deviceList[name]?.let(usb::hasPermission) == true

    override fun requestPermission(name: String) {
        val device = usb.deviceList[name] ?: return
        val intent = Intent(permissionAction).setPackage(context.packageName)
        val answer = PendingIntent.getBroadcast(
            context, device.deviceId, intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        log("asking permission for $name")
        usb.requestPermission(device, answer)
    }

    override fun isPresent(name: String) = name in usb.deviceList

    override fun systemAsksOnAttach(vendorId: Int, productId: Int) = vendorId to productId in attachFilter

    override fun serial(name: String): String? =
        runCatching { usb.deviceList[name]?.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }

    override fun claim(name: String): ClaimedDevice? {
        val device = usb.deviceList[name] ?: return null
        val connection = runCatching { usb.openDevice(device) }.getOrNull() ?: return null
        val claimed = runCatching { Claimed(device, connection) }
        claimed.exceptionOrNull()?.let {
            log("claim failed: ${it.message}")
            connection.close()
        }
        return claimed.getOrNull()
    }

    private class Claimed(private val device: UsbDevice, private val connection: UsbDeviceConnection) : ClaimedDevice {
        private val fd = connection.fileDescriptor
        private var configuration = currentConfiguration()
        private val alternates = HashMap<Int, Int>()
        override val info: DeviceInfo
        override val endpoints: Set<Int>

        init {
            claimAll()
            val raw = connection.rawDescriptors ?: ByteArray(0)
            check(raw.size >= 18) { "no device descriptor" }
            fun u8(i: Int) = raw[i].toInt() and 0xff
            // deviceName is /dev/bus/usb/BBB/DDD
            val (bus, dev) = device.deviceName.split('/').takeLast(2).map(String::toInt)
            val busid = "$bus-$dev"
            val interfaces = device.interfaces().filter { it.alternateSetting == 0 }
            info = DeviceInfo(
                path = "/sys/devices/wireless/$busid",
                busid = busid,
                busnum = bus,
                devnum = dev,
                speed = Usbfs.speed(fd),
                vendorId = device.vendorId,
                productId = device.productId,
                bcdDevice = u8(12) or (u8(13) shl 8),
                deviceClass = device.deviceClass,
                deviceSubClass = device.deviceSubclass,
                deviceProtocol = device.deviceProtocol,
                configurationValue = configuration,
                numConfigurations = u8(17),
                interfaces = interfaces.map {
                    wireless.usb.UsbInterface(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol)
                },
            )
            endpoints = device.interfaces().flatMap { it.endpoints() }.map { it.address }.toSet()
        }

        private fun currentConfiguration(): Int {
            val value = ByteArray(1)
            val read = connection.controlTransfer(0x80, 0x08, 0, 0, value, 1, 1000)
            return if (read == 1) value[0].toInt() else 1
        }

        private fun claimAll() {
            for (i in device.interfaces().distinctBy { it.id }) {
                check(connection.claimInterface(i, true)) { "interface ${i.id} is busy" }
            }
        }

        override fun newEngine(): ClosableEngine = UrbEngine(Urbs(), urgent = ::urgentThread)

        override fun close() {
            device.interfaces().distinctBy { it.id }.forEach { connection.releaseInterface(it) }
            connection.close()
        }

        private inner class Urbs : UrbDevice {
            private val submitOut = IntArray(1)
            private val reapOut = IntArray(3)

            /** Asked for on every transfer, and only an interface or configuration change alters it. */
            private val types = EndpointCache {
                device.interfaces().filter { (alternates[it.id] ?: 0) == it.alternateSetting }
                    .flatMap { it.endpoints() }
                    .distinctBy { it.address }
                    .mapNotNull {
                        when (it.type) {
                            UsbConstants.USB_ENDPOINT_XFER_INT -> it.address to Urb.INTERRUPT
                            UsbConstants.USB_ENDPOINT_XFER_BULK -> it.address to Urb.BULK
                            else -> null
                        }
                    }
                    .toMap()
            }

            override fun endpointType(address: Int): Int? = types[address]

            override fun submit(type: Int, endpoint: Int, flags: Int, buffer: ByteArray): Long {
                val handle = Usbfs.submit(fd, type, endpoint, flags, buffer, submitOut)
                if (handle == 0L) throw UsbError(submitOut[0])
                return handle
            }

            override fun reap(timeoutMs: Int): ReapResult {
                val handle = Usbfs.reap(fd, timeoutMs, reapOut)
                return when {
                    handle != 0L -> ReapResult.Done(handle, reapOut[1], reapOut[2])
                    reapOut[0] == EAGAIN -> ReapResult.Nothing
                    else -> ReapResult.Gone
                }
            }

            override fun take(handle: Long) = Usbfs.take(handle)
            override fun discard(handle: Long) {
                Usbfs.discard(fd, handle)
            }

            override fun free(handle: Long) = Usbfs.free(handle)
            override fun clearHalt(endpoint: Int) = Usbfs.clearHalt(fd, endpoint) == 0

            override fun setConfiguration(value: Int): Boolean {
                // Already active. Setting it again would tear down the claimed interfaces.
                if (value == configuration) return true
                val target = (0 until device.configurationCount).map(device::getConfiguration)
                    .firstOrNull { it.id == value } ?: return false
                device.interfaces().distinctBy { it.id }.forEach { connection.releaseInterface(it) }
                val ok = connection.setConfiguration(target)
                alternates.clear()
                types.clear()
                if (ok) configuration = value
                val claimed = runCatching { claimAll() }.isSuccess
                return ok && claimed
            }

            override fun setInterface(number: Int, alternate: Int): Boolean {
                val target = device.interfaces()
                    .firstOrNull { it.id == number && it.alternateSetting == alternate } ?: return false
                val ok = connection.setInterface(target)
                if (ok) {
                    alternates[number] = alternate
                    types.clear()
                }
                return ok
            }
        }
    }
}
