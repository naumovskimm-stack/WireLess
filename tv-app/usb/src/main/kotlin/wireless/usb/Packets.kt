package wireless.usb

import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream

/** USB/IP v1.1.1, server side: decode what the PC sends, encode what the TV sends. */
object UsbIp {
    const val VERSION = 0x0111
    const val OP_REQ_DEVLIST = 0x8005
    const val OP_REP_DEVLIST = 0x0005
    const val OP_REQ_IMPORT = 0x8003
    const val OP_REP_IMPORT = 0x0003

    const val CMD_SUBMIT = 1
    const val CMD_UNLINK = 2
    const val RET_SUBMIT = 3
    const val RET_UNLINK = 4

    const val DIR_OUT = 0
    const val DIR_IN = 1

    const val EPIPE = -32
    const val EOVERFLOW = -75
    const val ECONNRESET = -104
    const val ESHUTDOWN = -108

    const val MAX_TRANSFER = 1 shl 20
}

/** Damaged, oversized or cut-off input. The connection that sent it must be closed. */
class ProtocolException(message: String) : IOException(message)

sealed interface OpRequest {
    data object DevList : OpRequest
    data class Import(val busid: String) : OpRequest
}

sealed interface Command {
    val seqnum: Int

    class Submit(
        override val seqnum: Int,
        val devid: Int,
        val direction: Int,
        val ep: Int,
        val transferFlags: Int,
        val length: Int,
        val startFrame: Int,
        val numberOfPackets: Int,
        val interval: Int,
        /** 8 bytes, little-endian USB setup packet. */
        val setup: ByteArray,
        /** OUT payload; empty for IN. */
        val data: ByteArray,
    ) : Command {
        /** Unsigned wLength from the setup packet. */
        val wLength: Int get() = (setup[6].toInt() and 0xff) or ((setup[7].toInt() and 0xff) shl 8)
    }

    data class Unlink(override val seqnum: Int, val devid: Int, val unlinkSeqnum: Int) : Command
}

sealed interface Reply {
    val seqnum: Int

    class Submit(
        override val seqnum: Int,
        val status: Int,
        val actualLength: Int,
        /** IN data; empty for OUT. */
        val data: ByteArray = ByteArray(0),
    ) : Reply

    data class Unlink(override val seqnum: Int, val status: Int) : Reply
}

data class UsbInterface(val cls: Int, val subClass: Int, val protocol: Int)

data class DeviceInfo(
    val path: String,
    val busid: String,
    val busnum: Int,
    val devnum: Int,
    val speed: Int,
    val vendorId: Int,
    val productId: Int,
    val bcdDevice: Int,
    val deviceClass: Int,
    val deviceSubClass: Int,
    val deviceProtocol: Int,
    val configurationValue: Int,
    val numConfigurations: Int,
    val interfaces: List<UsbInterface>,
) {
    val devid: Int get() = (busnum shl 16) or devnum
}

private val BUSID = Regex("^[0-9]{1,3}-[0-9]{1,3}$")

/** Up to `size` bytes, fewer only at end of stream. (InputStream.readNBytes needs Android 13.) */
private fun InputStream.readUpTo(size: Int): ByteArray {
    val bytes = ByteArray(size)
    var filled = 0
    while (filled < size) {
        val count = read(bytes, filled, size - filled)
        if (count < 0) return bytes.copyOf(filled)
        filled += count
    }
    return bytes
}

/** Returns null on a clean end of stream before the first byte. */
private fun InputStream.readPacketStart(size: Int): DataInputStream? {
    val bytes = readUpTo(size)
    if (bytes.isEmpty()) return null
    if (bytes.size < size) throw ProtocolException("truncated packet")
    return DataInputStream(bytes.inputStream())
}

private fun InputStream.readExactly(size: Int): ByteArray {
    val bytes = readUpTo(size)
    if (bytes.size < size) throw ProtocolException("truncated packet")
    return bytes
}

fun readOpRequest(input: InputStream): OpRequest? {
    val header = input.readPacketStart(8) ?: return null
    val version = header.readUnsignedShort()
    val code = header.readUnsignedShort()
    header.readInt() // status, unused in requests
    if (version != UsbIp.VERSION) throw ProtocolException("unsupported version $version")
    return when (code) {
        UsbIp.OP_REQ_DEVLIST -> OpRequest.DevList
        UsbIp.OP_REQ_IMPORT -> {
            val raw = input.readExactly(32)
            val end = raw.indexOf(0)
            if (end < 0) throw ProtocolException("bus ID not terminated")
            val busid = String(raw, 0, end, Charsets.US_ASCII)
            if (!BUSID.matches(busid)) throw ProtocolException("bad bus ID")
            OpRequest.Import(busid)
        }
        else -> throw ProtocolException("unknown operation $code")
    }
}

