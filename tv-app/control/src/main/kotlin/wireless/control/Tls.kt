package wireless.control

import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** This side's long-lived key and self-signed certificate. */
class Identity(val keys: Array<KeyManager>, val certificate: X509Certificate) {
    val fingerprint: ByteArray = sha256(certificate.encoded)
}

/** Offers exactly one key and certificate. */
class FixedKey(private val key: PrivateKey, private val certificate: X509Certificate) : X509ExtendedKeyManager() {
    private fun alias(type: String?) = "identity".takeIf { type?.startsWith("EC") == true }

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
        alias(keyType)

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
        keyType?.firstNotNullOfOrNull(::alias)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
        alias(keyType)?.let { arrayOf(it) }

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) =
        getServerAliases(keyType, issuers)

    override fun getCertificateChain(alias: String?) = arrayOf(certificate)
    override fun getPrivateKey(alias: String?) = key
}

fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }

/**
 * Accepts any P-256 certificate: identity is its fingerprint, compared after the handshake.
 * The TLS stack itself still checks the handshake signature, so the peer holds the key.
 */
@Suppress("CustomX509TrustManager", "TrustAllX509TrustManager")
private object AnyP256 : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val key = chain?.firstOrNull()?.publicKey as? ECPublicKey
        if (key == null || key.params.curve.field.fieldSize != 256) throw CertificateException("not a P-256 certificate")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("server side only")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** TLS 1.3 with a client certificate over an accepted connection. Blocks for the handshake. */
fun serverHandshake(raw: Socket, identity: Identity): SSLSocket {
    // A new context each time: no session can be resumed, and there is no early data.
    val context = SSLContext.getInstance("TLSv1.3")
    context.init(identity.keys, arrayOf(AnyP256), null)
    val tls = context.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
    tls.useClientMode = false
    tls.needClientAuth = true
    tls.enabledProtocols = arrayOf("TLSv1.3")
    tls.startHandshake()
    return tls
}
