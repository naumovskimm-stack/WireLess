package wireless.usb

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The data listener, with the access rules of protocol.md section 6. */
class UsbServer(
    port: Int,
    private val manager: DeviceManager,
    /** The address of the paired PC's live control connection. Null refuses everyone. */
    private val allowed: () -> InetAddress?,
    private val log: (String) -> Unit = {},
    private val headerTimeoutMs: Long = 5000,
    private val maxWaiting: Int = 4,
    /** Platform socket options for each accepted connection, so a vanished PC is noticed. */
    private val configure: (Socket) -> Unit = {},
    /** Runs first on each thread that carries controller data; the platform raises its priority here. */
    private val urgent: () -> Unit = {},
) : AutoCloseable {
    private val server = ServerSocket(port)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val waiting = AtomicInteger()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    val port: Int get() = server.localPort

    private val acceptor = thread(name = "usbip-accept") {
        while (!server.isClosed) {
            try {
                accept(server.accept())
            } catch (e: IOException) {
                if (!server.isClosed) {
                    log("accept failed: ${e.message}")
                    // An error that stays, such as no free file handles, must not spin the processor.
                    Thread.sleep(ACCEPT_RETRY_MS)
                }
            }
        }
    }

    private fun accept(socket: Socket) {
        val peer = socket.inetAddress
        if (peer != allowed()) {
            log("refused connection from ${peer.hostAddress}")
            return socket.close()
        }
        if (waiting.get() >= maxWaiting) {
            log("refused connection: too many waiting")
            return socket.close()
        }
        waiting.incrementAndGet()
        sockets += socket
        thread(name = "usbip-session") {
            urgent()
            serve(socket)
        }
    }

    private fun serve(socket: Socket) {
        val pending = AtomicBoolean(true)
        fun settled() {
            if (pending.compareAndSet(true, false)) waiting.decrementAndGet()
        }
        var limit: ScheduledFuture<*>? = null
        try {
            limit = timer.schedule({ runCatching { socket.close() } }, headerTimeoutMs, TimeUnit.MILLISECONDS)
            socket.tcpNoDelay = true
            socket.keepAlive = true
            try {
                configure(socket)
            } catch (e: Exception) {
                log("socket setup failed: ${e.message}")
            }
            var close: (() -> Unit)? = null
            // Control may have been lost since this connection was accepted.
            fun stillAllowed() = (socket.inetAddress == allowed()).also {
                if (!it) {
                    log("refused request from ${socket.inetAddress.hostAddress}")
                    socket.close()
                }
            }
            val exporter = object : Exporter {
                override fun enabledDevices() = if (stillAllowed()) manager.exported() else emptyList()
                override fun open(busid: String): ImportedDevice? {
                    if (!stillAllowed()) return null
                    val open = manager.open(busid) { runCatching { socket.close() } }
                    close = open?.close
                    log(if (open == null) "import $busid refused" else "import $busid")
                    return open?.device
                }

                override fun close(busid: String) {
                    close?.invoke()
                    log("session $busid ended")
                }
            }
            Session(
                socket.getInputStream(),
                socket.getOutputStream(), // unbuffered: closing must not wait for a stuck write
                exporter,
                onRequest = {
                    limit?.cancel(false)
                    settled()
                },
                urgent = urgent,
            ).run()
        } catch (e: IOException) {
            log("connection failed: ${e.message}")
        } catch (_: RejectedExecutionException) {
            // The server is stopping.
        } finally {
            limit?.cancel(false)
            settled()
            sockets -= socket
            runCatching { socket.close() }
        }
    }

    /** Ends every connection, for example when control has been lost for too long. */
    fun dropAll() = sockets.forEach { runCatching { it.close() } }

    override fun close() {
        runCatching { server.close() }
        dropAll()
        timer.shutdownNow()
        acceptor.join()
    }

    private companion object {
        const val ACCEPT_RETRY_MS = 500L
    }
}
