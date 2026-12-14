package local.yt2st;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * KikoHop's adb client identity: an RSA-2048 key (app-private storage, never leaves the device),
 * a self-signed certificate for TLS, and the public key in adb's format for pairing.
 */
final class AdbKey {
    final PrivateKey privateKey;
    final RSAPublicKey publicKey;
    final X509Certificate cert;

    private AdbKey(PrivateKey priv, X509Certificate cert) {
        this.privateKey = priv;
        this.cert = cert;
        this.publicKey = (RSAPublicKey) cert.getPublicKey();
    }

    /** Loads the key from {@code dir}, creating it on first use. */
    static synchronized AdbKey loadOrCreate(File dir) throws Exception {
        File keyFile = new File(dir, "adbkey.pk8");
        File certFile = new File(dir, "adbkey.crt");
        if (keyFile.isFile() && certFile.isFile()) {
            PrivateKey priv = KeyFactory.getInstance("RSA").generatePrivate(
                    new PKCS8EncodedKeySpec(Files.readAllBytes(keyFile.toPath())));
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Files.readAllBytes(certFile.toPath())));
            return new AdbKey(priv, c);
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048, new SecureRandom());
        KeyPair kp = g.generateKeyPair();
        X509Certificate c = selfSign(kp);
        dir.mkdirs();
        write(new File(dir, "adbkey.crt.tmp"), c.getEncoded(), certFile);
        write(new File(dir, "adbkey.pk8.tmp"), kp.getPrivate().getEncoded(), keyFile);
        return new AdbKey(kp.getPrivate(), c);
    }

    /** Builds an identity from an existing key (tests only). */
    static AdbKey fromKeyPair(KeyPair kp) throws Exception { return new AdbKey(kp.getPrivate(), selfSign(kp)); }

    private static void write(File tmp, byte[] data, File dst) throws Exception {
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); }
        if (!tmp.renameTo(dst)) throw new java.io.IOException("rename failed: " + dst);
    }

    // ---- adb public key format (struct RSAPublicKey in adb/crypto/rsa_2048_key.cpp) ----
    /** "BASE64 name" as written to adb_keys and sent in the pairing PeerInfo. */
    String adbPublicKey(String name) {
        BigInteger n = publicKey.getModulus();
        int words = 64;
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.mod(r32).modInverse(r32).negate().mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        b.put(Spake2.intToLe(n, 256));
        b.put(Spake2.intToLe(rr, 256));
        b.putInt(publicKey.getPublicExponent().intValue());
        return Base64.getEncoder().encodeToString(b.array()) + " " + name;
    }

    // ---- TLS ----
    /** TLS 1.3 context that always offers our certificate and accepts any server certificate (as adb does). */
    SSLContext sslContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(new KeyManager[]{new KeyManagerImpl()}, new TrustManager[]{new TrustAll()}, new SecureRandom());
        return ctx;
    }

    private final class KeyManagerImpl extends X509ExtendedKeyManager {
        @Override public String[] getClientAliases(String t, Principal[] i) { return new String[]{"adb"}; }
        @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return "adb"; }
        @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return "adb"; }
        @Override public String[] getServerAliases(String t, Principal[] i) { return new String[]{"adb"}; }
        @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return "adb"; }
        @Override public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) { return "adb"; }
        @Override public X509Certificate[] getCertificateChain(String a) { return new X509Certificate[]{cert}; }
        @Override public PrivateKey getPrivateKey(String a) { return privateKey; }
    }

    private static final class TrustAll extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
        @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}
        @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    // ---- minimal DER writer for a self-signed X.509 v3 certificate ----
    private static final byte[] SHA256_RSA = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86,
            (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b, 0x05, 0x00};

    private static X509Certificate selfSign(KeyPair kp) throws Exception {
        byte[] name = der(0x30, der(0x31, der(0x30, cat(der(0x06, new byte[]{0x55, 0x04, 0x03}),
                der(0x0c, "KikoHop".getBytes("UTF-8"))))));
        byte[] validity = der(0x30, cat(der(0x17, "250101000000Z".getBytes("US-ASCII")),
                der(0x17, "491231235959Z".getBytes("US-ASCII"))));
        byte[] tbs = der(0x30, cat(
                der(0xa0, der(0x02, new byte[]{2})),          // version v3
                der(0x02, new byte[]{1}),                       // serial
                SHA256_RSA, name, validity, name,
                kp.getPublic().getEncoded()));                  // SubjectPublicKeyInfo
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(kp.getPrivate());
        s.update(tbs);
        byte[] sig = s.sign();
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        byte[] certDer = der(0x30, cat(tbs, SHA256_RSA, der(0x03, bits)));
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));
    }

    private static byte[] der(int tag, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = body.length;
        if (n < 0x80) o.write(n);
        else if (n < 0x100) { o.write(0x81); o.write(n); }
        else if (n < 0x10000) { o.write(0x82); o.write(n >> 8); o.write(n); }
        else { o.write(0x83); o.write(n >> 16); o.write(n >> 8); o.write(n); }
        o.write(body, 0, n);
        return o.toByteArray();
    }

    private static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }
}
