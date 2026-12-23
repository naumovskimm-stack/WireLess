package wireless.usb

import java.io.File
import java.net.InetAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbServerTest {
    private val host = FakeHost()
    private val manager = DeviceManager(host, MemoryStore())
    private val local = InetAddress.getByName("127.0.0.1")
    @Volatile private var allowed: InetAddress? = local
    private val server = UsbServer(0, manager, { allowed }, headerTimeoutMs = 500)
    private val sockets = mutableListOf<Socket>()

    private fun connect() = Socket(local, server.port).also {
        it.soTimeout = 3000
        sockets += it
    }

    /** -1 when the server closed the connection. */
    private fun Socket.readByte() = runCatching { getInputStream().read() }.getOrElse {
        if (it is java.net.SocketTimeoutException) throw it else -1
    }

    @AfterTest
    fun cleanUp() {
        sockets.forEach { it.close() }
        server.close()
    }

    private fun enable() {
        val name = "/dev/bus/usb/001/015"
        host.permitted += name
        manager.plugged(dongle(name))
        manager.setEnabled(name, true)
    }

    @Test
    fun `only the typed address is served`() {
        for (other in listOf(null, InetAddress.getByName("192.0.2.1"))) {
            allowed = other
            assertEquals(-1, connect().readByte())
        }
    }

    @Test
    fun `a connection accepted before control was lost gets nothing`() {
        enable()
        val devlist = byteArrayOf(0x01, 0x11, 0x80.toByte(), 0x05, 0, 0, 0, 0)
        for (request in listOf(importRequest("1-15"), devlist)) {
            allowed = local
            val socket = connect()
            Thread.sleep(200) // accepted, request not yet sent
            allowed = null
            socket.getOutputStream().write(request)
            assertEquals(-1, socket.readByte())
        }
        assertTrue(!manager.attached)
    }

    @Test
    fun `import from the typed address works and stays open past the header limit`() {
        enable()
        val socket = connect()
        socket.getOutputStream().write(importRequest("1-15"))
        val input = socket.getInputStream()
        assertEquals(320, input.readNBytes(320).size)
        Thread.sleep(800)
        socket.getOutputStream().write(submit(1, UsbIp.DIR_OUT, 2, 4, devid = (1 shl 16) or 15))
        assertEquals(48, input.readNBytes(48).size)
        assertTrue(manager.attached)
        manager.setEnabled("/dev/bus/usb/001/015", false)
        assertEquals(-1, socket.readByte())
    }

    @Test
    fun `accepted connections are set up, and a setup failure does not end the session`() {
        enable()
        val configured = java.util.concurrent.LinkedBlockingQueue<Int>()
        val log = java.util.concurrent.LinkedBlockingQueue<String>()
        UsbServer(0, manager, { local }, log::put, configure = {
            configured.put(it.port)
            throw IllegalStateException("no such option")
        }).use { other ->
            Socket(local, other.port).use { socket ->
                socket.soTimeout = 3000
                socket.getOutputStream().write(importRequest("1-15"))
                assertEquals(320, socket.getInputStream().readNBytes(320).size)
                assertEquals(socket.localPort, configured.poll())
                assertTrue("socket setup failed: no such option" in log)
            }
        }
    }

    @Test
    fun `a silent connection is closed after the header limit`() {
        val start = System.currentTimeMillis()
        assertEquals(-1, connect().readByte())
        assertTrue(System.currentTimeMillis() - start >= 400)
    }

    @Test
    fun `at most four connections wait for a request`() {
        val waiting = List(4) { connect() }
        Thread.sleep(100)
        val start = System.currentTimeMillis()
        assertEquals(-1, connect().readByte())
        assertTrue(System.currentTimeMillis() - start < 400)
        waiting.forEach { assertEquals(-1, it.readByte()) }
    }

    @Test
    fun `log file rotates`() {
        val file = File.createTempFile("wireless", ".log")
        val log = EventLog(file, maxBytes = 100)
        repeat(10) { log.add("event number $it") }
        assertTrue(file.length() < 200)
        assertTrue(File(file.path + ".1").exists())
        file.delete()
        File(file.path + ".1").delete()
    }
}
