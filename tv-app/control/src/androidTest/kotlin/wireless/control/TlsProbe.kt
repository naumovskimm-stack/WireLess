package wireless.control

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import wireless.control.android.deleteKeystoreIdentity
import wireless.control.android.keystoreIdentity
import java.net.ServerSocket

private const val PORT = 47321
private const val ALIAS = "tls-probe"
private const val CLIENTS = 4

/**
 * M2 task 1: does this device serve TLS 1.3 with an Android Keystore key and require a client
 * certificate? Run with `am instrument -w -r`, then connect from the PC. Opens no screen.
 */
class TlsProbe : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    private fun report(line: String) = sendStatus(0, Bundle().apply { putString("probe", line) })

    override fun onStart() {
        try {
            val identity = keystoreIdentity(ALIAS)
            ServerSocket(PORT).use { server ->
                server.soTimeout = 90_000
                report("listening, certificate ${identity.fingerprint.toHex()}")
                for (number in 1..CLIENTS) {
                    server.accept().use { raw ->
                        raw.soTimeout = 10_000
                        try {
                            val tls = serverHandshake(raw, identity)
                            val client = sha256(tls.session.peerCertificates.first().encoded).toHex()
                            val line = "${tls.session.protocol} ${tls.session.cipherSuite} client=$client"
                            tls.outputStream.write("ok $line\n".toByteArray())
                            tls.outputStream.flush()
                            report("$number accepted: $line")
                            tls.inputStream.read()
                        } catch (e: Exception) {
                            report("$number refused: $e")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            report("failed: $e")
        } finally {
            deleteKeystoreIdentity(ALIAS)
            finish(Activity.RESULT_OK, Bundle())
        }
    }
}