fun readCommand(input: InputStream): Command? {
    val header = input.readPacketStart(48) ?: return null
    val command = header.readInt()
    val seqnum = header.readInt()
    val devid = header.readInt()
    val direction = header.readInt()
    val ep = header.readInt()
    if (command != UsbIp.CMD_SUBMIT && command != UsbIp.CMD_UNLINK) {
        throw ProtocolException("unknown command $command")
    }
    if (command == UsbIp.CMD_UNLINK) return Command.Unlink(seqnum, devid, header.readInt())

    if (direction != UsbIp.DIR_OUT && direction != UsbIp.DIR_IN) throw ProtocolException("bad direction")
    if (ep !in 0..15) throw ProtocolException("bad endpoint number")
    val flags = header.readInt()
    val length = header.readInt()
    val startFrame = header.readInt()
    val packets = header.readInt()
    val interval = header.readInt()
    val setup = ByteArray(8).also { header.readFully(it) }
    // Checked before any allocation.
    if (length < 0 || length > UsbIp.MAX_TRANSFER) throw ProtocolException("bad transfer length $length")
    if (packets != 0 && packets != -1) throw ProtocolException("isochronous transfer")
    val data = if (direction == UsbIp.DIR_OUT) input.readExactly(length) else ByteArray(0)
    return Command.Submit(seqnum, devid, direction, ep, flags, length, startFrame, packets, interval, setup, data)
}

private fun packet(body: DataOutputStream.() -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).body()
    return bytes.toByteArray()
}

private fun DataOutputStream.fixedString(value: String, size: Int) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    require(bytes.size < size) { "string too long" }
    write(bytes)
    write(ByteArray(size - bytes.size))
}

private fun DataOutputStream.opHeader(code: Int, status: Int) {
    writeShort(UsbIp.VERSION)
    writeShort(code)
    writeInt(status)
}

private fun DataOutputStream.device(d: DeviceInfo) {
    fixedString(d.path, 256)
    fixedString(d.busid, 32)
    writeInt(d.busnum)
    writeInt(d.devnum)
    writeInt(d.speed)
    writeShort(d.vendorId)
    writeShort(d.productId)
    writeShort(d.bcdDevice)
    writeByte(d.deviceClass)
    writeByte(d.deviceSubClass)
    writeByte(d.deviceProtocol)
    writeByte(d.configurationValue)
    writeByte(d.numConfigurations)
    writeByte(d.interfaces.size)
}

fun encodeDevList(devices: List<DeviceInfo>): ByteArray = packet {
    opHeader(UsbIp.OP_REP_DEVLIST, 0)
    writeInt(devices.size)
    for (d in devices) {
        device(d)
        for (i in d.interfaces) {
            writeByte(i.cls)
            writeByte(i.subClass)
            writeByte(i.protocol)
            writeByte(0)
        }
    }
}

/** A null device is the error reply. */
fun encodeImport(device: DeviceInfo?): ByteArray = packet {
    opHeader(UsbIp.OP_REP_IMPORT, if (device == null) 1 else 0)
    if (device != null) device(device)
}

/** One buffer of exactly the reply's size: this runs for every message from a controller. */
fun encodeReply(reply: Reply): ByteArray {
    val data = (reply as? Reply.Submit)?.data
    val out = ByteArray(48 + (data?.size ?: 0))
    val header = ByteBuffer.wrap(out) // big-endian, and every byte not written stays zero
    header.putInt(0, if (reply is Reply.Submit) UsbIp.RET_SUBMIT else UsbIp.RET_UNLINK)
    header.putInt(4, reply.seqnum)
    // 8 to 19: devid, direction, ep are zero in replies
    when (reply) {
        is Reply.Submit -> {
            header.putInt(20, reply.status)
            header.putInt(24, reply.actualLength)
            // 28: start_frame is zero
            header.putInt(32, -1) // number_of_packets: not isochronous
            // 36: error_count, 40 to 47: zero
            reply.data.copyInto(out, 48)
        }
        is Reply.Unlink -> header.putInt(20, reply.status)
    }
    return out
}
