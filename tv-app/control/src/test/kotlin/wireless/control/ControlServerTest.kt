package wireless.control

import wireless.usb.DeviceManager
import wireless.usb.DeviceView
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.ProviderException
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun bytes(value: Int) = ByteArray(32) { value.toByte() }

/** Plays the PC. */
private class Client(port: Int, keys: Array<KeyManager>?) : AutoCloseable {
    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
    }
    private val socket: SSLSocket
    private val input: DataInputStream

    init {
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(keys, arrayOf(trustAll), null)
        val raw = Socket()
        raw.connect(InetSocketAddress("127.0.0.1", port), 2_000)
        raw.soTimeout = 4_000
        socket = context.socketFactory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
        socket.startHandshake()
        input = DataInputStream(socket.inputStream)
    }

    fun raw(bytes: ByteArray) {
        socket.outputStream.write(bytes)
        socket.outputStream.flush()
    }

    fun send(type: String, vararg fields: Pair<String, Any?>) = raw(frame(type, *fields))

    fun read(): Message {
        while (true) {
            val message = readMessage(input, MAX_FRAME)
            if (message.type != "ping") return message
        }
    }

    fun expect(type: String): Message = read().also { assertEquals(type, it.type) }

    /** True if the TV ends the connection. */
    fun closed(): Boolean = try {
        while (true) read()
        @Suppress("UNREACHABLE_CODE") false
    } catch (e: java.net.SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    fun hello(version: Int = VERSION): Message {
        send("hello", "v" to version, "device_id" to "pc-1", "name" to "Test PC", "app_version" to "t")
        return expect("hello")
    }

    override fun close() = socket.close()
}

class ControlServerTest {
    private val usb = FakeUsb()
    private val store = MemoryPaired()
    private val drops = AtomicInteger()
    private val dropped = CountDownLatch(1)
    private var server: ControlServer? = null
    private val clients = mutableListOf<Client>()
    private lateinit var manager: DeviceManager

    @AfterTest
    fun stop() {
        clients.forEach { runCatching { it.close() } }
        server?.close()
        if (::manager.isInitialized) manager.shutdown()
    }

    private fun start(timing: Timing = Timing()): ControlServer {
        manager = DeviceManager(usb, MemoryEnabled(), {}, { server?.devicesChanged() })
        val listener = object : ControlListener {
            override fun dropSessions() {
                drops.incrementAndGet()
                dropped.countDown()
            }
        }
        return ControlServer(0, testIdentity("tv"), "tv-1", "Test TV", "t", store, manager, listener, {}, timing)
            .also {
                server = it
                manager.detacher = it::detach
            }
    }

    private fun client(name: String? = "pc") =
        Client(server!!.port, name?.let { testIdentity(it).keys }).also { clients += it }

