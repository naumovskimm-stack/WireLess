package wireless.usb

import java.io.DataInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

fun hex(text: String): ByteArray =
    text.filterNot { it.isWhitespace() }.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** The captured packets from the official protocol document. */
fun sample(name: String): ByteArray {
    val lines = object {}.javaClass.getResource("/kernel-samples.txt")!!.readText().lines()
    val start = lines.indexOfFirst { it.trim().startsWith("$name:") }
    val rest = lines.drop(start + 1).takeWhile { it.isNotBlank() && ':' !in it }
    return hex(lines[start].substringAfter(':') + rest.joinToString(""))
}

/** What a client would send; used for round trips. */
fun submit(
    seqnum: Int,
    direction: Int,
    ep: Int,
    length: Int,
    devid: Int = 0x0001000f,
    data: ByteArray = if (direction == UsbIp.DIR_OUT) ByteArray(length) else ByteArray(0),
    packets: Int = -1,
): ByteArray = ints(1, seqnum, devid, direction, ep, 0, length, 0, packets, 0, 0, 0) + data

fun unlink(seqnum: Int, target: Int, devid: Int = 0x0001000f): ByteArray =
    ints(2, seqnum, devid, 0, 0, target, 0, 0, 0, 0, 0, 0)

fun ints(vararg values: Int): ByteArray =
    values.flatMap { v -> listOf(24, 16, 8, 0).map { (v ushr it).toByte() } }.toByteArray()

fun importRequest(busid: String): ByteArray =
    hex("0111 8003 00000000") + busid.toByteArray().copyOf(32)

val testDevice = DeviceInfo(
    path = "/sys/devices/usb1/1-15", busid = "1-15", busnum = 1, devnum = 15, speed = 2,
    vendorId = 0x054c, productId = 0x0ce6, bcdDevice = 0x0100, deviceClass = 0, deviceSubClass = 0,
    deviceProtocol = 0, configurationValue = 1, numConfigurations = 1,
    interfaces = listOf(UsbInterface(3, 0, 0), UsbInterface(8, 6, 80)),
)

class PacketsTest {
    private fun command(bytes: ByteArray) = readCommand(bytes.inputStream())

    @Test
    fun `decodes the official interrupt IN and OUT submits`() {
        val inbound = command(sample("CmdIntrIN")) as Command.Submit
        assertEquals(listOf(0xd05, 0x1000f, 1, 1, 0x200, 64, -1, 0, 4), with(inbound) {
            listOf(seqnum, devid, direction, ep, transferFlags, length, startFrame, numberOfPackets, interval)
        })
        assertEquals(0, inbound.data.size)

        val bytes = sample("CmdIntrOUT")
        val outbound = command(bytes) as Command.Submit
        assertEquals(0xd06, outbound.seqnum)
        assertEquals(UsbIp.DIR_OUT, outbound.direction)
        assertContentEquals(bytes.copyOfRange(48, 112), outbound.data)
    }

    @Test
    fun `encodes replies like the official samples`() {
        // The captures come from a Linux server, which echoes start_frame and
        // number_of_packets differently from the document's own field table.
        fun matches(name: String, reply: Reply.Submit) {
            val expected = sample(name)
            ints(0, -1).copyInto(expected, 28)
            assertContentEquals(expected, encodeReply(reply), name)
        }
        matches("RetIntrOut", Reply.Submit(0xd06, 0, 64))
        matches("RetIntrIn", Reply.Submit(0xd05, 0, 64, sample("RetIntrIn").copyOfRange(48, 112)))
    }

    @Test
    fun `decodes unlink and encodes its reply`() {
        assertEquals(Command.Unlink(9, 0x1000f, 7), command(unlink(9, 7)))
        assertContentEquals(
            ints(4, 9, 0, 0, 0, -104, 0, 0, 0, 0, 0, 0),
            encodeReply(Reply.Unlink(9, UsbIp.ECONNRESET)),
        )
    }

    @Test
    fun `reads operation requests`() {
        assertEquals(OpRequest.DevList, readOpRequest(hex("0111 8005 00000000").inputStream()))
        assertEquals(OpRequest.Import("1-15"), readOpRequest(importRequest("1-15").inputStream()))
        assertNull(readOpRequest(ByteArray(0).inputStream()))
    }

    @Test
    fun `lays out device list and import replies`() {
        val list = encodeDevList(listOf(testDevice))
        assertEquals(12 + 312 + 2 * 4, list.size)
        assertContentEquals(hex("0111 0005 00000000 00000001"), list.copyOf(12))
        val import = encodeImport(testDevice)
        assertEquals(320, import.size)
        assertContentEquals(list.copyOfRange(12, 12 + 312), import.copyOfRange(8, 320))
        val fields = DataInputStream(import.inputStream(8 + 256, 56))
        assertEquals("1-15", String(ByteArray(32).also(fields::readFully)).trimEnd('\u0000'))
        assertEquals(listOf(1, 15, 2), List(3) { fields.readInt() })
        assertEquals(listOf(0x054c, 0x0ce6, 0x0100), List(3) { fields.readUnsignedShort() })
        assertEquals(listOf(0, 0, 0, 1, 1, 2), List(6) { fields.readUnsignedByte() })
        assertContentEquals(hex("0111 0003 00000001"), encodeImport(null))
    }

    @Test
    fun `rejects bad input`() {
        for (bytes in listOf(
            submit(1, UsbIp.DIR_IN, 1, -1),
            submit(1, UsbIp.DIR_IN, 1, UsbIp.MAX_TRANSFER + 1),
            submit(1, UsbIp.DIR_IN, 1, Int.MAX_VALUE),
            submit(1, UsbIp.DIR_IN, 16, 8),
            submit(1, 2, 1, 8),
            submit(1, UsbIp.DIR_IN, 1, 8, packets = 1),
            submit(1, UsbIp.DIR_OUT, 1, 8).copyOf(55),
            ints(7).copyOf(48),
            ByteArray(10),
        )) assertFailsWith<ProtocolException> { command(bytes) }

        for (bytes in listOf(
            importRequest("../x"), importRequest("1".repeat(32)), importRequest("1-1").copyOf(20),
            hex("0110 8005 00000000"), hex("0111 9999 00000000"), hex("0111"),
        )) assertFailsWith<ProtocolException> { readOpRequest(bytes.inputStream()) }
    }

    @Test
    fun `survives a million random or damaged packets`() {
        val random = Random(20261222)
        val seeds = listOf(
            submit(1, UsbIp.DIR_IN, 1, 64), submit(2, UsbIp.DIR_OUT, 2, 64), unlink(3, 1),
            importRequest("1-4"), hex("0111 8005 00000000"),
        )
        repeat(1_000_000) { round ->
            var bytes = if (round % 4 == 0) random.nextBytes(random.nextInt(100)) else seeds.random(random).clone()
            if (round % 4 != 0) {
                repeat(random.nextInt(1, 6)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
                if (random.nextInt(4) == 0) bytes = bytes.copyOf(random.nextInt(bytes.size + 1))
            }
            try {
                val decoded = if (bytes.firstOrNull() == 1.toByte()) readOpRequest(bytes.inputStream())
                else readCommand(bytes.inputStream())
                if (decoded is Command.Submit) check(decoded.data.size <= UsbIp.MAX_TRANSFER)
            } catch (_: ProtocolException) {
                // The only failure allowed.
            }
        }
    }
}
