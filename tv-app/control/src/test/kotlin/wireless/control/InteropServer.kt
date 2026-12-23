package wireless.control

import wireless.usb.DeviceManager
import wireless.usb.UsbServer

/**
 * The real control and data servers with fake USB devices, driven by lines on stdin, for
 * pc-app/cli/tests/interop.rs. Every command is answered with one line that starts with "> ".
 */
fun main() {
    val usb = FakeUsb()
    val store = MemoryPaired()
    var control: ControlServer? = null
    val manager = DeviceManager(usb, MemoryEnabled(), {}, { control?.devicesChanged() })
    lateinit var data: UsbServer
    val listener = object : ControlListener {
        override fun dropSessions() = Unit
    }
    fun start(port: Int) = ControlServer(port, testIdentity("tv"), "tv-interop", "Interop TV", "t", store, manager, listener)
        .also {
            control = it
            manager.detacher = it::detach
        }
    start(0)
    data = UsbServer(0, manager, { control?.peer })

    fun name(bus: String, dev: String) = "/dev/bus/usb/%03d/%03d".format(bus.toInt(), dev.toInt())
    println("> ready ${control!!.port} ${data.port}")
    while (true) {
        val words = readlnOrNull()?.split(' ') ?: break
        val answer = when (words[0]) {
            "open" -> "ok".also { control!!.openPairing() }
            "pairing" -> when (val view = control!!.pairing) {
                is PairingView.Code -> "Code ${view.code}"
                is PairingView.Confirm -> "Confirm ${view.code}"
                PairingView.Waiting -> "Waiting"
                PairingView.Closed -> "Closed"
            }
            "allow" -> "ok".also { control!!.allow(words[1]) }
            "paired" -> store.paired?.name ?: "-"
            // `plug bus dev [serial]`; a serial number is what makes a device renamable.
            "plug" -> "ok".also {
                words.getOrNull(3)?.let { usb.serials[name(words[1], words[2])] = it }
                manager.plugged(usb.device(words[1].toInt(), words[2].toInt()))
            }
            "names" -> manager.read { list -> list.joinToString("|") { "${it.busid}=${it.name}" }.ifEmpty { "-" } }
            "unplug" -> "ok".also {
                usb.devices.remove(name(words[1], words[2]))
                manager.unplugged(name(words[1], words[2]))
            }
            "on" -> "ok".also { manager.setEnabled(name(words[1], words[2]), true) }
            "off" -> "ok".also { manager.setEnabled(name(words[1], words[2]), false) }
            "devices" -> manager.read { list -> list.joinToString(" ") { "${it.busid}=${it.state}" }.ifEmpty { "-" } }
            "peer" -> control!!.peer?.hostAddress ?: "-"
            // Like the TV app being restarted: the same identity and port, every connection gone.
            "restart" -> "ok".also {
                val port = control!!.port
                control!!.close()
                start(port)
            }
            "forget" -> "ok".also { control!!.forget() }
            else -> "unknown"
        }
        println("> $answer")
    }
    control?.close()
    data.close()
    manager.shutdown()
}