    private fun await(what: String, condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            Thread.sleep(10)
        }
        error("never happened: $what")
    }

    private val pcNonce = bytes(0x44)

    /** Runs a pairing up to the point where the TV knows the code. */
    private fun Client.startPairing(): String {
        send("pair_request", "commit" to sha256(pcNonce).toHex())
        val tvNonce = hex32(expect("pair_nonce").string("nonce"))!!
        send("pair_reveal", "nonce" to pcNonce.toHex())
        val code = pairingCode(testIdentity("tv").fingerprint, testIdentity("pc").fingerprint, tvNonce, pcNonce)
        await("code on the TV") { server!!.pairing is PairingView.Code }
        return code
    }

    private fun paired(name: String = "pc"): Client {
        store.paired = PairedPc("pc-1", "Test PC", testIdentity(name).fingerprint.toHex(), 0)
        val client = client(name)
        assertEquals(true, client.hello().bool("paired"))
        client.expect("device_list")
        return client
    }

    @Test
    fun `pairing codes match the protocol test values`() {
        fun check(tvCert: Int, pcCert: Int, tvNonce: Int, pcNonce: Int, commit: String, code: String) {
            assertTrue(sha256(bytes(pcNonce)).toHex().startsWith(commit))
            assertEquals(code, pairingCode(bytes(tvCert), bytes(pcCert), bytes(tvNonce), bytes(pcNonce)))
        }
        check(0x11, 0x22, 0x33, 0x44, "bb391415", "366641")
        check(0x00, 0xff, 0x01, 0x02, "75877bb4", "274831")
        check(0xaa, 0xbb, 0xcc, 0xdd, "2b26816b", "904934")
    }

    @Test
    fun `pairs after the PC confirms and the TV allows`() {
        start()
        usb.device(1, 4).also { manager.plugged(it) }
        server!!.openPairing()
        val pc = client()
        assertEquals(false, pc.hello().bool("paired"))
        val code = pc.startPairing()
        assertEquals(PairingView.Code(code, "Test PC"), server!!.pairing)
        server!!.allow(code) // too early: the PC has not confirmed
        assertNull(store.paired)
        pc.send("pair_confirm")
        await("question on the TV") { server!!.pairing == PairingView.Confirm(code, "Test PC", null) }
        server!!.allow("not the code") // another attempt's question
        server!!.deny("not the code")
        assertNull(store.paired)
        server!!.allow(code)
        assertEquals(true, pc.expect("pair_result").bool("ok"))
        pc.expect("device_list")
        assertEquals(testIdentity("pc").fingerprint.toHex(), store.paired?.fingerprint)
        assertNotNull(server!!.peer)
        assertEquals(PairingView.Closed, server!!.pairing)
    }

    @Test
    fun `a wrong commit ends the attempt`() {
        start()
        server!!.openPairing()
        val pc = client()
        pc.hello()
        pc.send("pair_request", "commit" to sha256(bytes(1)).toHex())
        pc.expect("pair_nonce")
        pc.send("pair_reveal", "nonce" to bytes(2).toHex())
        assertEquals("bad_commit", pc.expect("pair_result").string("reason"))
        assertTrue(pc.closed())
        assertNull(store.paired)
    }

    @Test
    fun `refuses pairing when closed or busy`() {
        start()
        val first = client()
        first.hello()
        first.send("pair_request", "commit" to sha256(pcNonce).toHex())
        assertEquals("closed", first.expect("pair_result").string("reason"))
        server!!.openPairing()
        client().apply { hello(); send("pair_request", "commit" to sha256(pcNonce).toHex()); expect("pair_nonce") }
        val late = client("other")
        late.hello()
        late.send("pair_request", "commit" to sha256(pcNonce).toHex())
        assertEquals("busy", late.expect("pair_result").string("reason"))
    }

    @Test
    fun `three refusals by the TV user close pairing`() {
        start()
        server!!.openPairing()
        repeat(3) {
            assertTrue(server!!.pairing != PairingView.Closed)
            val pc = client()
            pc.hello()
            val code = pc.startPairing()
            pc.send("pair_confirm")
            await("question") { server!!.pairing is PairingView.Confirm }
            server!!.deny(code)
            assertEquals("denied", pc.expect("pair_result").string("reason"))
            assertTrue(pc.closed())
        }
        assertEquals(PairingView.Closed, server!!.pairing)
        assertNull(store.paired)
    }

    @Test
    fun `pairing times out`() {
        start(Timing(pairing = 600, tick = 50))
        server!!.openPairing()
        val pc = client()
        pc.hello()
        pc.startPairing()
        assertEquals("timeout", pc.expect("pair_result").string("reason"))
        assertEquals(PairingView.Closed, server!!.pairing)
    }

    @Test
    fun `an unpaired PC gets no device data`() {
        start()
        manager.plugged(usb.device(1, 4))
        for ((type, fields) in listOf(
            "set_enabled" to arrayOf<Pair<String, Any?>>("id" to 7, "key" to "2dc8:310a:-", "enabled" to true),
            "something_new" to arrayOf(),
        )) {
            val pc = client()
            pc.hello()
            pc.send(type, *fields)
            assertEquals("not_paired", pc.expect("error").string("code"))
            assertTrue(pc.closed())
        }
        assertNull(server!!.peer)
    }

    @Test
    fun `an unknown certificate is not treated as the paired PC`() {
        start()
        paired()
        val stranger = client("other")
        assertEquals(false, stranger.hello().bool("paired"))
        stranger.send("set_enabled", "id" to 1, "key" to "x", "enabled" to true)
        assertEquals("not_paired", stranger.expect("error").string("code"))
    }

    @Test
    fun `a client without a certificate is refused`() {
        start()
        assertFailsWith<IOException> { client(null).hello() }
    }

    @Test
    fun `a client that cannot prove it holds the key is refused`() {
        start()
        val (_, certificate) = testKeys("pc")
        val (wrongKey, _) = testKeys("other")
        store.paired = PairedPc("pc-1", "Test PC", testIdentity("pc").fingerprint.toHex(), 0)
        assertFailsWith<IOException> {
            Client(server!!.port, arrayOf(FixedKey(wrongKey, certificate))).also { clients += it }.hello()
        }
        assertNull(server!!.peer)
    }

    @Test
    fun `another protocol version is refused`() {
        start()
        val pc = client()
        pc.send("hello", "v" to 2, "device_id" to "pc-1", "name" to "Test PC")
        pc.expect("hello")
        assertEquals("version", pc.expect("error").string("code"))
        assertTrue(pc.closed())
    }

    @Test
    fun `oversized and damaged frames close the connection`() {
        start()
        for (bad in listOf(
            byteArrayOf(0, 0, 0x10, 0x01), // 4097 from a stranger
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(-1, -1, -1, -1),
            byteArrayOf(0, 0, 0, 3) + "{{{".toByteArray(),
            byteArrayOf(0, 0, 0, 2) + "[]".toByteArray(),
        )) {
            val pc = client()
            pc.hello()
            pc.raw(bad)
            assertTrue(pc.closed(), "kept open after ${bad.toList()}")
        }
    }

    @Test
    fun `a silent stranger is closed`() {
        start(Timing(hello = 300, unpaired = 600, tick = 50))
        assertTrue(client().closed())
        assertTrue(client().apply { hello() }.closed())
    }

    @Test
    fun `answers every switch request and reports changes`() {
        start()
        manager.plugged(usb.device(1, 4))
        val pc = paired()
        pc.send("set_enabled", "id" to 5, "key" to "2dc8:310a:?", "busid" to "1-4", "enabled" to true)
        var answer = pc.expect("device_changed")
        while (answer.int("re") == null) answer = pc.expect("device_changed")
        assertEquals(5, answer.int("re"))
        assertEquals("enabled", answer.string("change"))
        pc.send("set_enabled", "id" to 6, "key" to "nothing", "busid" to "1-4", "enabled" to true)
        var error = pc.read()
        while (error.type == "device_changed") error = pc.read()
        assertEquals("unknown_device", error.string("code"))
        assertEquals(6, error.int("re"))
        manager.unplugged("/dev/bus/usb/001/004")
        assertEquals("unplugged", pc.expect("device_changed").string("change"))
    }

    @Test
    fun `switching off waits for the PC, but not for ever`() {
        start(Timing(detach = 300))
        manager.plugged(usb.device(1, 4))
        val pc = paired()
        val key = "2dc8:310a:-" // the key once the TV could read it
        pc.send("set_enabled", "id" to 1, "key" to "2dc8:310a:?", "busid" to "1-4", "enabled" to true)
        var message = pc.read()
        while (message.int("re") != 1) message = pc.read()
        assertNotNull(manager.open("1-4") {}) // a data session, as after the driver's import
        pc.send("set_enabled", "id" to 2, "key" to key, "busid" to "1-4", "enabled" to false)
        while (message.type != "detach_request") message = pc.read()
        assertEquals("1-4", message.string("busid"))
        // No detach_result: the TV releases the device anyway and answers.
        while (message.int("re") != 2) message = pc.read()
        assertEquals("disabled", message.string("change"))
    }

    @Test
    fun `a new paired connection replaces the old one`() {
        start()
        val first = paired()
        val second = paired()
        assertTrue(first.closed())
        second.send("ping")
        assertEquals("pong", second.expect("pong").type)
        assertNotNull(server!!.peer)
    }

    @Test
    fun `losing the PC refuses imports at once and drops sessions later`() {
        start(Timing(linger = 700))
        val pc = paired()
        pc.close()
        await("peer cleared") { server!!.peer == null }
        assertEquals(0, drops.get())
        assertTrue(dropped.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun `forgetting the PC ends its access`() {
        start()
        val pc = paired()
        server!!.forget()
        assertTrue(pc.closed())
        assertNull(store.paired)
        assertNull(server!!.peer)
        assertEquals(1, drops.get())
    }

    @Test
    fun `renames a device and answers each request once`() {
        start()
        usb.serials["/dev/bus/usb/001/004"] = "AAA111"
        manager.plugged(usb.device(1, 4))
        manager.plugged(usb.device(1, 5)) // no serial
        manager.setEnabled("/dev/bus/usb/001/004", true)
        val pc = paired()
        val key = "2dc8:310a:AAA111"

        /** The answer, after checking that nothing else follows it. */
        fun ask(id: Int, vararg fields: Pair<String, Any?>): Message {
            pc.send("set_name", "id" to id, *fields)
            val answer = pc.read()
            assertEquals(id, answer.int("re"))
            pc.send("ping")
            assertEquals("pong", pc.read().type)
            return answer
        }
        fun rename(id: Int, name: Any?) = ask(id, "key" to key, "busid" to "1-4", "name" to name)

        val named = rename(1, "Blue")
        assertEquals("device_changed" to "state", named.type to named.string("change"))
        val rev = named.int("rev")!!
        assertEquals(rev + 1, rename(2, "Blue").int("rev"), "also answered when nothing changes")
        assertEquals(rev + 2, rename(3, null).int("rev"))

        fun code(message: Message) = message.string("code")
        assertEquals("bad_name", code(ask(4, "key" to key, "busid" to "1-4")))
        assertEquals("bad_name", code(rename(5, 7)))
        assertEquals("bad_name", code(ask(6, "key" to "nothing", "busid" to "1-9", "name" to true)))
        assertEquals("unknown_device", code(ask(7, "key" to "nothing", "busid" to "1-4", "name" to "Red")))
        assertEquals("unknown_device", code(ask(8, "busid" to "1-4", "name" to "Red")))
        assertEquals("unknown_device", code(ask(9, "key" to key, "name" to "Red")))
        assertEquals("cannot_rename", code(ask(10, "key" to "2dc8:310a:?", "busid" to "1-5", "name" to "Red")))

        // A missing id is ignored.
        pc.send("set_name", "key" to key, "busid" to "1-4", "name" to "Red")
        pc.send("ping")
        assertEquals("pong", pc.read().type)
        assertEquals("Test controller", manager.snapshot().first().name)
    }

    @Test
    fun `the device object carries the maker's name only while it can be renamed`() {
        val view = DeviceView("k", "1-4", "Blue", "2dc8", "310a", "enabled", null, originalName = "Pad")
        assertEquals("\"Pad\"", deviceJson(view)["original_name"].toString())
        assertTrue("original_name" !in deviceJson(view.copy(originalName = null)))
    }

    @Test
    fun `an unpaired client cannot rename`() {
        start()
        usb.serials["/dev/bus/usb/001/004"] = "AAA111"
        manager.plugged(usb.device(1, 4))
        manager.setEnabled("/dev/bus/usb/001/004", true)
        val pc = client()
        pc.hello()
        pc.send("set_name", "id" to 1, "key" to "2dc8:310a:AAA111", "busid" to "1-4", "name" to "Blue")
        assertEquals("not_paired", pc.expect("error").string("code"))
        assertEquals("Test controller", manager.snapshot().single().name)
    }

    @Test
    fun `picks the device by busid when two share a key`() {
        start()
        manager.plugged(usb.device(1, 4))
        manager.plugged(usb.device(1, 5))
        val pc = paired()
        fun ask(id: Int, key: String, busid: String): Message {
            pc.send("set_enabled", "id" to id, "key" to key, "busid" to busid, "enabled" to true)
            var message = pc.read()
            while (message.int("re") != id) message = pc.read()
            return message
        }
        assertEquals("device_changed", ask(1, "2dc8:310a:?", "1-5").type)
        assertEquals(listOf("available", "enabled"), manager.snapshot().map { it.state })
        assertEquals("unknown_device", ask(2, "2dc8:310a:?", "1-9").string("code"))
        assertEquals("unknown_device", ask(3, "2dc8:310a:other", "1-4").string("code"))
    }

    @Test
    fun `a device unplugged while being switched off is unknown, not gone`() {
        start(Timing(detach = 3_000))
        manager.plugged(usb.device(1, 4))
        val pc = paired()
        pc.send("set_enabled", "id" to 1, "key" to "2dc8:310a:?", "busid" to "1-4", "enabled" to true)
        var message = pc.read()
        while (message.int("re") != 1) message = pc.read()
        assertNotNull(manager.open("1-4") {})
        pc.send("set_enabled", "id" to 2, "key" to "2dc8:310a:-", "busid" to "1-4", "enabled" to false)
        while (message.type != "detach_request") message = pc.read()
        val request = message.int("id")
        manager.unplugged("/dev/bus/usb/001/004")
        pc.send("detach_result", "re" to request, "ok" to true)
        while (message.int("re") != 2) message = pc.read()
        assertEquals("unknown_device", message.string("code"))
        server!!.devicesChanged()
        pc.send("ping")
        assertEquals("pong", pc.read().type) // nothing about the vanished device follows
    }

    @Test
    fun `a PC that drops while Allow is handled does not stay connected`() {
        start()
        server!!.openPairing()
        val pc = client()
        pc.hello()
        val code = pc.startPairing()
        pc.send("pair_confirm")
        await("question") { server!!.pairing is PairingView.Confirm }
        lateinit var allowing: Thread
        manager.read {
            // Holding the manager's lock keeps the new PC from being made current.
            allowing = thread { server!!.allow(code) }
            assertEquals(true, pc.expect("pair_result").bool("ok"))
            pc.close()
            Thread.sleep(500) // the TV notices the closed connection
        }
        allowing.join(5_000)
        assertNull(server!!.peer)
    }

    @Test
    fun `an unchecked failure while serving one peer leaves the server running`() {
        val uncaught = AtomicInteger()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> uncaught.incrementAndGet() }
        try {
            manager = DeviceManager(usb, MemoryEnabled())
            val (key, certificate) = testKeys("tv")
            val failures = AtomicInteger(1)
            // The key throws the first time it is used to sign, as Android Keystore can.
            val keys = object : X509ExtendedKeyManager() {
                val real = FixedKey(key, certificate)
                override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                    real.chooseEngineServerAlias(type, issuers, engine)
                override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                    real.chooseServerAlias(type, issuers, socket)
                override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = null
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
                override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                    real.getServerAliases(type, issuers)
                override fun getCertificateChain(alias: String?) = real.getCertificateChain(alias)
                override fun getPrivateKey(alias: String?): PrivateKey {
                    if (failures.getAndDecrement() > 0) throw ProviderException("keystore")
                    return key
                }
            }
            // An unchecked failure after the handshake too.
            val broken = AtomicInteger()
            val storage = object : PairedStore {
                override var paired: PairedPc?
                    get() = if (broken.getAndDecrement() > 0) throw IllegalStateException("storage") else null
                    set(_) {}
            }
            val listener = object : ControlListener {
                override fun dropSessions() {}
            }
            server = ControlServer(
                0, Identity(arrayOf(keys), certificate), "tv-1", "TV", "t", storage, manager, listener,
            )
            assertFailsWith<IOException> { client().hello() }
            broken.set(1)
            assertFailsWith<IOException> { client().hello() }
            assertEquals(false, client().hello().bool("paired"))
            Thread.sleep(200)
            assertEquals(0, uncaught.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun `discovery names are cut by bytes, not characters`() {
        assertEquals("Living room", limitUtf8("Living room", 63))
        val cyrillic = limitUtf8("\u0414".repeat(63), 63)
        assertEquals(31, cyrillic.length)
        assertEquals(62, cyrillic.toByteArray().size)
        assertEquals("ab", limitUtf8("ab\uD83D\uDCFA", 5)) // never half a character
    }
}
