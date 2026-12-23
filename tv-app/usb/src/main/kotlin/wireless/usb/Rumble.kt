package wireless.usb

/** Controllers whose vibration message is known: wired Xbox 360 style (XInput). */
fun canRumble(info: DeviceInfo) = UsbInterface(0xFF, 0x5D, 0x01) in info.interfaces

/**
 * While [quiet], sets both motor strengths of a vibration message to zero. The message is still sent,
 * so the PC gets its normal answer. Everything else passes through unchanged.
 */
class RumbleEngine(private val engine: ClosableEngine, private val quiet: () -> Boolean) : ClosableEngine by engine {
    @Volatile
    private var last: Command.Submit? = null

    override fun submit(request: Command.Submit, done: (Completion) -> Unit) {
        val rumble = isRumble(request)
        if (rumble) last = request
        engine.submit(if (rumble && quiet()) silenced(request) else request, done)
    }

    /** Sends one "both motors off", if the PC ever sent a vibration. Its result is nobody's business. */
    fun stop() {
        // The PC never numbers a request 0, so this cannot take the place of one of its own.
        engine.submit(silenced(last ?: return, seqnum = 0)) {}
    }

    // 00 08 00 <big motor> <small motor> 00 00 00
    private fun isRumble(r: Command.Submit) =
        r.direction == UsbIp.DIR_OUT && r.ep != 0 && r.data.size >= 5 && r.data[0] == 0.toByte() && r.data[1] == 8.toByte()

    private fun silenced(r: Command.Submit, seqnum: Int = r.seqnum) = Command.Submit(
        seqnum, r.devid, r.direction, r.ep, r.transferFlags, r.length, r.startFrame, r.numberOfPackets,
        r.interval, r.setup, r.data.copyOf().also { it[3] = 0; it[4] = 0 },
    )
}
