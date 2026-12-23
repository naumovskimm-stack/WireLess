package wireless.usb.android

/** usbfs ioctls, see jni/usbfs.c. */
internal object Usbfs {
    init {
        System.loadLibrary("wirelessusb")
    }

    external fun submit(fd: Int, type: Int, endpoint: Int, flags: Int, buffer: ByteArray, out: IntArray): Long
    external fun reap(fd: Int, timeoutMs: Int, out: IntArray): Long
    external fun take(handle: Long): ByteArray
    external fun free(handle: Long)
    external fun discard(fd: Int, handle: Long): Int
    external fun clearHalt(fd: Int, endpoint: Int): Int
    external fun speed(fd: Int): Int
}
