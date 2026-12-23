import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Principal;
import java.security.cert.X509Certificate;
import javax.net.ssl.*;

/** PC side of the TLS check. Usage: java TlsProbeClient.java <tv-ip> <test-resources-dir> */
public class TlsProbeClient {
    static final char[] PASS = "testtest".toCharArray();

    static KeyStore load(String path) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = new FileInputStream(path)) { store.load(in, PASS); }
        return store;
    }

    /** Presents `certificate` and signs with `key`, which need not belong together. */
    static KeyManager manager(PrivateKey key, X509Certificate certificate) {
        return new X509ExtendedKeyManager() {
            public String chooseClientAlias(String[] types, Principal[] i, Socket s) { return "k"; }
            public String[] getClientAliases(String type, Principal[] i) { return new String[] {"k"}; }
            public String chooseServerAlias(String type, Principal[] i, Socket s) { return null; }
            public String[] getServerAliases(String type, Principal[] i) { return null; }
            public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[] {certificate}; }
            public PrivateKey getPrivateKey(String a) { return key; }
        };
    }

    static void attempt(String host, String label, String protocol, KeyManager[] keys) {
        var trust = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        try (var raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, 47321), 5000);
            raw.setSoTimeout(8000);
            var context = SSLContext.getInstance("TLS");
            context.init(keys, new TrustManager[] {trust}, null);
            var tls = (SSLSocket) context.getSocketFactory().createSocket(raw, host, 47321, true);
            tls.setEnabledProtocols(new String[] {protocol});
            tls.startHandshake();
            var line = new BufferedReader(new InputStreamReader(tls.getInputStream())).readLine();
            System.out.println(label + ": " + (line == null ? "refused (closed)" : "ACCEPTED " + line));
        } catch (Exception e) {
            System.out.println(label + ": refused (" + e.getMessage() + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        var pc = load(args[1] + "/pc.p12");
        var other = load(args[1] + "/other.p12");
        var certificate = (X509Certificate) pc.getCertificate("identity");
        var key = (PrivateKey) pc.getKey("identity", PASS);
        var wrongKey = (PrivateKey) other.getKey("identity", PASS);
        var digest = java.security.MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        System.out.println("own certificate " + java.util.HexFormat.of().formatHex(digest));
        attempt(args[0], "1 good client", "TLSv1.3", new KeyManager[] {manager(key, certificate)});
        attempt(args[0], "2 no client certificate", "TLSv1.3", null);
        attempt(args[0], "3 certificate without its key", "TLSv1.3", new KeyManager[] {manager(wrongKey, certificate)});
        attempt(args[0], "4 TLS 1.2", "TLSv1.2", new KeyManager[] {manager(key, certificate)});
    }
}
