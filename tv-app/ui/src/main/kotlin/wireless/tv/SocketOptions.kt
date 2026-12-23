package wireless.tv

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.net.Socket

// Linux values from <netinet/tcp.h>; OsConstants does not expose all of them.
private const val TCP_KEEPIDLE = 4
private const val TCP_KEEPINTVL = 5
private const val TCP_KEEPCNT = 6
private const val TCP_USER_TIMEOUT = 18

/** Ends a connection to a vanished PC within about 15 s, both when idle and while sending. */
fun limitDeadPeer(socket: Socket) {
    // A duplicate descriptor of the same socket; closing it leaves the socket open.
    ParcelFileDescriptor.fromSocket(socket).use {
        val options = listOf(
            TCP_KEEPIDLE to 5,
            TCP_KEEPINTVL to 5,
            TCP_KEEPCNT to 2,
            TCP_USER_TIMEOUT to 15_000,
        )
        for ((option, value) in options) {
            Os.setsockoptInt(it.fileDescriptor, OsConstants.IPPROTO_TCP, option, value)
        }
    }
}
