package wireless.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.provider.Settings as SystemSettings
import wireless.control.CONTROL_PORT
import wireless.control.ControlServer
import wireless.control.PairingView
import wireless.control.android.keystoreIdentity
import wireless.control.limitUtf8
import wireless.usb.DeviceManager
import wireless.usb.EventLog
import wireless.usb.UsbServer
import wireless.usb.android.AndroidUsbHost
import wireless.usb.android.describe
import wireless.usb.android.urgentThread
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val PERMISSION = "wireless.tv.USB_PERMISSION"
private const val ACTION_ALLOWED = "wireless.tv.ALLOWED"
private const val CHANNEL = "sharing"
private const val PORT = 3240
private const val LISTEN_RETRY_MS = 30_000L

/** Owns the device manager and the listener while the app is closed. */
class ShareService : Service(), Sharing {
    private lateinit var settings: Settings
    private lateinit var log: EventLog
    private lateinit var host: AndroidUsbHost
    private lateinit var manager: DeviceManager
    // Written on the main thread, read from connection threads too.
    @Volatile private var server: UsbServer? = null
    @Volatile private var control: ControlServer? = null
    private var advertiser: Advertiser? = null
    private var problem: String? = null

    /** Closing a device waits for the USB layer, so it happens off the screen's thread. */
    private val closer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    /** Kept until the network changes: listing the interfaces on every refresh is wasted work. */
    private val address = Cached(::findAddress)
    /** False if Android would not report changes; then nothing is kept. */
    private var watching = false
    private val networkEvents = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = networkChanged()
        override fun onLost(network: Network) = networkChanged()
    }

    /** A port another app holds may be free later. */
    private val retryServers = Runnable {
        startServers()
        refresh()
    }

    private val usbEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.device() ?: return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> describe(device)?.let { manager.plugged(it) }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> manager.unplugged(device.deviceName)
                // Ask Android itself; the broadcast's own answer is not trusted.
                PERMISSION -> manager.permission(device.deviceName, host.hasPermission(device.deviceName))
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = this
        settings = Settings(applicationContext)
        log = EventLog(File(getExternalFilesDir(null) ?: filesDir, "wireless.log")) { Log.i("WireLess", it) }
        startForeground()

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wireless:sharing")
        @Suppress("DEPRECATION") // the replacement only works while the app is on screen
        wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wireless:sharing")
        wakeLock.setReferenceCounted(false)
        wifiLock.setReferenceCounted(false)

        host = AndroidUsbHost(this, PERMISSION, ATTACH_FILTER, log::add)
        manager = DeviceManager(host, settings, log::add, ::devicesChanged, closer, settings, settings)

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(PERMISSION)
        }
        // Android 12 ignores the flag, which is why the permission answer is checked above.
        @Suppress("InlinedApi")
        registerReceiver(usbEvents, filter, RECEIVER_NOT_EXPORTED)
        watching = runCatching {
            getSystemService(ConnectivityManager::class.java)
                .registerNetworkCallback(NetworkRequest.Builder().build(), networkEvents)
        }.isSuccess
        host.devices().forEach { manager.plugged(it, atStart = true) }
        startServers()
        log.add("service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The user allowed a device in the prompt Android showed when it was plugged in.
        if (intent?.action == ACTION_ALLOWED) {
            intent.device()?.let {
                describe(it)?.let(manager::plugged)
                manager.permission(it.deviceName, host.hasPermission(it.deviceName))
            }
        }
        startServers()
        return START_STICKY
    }

    private fun startServers() {
        if (server == null) {
            server = listen(PORT) {
                UsbServer(
                    PORT, manager, { control?.peer }, log::add,
                    configure = ::limitDeadPeer, urgent = ::urgentThread,
                )
            }
        }
        if (control == null) {
            control = listen(CONTROL_PORT) { startControl() }
        }
        main.removeCallbacks(retryServers)
        if (server != null && control != null) problem = null else main.postDelayed(retryServers, LISTEN_RETRY_MS)
    }

    private fun <T> listen(port: Int, start: () -> T): T? =
        try {
            start()
        } catch (e: IOException) {
            log.add("cannot listen on $port: ${e.message}")
            problem = "Port $port is busy. Stop the other USB/IP app, then open WireLess again."
            null
        } catch (e: Exception) {
            // Keystore can throw unchecked exceptions; the service must not crash at every start.
            log.add("cannot start on $port: ${e.javaClass.simpleName}")
            problem = "WireLess could not start its secure connection. Restart the TV and try again."
            null
        }

    private fun startControl(): ControlServer {
        val id = settings.tvId()
        // 63 bytes is the limit of a network discovery name.
        val name = limitUtf8(SystemSettings.Global.getString(contentResolver, "device_name") ?: Build.MODEL, 63)
        val events = ControlEvents({ main.post(it) }, ::refresh) { server?.dropAll() }
        val started = ControlServer(
            CONTROL_PORT, keystoreIdentity("wireless-tv"), id, name,
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
            settings, manager, events, log::add,
        )
        manager.detacher = started::detach
        advertiser = try {
            Advertiser(this, id, name, log::add)
        } catch (e: Exception) {
            log.add("cannot advertise: ${e.javaClass.simpleName}") // a typed address still works
            null
        }
        return started
    }

    /** Called by the device manager, under its lock. */
    private fun devicesChanged() {
        control?.devicesChanged()
        main.post(::refresh)
    }

    override fun setEnabled(id: String, on: Boolean) = manager.setEnabled(id, on)

    override fun openPairing() { control?.openPairing() }
    override fun closePairing() { control?.closePairing() }
    override fun allow(code: String) { control?.allow(code) }
    override fun deny(code: String) { control?.deny(code) }
    override fun forgetPc() { control?.forget() }

    override fun status() = Status(
        manager.rows(),
        settings.paired?.name,
        control?.peer != null,
        control?.pairing ?: PairingView.Closed,
        if (watching) address.get() else findAddress(),
        problem,
    )

    override fun recentEvents(): List<String> = log.recent()

    private fun networkChanged() {
        address.clear()
        main.post(::refresh)
    }

    private fun findAddress() = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull() ?: "no network"

    /** Keeps the TV and its Wi-Fi awake only while the PC is using a device. */
    private fun refresh() {
        if (running !== this) return
        if (manager.attached) {
            if (!wakeLock.isHeld) wakeLock.acquire()
            if (!wifiLock.isHeld) wifiLock.acquire()
        } else {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock.isHeld) wifiLock.release()
        }
        onChange?.invoke()
    }

    private fun startForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "USB sharing", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("WireLess is ready to share USB devices")
            .setContentIntent(open)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    override fun onDestroy() {
        running = null
        unregisterReceiver(usbEvents)
        if (watching) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkEvents)
        main.removeCallbacks(retryServers)
        advertiser?.close()
        control?.close()
        server?.close()
        manager.shutdown()
        closer.shutdown()
        closer.awaitTermination(3, TimeUnit.SECONDS)
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
        log.add("service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Same devices as res/xml/device_filter.xml. */
        val ATTACH_FILTER = setOf(0x2dc8 to 0x310a)

        /** Set while the service runs; used by the screen on the main thread. */
        var running: ShareService? = null
            private set
        var onChange: (() -> Unit)? = null

        fun start(context: Context, attached: UsbDevice? = null) {
            val intent = Intent(context, ShareService::class.java)
            if (attached != null) intent.setAction(ACTION_ALLOWED).putExtra(UsbManager.EXTRA_DEVICE, attached)
            context.startForegroundService(intent)
        }
    }
}

fun Intent.device(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
