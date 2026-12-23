package wireless.control.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import wireless.control.FixedKey
import wireless.control.Identity
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

private const val PROVIDER = "AndroidKeyStore"
private val EXPIRES = Date(4_102_444_800_000) // 2100; nobody checks it

/** A P-256 key that never leaves Android Keystore, with its self-signed certificate. */
fun keystoreIdentity(alias: String): Identity {
    val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
    if (!store.containsAlias(alias)) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hashes the handshake itself and asks the key to sign the result.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384)
            .setCertificateSubject(X500Principal("CN=WireLess TV"))
            .setCertificateNotAfter(EXPIRES)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(spec)
            generateKeyPair()
        }
    }
    val certificate = store.getCertificate(alias) as X509Certificate
    val key = store.getKey(alias, null) as PrivateKey
    return Identity(arrayOf(FixedKey(key, certificate)), certificate)
}

fun deleteKeystoreIdentity(alias: String) =
    KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(alias)
