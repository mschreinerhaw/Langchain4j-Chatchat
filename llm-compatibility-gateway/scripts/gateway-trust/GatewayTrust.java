import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.net.ssl.*;

/** Runs in the consumer JVM image. Never downloads or receives a private key. */
public final class GatewayTrust {
    private static final String ALIAS = "runtime-os-model-gateway";
    private static final char[] PASSWORD = "changeit".toCharArray();

    static X509Certificate probe(URI uri, SSLContext context, String pin) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) uri.resolve("/ready").toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(4500);
        connection.setReadTimeout(4500);
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection instanceof HttpsURLConnection https && context != null)
                https.setSSLSocketFactory(context.getSocketFactory());
            if (connection.getResponseCode() != 200) throw new IOException("not ready");
            X509Certificate leaf = null;
            if (connection instanceof HttpsURLConnection https) {
                leaf = (X509Certificate) https.getServerCertificates()[0];
                leaf.checkValidity();
                if (!fingerprint(leaf).equals(pin)) throw new SSLPeerUnverifiedException("listener mismatch");
            }
            String body = new String(connection.getInputStream().readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8);
            if (!body.matches("(?s).*\"status\"\\s*:\\s*\"ready\".*")) throw new IOException("not gateway");
            return leaf;
        } finally {
            connection.disconnect();
        }
    }

    static String fingerprint(X509Certificate cert) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    }

    static SSLContext context(KeyStore store) throws Exception {
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(store);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, managers.getTrustManagers(), null);
        return tls;
    }

    public static void main(String[] args) throws Exception {
        URI uri = URI.create(args[0]);
        if (!uri.getPath().equals("/v1") || uri.getHost()==null || uri.getUserInfo()!=null ||
            uri.getQuery()!=null || uri.getFragment()!=null) throw new IllegalArgumentException("invalid origin");
        if ("http".equals(uri.getScheme()) && args[1].equals("http")) {
            probe(uri,null,"");
            System.out.println("HTTP_READY");
            return;
        }
        if (!"https".equals(uri.getScheme())) throw new IllegalArgumentException("HTTPS required");
        X509Certificate leaf = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(System.in);
        leaf.checkValidity();
        if (!fingerprint(leaf).equals(args[1])) throw new CertificateException("wrong pin");
        try {
            probe(uri,null,args[1]);
            System.out.println("TRUSTED");
            return;
        } catch (SSLHandshakeException untrusted) {
            if (!"install".equals(args[2])) throw untrusted;
        }

        // Import only an operator-bound, self-signed, non-CA server leaf.
        if (leaf.getBasicConstraints() >= 0 || !leaf.getSubjectX500Principal().equals(leaf.getIssuerX500Principal())
                || leaf.getSubjectAlternativeNames()==null) throw new CertificateException("require enterprise CA provisioning");
        leaf.verify(leaf.getPublicKey());
        Path security = Path.of(System.getProperty("java.home"), "lib", "security");
        Path target = security.resolve("jssecacerts");
        Path marker = security.resolve("runtime-os-gateway.sha256");
        if (System.getProperty("javax.net.ssl.trustStore")!=null ||
            Files.isSymbolicLink(target) || Files.isSymbolicLink(marker) ||
            Files.exists(target) != Files.exists(marker)) throw new IOException("custom trust store");
        // Rebuild from the original JDK trust store, preserving other roots on each rotation.
        if (Files.exists(target) && !Files.readString(marker).equals(hash(target))) throw new IOException("trust store changed");
        KeyStore store = KeyStore.getInstance(security.resolve("cacerts").toFile(), PASSWORD);
        if (store.containsAlias(ALIAS)) throw new IOException("alias collision");
        // Optionally omit a previously enrolled leaf from the generated copy only.
        if (args.length==4 && !args[3].isEmpty()) {
            for (String alias : Collections.list(store.aliases())) {
                if (store.isCertificateEntry(alias) && store.getCertificate(alias) instanceof X509Certificate old
                        && old.getBasicConstraints()<0 && fingerprint(old).equals(args[3]))
                    store.deleteEntry(alias);
            }
        }
        store.setCertificateEntry(ALIAS,leaf);
        probe(uri,context(store),args[1]);
        Path temp=Files.createTempFile(security,"gateway-", ".tmp");
        try {
            try (var output = new FileOutputStream(temp.toFile())) {
                store.store(output,PASSWORD);
                output.getFD().sync();
            }
            Files.setPosixFilePermissions(temp,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(marker,hash(target));
        } finally {
            Files.deleteIfExists(temp);
        }
        System.out.println("INSTALLED");
    }

    static String hash(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
