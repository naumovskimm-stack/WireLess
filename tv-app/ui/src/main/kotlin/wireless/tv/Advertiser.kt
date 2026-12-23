package wireless.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import wireless.control.CONTROL_PORT
import wireless.control.VERSION

/** Tells the local network where the TV is (mDNS). Only a hint: the PC trusts the certificate. */
class Advertiser(context: Context, id: String, name: String, private val log: (String) -> Unit) : AutoCloseable {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val listener = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = log("advertised as ${info.serviceName}")
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = log("advertising failed: $code")
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
    }

    init {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = "_wireless-usb._tcp"
            port = CONTROL_PORT
            setAttribute("v", VERSION.toString())
            setAttribute("id", id)
            setAttribute("name", name)
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    override fun close() {
        runCatching { nsd.unregisterService(listener) }
    }
}
