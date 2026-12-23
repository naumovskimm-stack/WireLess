package wireless.control

import java.nio.ByteBuffer

private val HEX = Regex("^[0-9a-f]{64}$")

fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

/** Exactly 64 lowercase hex characters, or null. */
fun hex32(text: String?): ByteArray? =
    text?.takeIf(HEX::matches)?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()

/** The six digits both sides compute (protocol.md section 4). */
fun pairingCode(tvCert: ByteArray, pcCert: ByteArray, tvNonce: ByteArray, pcNonce: ByteArray): String {
    val hash = sha256("wireless-pair-v1".toByteArray(), tvCert, pcCert, tvNonce, pcNonce)
    val number = ByteBuffer.wrap(hash, 0, 4).int.toLong() and 0xffffffffL
    return "%06d".format(number % 1_000_000)
}

/** The one PC this TV trusts. */
data class PairedPc(val id: String, val name: String, val fingerprint: String, val pairedAt: Long)

interface PairedStore {
    var paired: PairedPc?
}

/** What the TV's pairing screen shows. */
sealed interface PairingView {
    data object Closed : PairingView
    data object Waiting : PairingView

    /** The PC user is typing this code. */
    data class Code(val code: String, val pcName: String) : PairingView

    /** The PC says the code matched; the TV user decides. */
    data class Confirm(val code: String, val pcName: String, val replaces: String?) : PairingView
}
