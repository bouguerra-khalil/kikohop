package local.yt2st;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * Test harness for the self-ADB code (not part of the APK). See run.sh.
 *   vectors                         - offline checks (Ed25519 RFC 8032, SPAKE2 points, round trips)
 *   server PORT CODE                - throwaway pairing server (run on the TV via app_process); pair
 *                                     to it with the real `adb pair HOST:PORT CODE` from a computer
 *   selfpair CODE                   - our client against our server, in-process (TV)
 *   connect HOST PORT ADBKEY_PEM [SERVICE] - adb-over-TLS connection with an existing paired key
 */
public class SelfAdbTest {
    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "vectors": vectors(); break;
            case "server": server(Integer.parseInt(a[1]), a[2], false); break;
            case "selfpair": selfpair(a[1]); break;
            case "connect": connect(a[1], Integer.parseInt(a[2]), a[3], a.length > 4 ? a[4] : "shell:echo hello from adbd; id"); break;
            default: throw new IllegalArgumentException(a[0]);
        }
    }

    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) System.exit(1);
    }

    static void vectors() throws Exception {
        // RFC 8032 test 1: public key from secret key
        byte[] sk = Spake2.hex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
        byte[] h = MessageDigest.getInstance("SHA-512").digest(sk);
        byte[] a = Arrays.copyOf(h, 32);
        a[0] &= (byte) 248; a[31] &= 127; a[31] |= 64;
        byte[] pub = Spake2.B.mul(Spake2.leToInt(a)).encode();
        check(Arrays.equals(pub, Spake2.hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")), "Ed25519 RFC 8032 public key");
        // M and N decode to the x coordinates quoted in spake25519.cc
        BigInteger mx = new BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232");
        BigInteger nx = new BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424");
        check(Spake2.M.x.equals(mx) && Spake2.N.x.equals(nx), "M/N points decode to BoringSSL's coordinates");
        // M/N come straight from a hash, so they may carry a small-order component; that is why
        // BoringSSL's "password scalar hack" exists. We use the exact scalar, so it does not matter.
        System.out.println("info: l*M is identity: " + (Spake2.M.mul(Spake2.L).encode()[0] == 1) + ", l*N: " + (Spake2.N.mul(Spake2.L).encode()[0] == 1));
        // round trip
        byte[] pw = "123456".getBytes();
        Spake2 alice = new Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME);
        Spake2 bob = new Spake2(false, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME);
        byte[] ma = alice.generateMsg(pw), mb = bob.generateMsg(pw);
        check(Arrays.equals(alice.processMsg(mb), bob.processMsg(ma)), "SPAKE2 alice/bob agree");
        Spake2 bad = new Spake2(false, AdbPairing.SERVER_NAME, AdbPairing.CLIENT_NAME);
        Spake2 alice2 = new Spake2(true, AdbPairing.CLIENT_NAME, AdbPairing.SERVER_NAME);
        byte[] m2 = alice2.generateMsg(pw), mbad = bad.generateMsg("654321".getBytes());
        check(!Arrays.equals(alice2.processMsg(mbad), bad.processMsg(m2)), "SPAKE2 wrong password disagrees");
        // HKDF RFC 5869 test 3 (empty salt and info)
        byte[] okm = AdbPairing.hkdfSha256(Spake2.hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"), new byte[0], 42);
        check(Arrays.equals(okm, Spake2.hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")), "HKDF-SHA256 RFC 5869 test 3");
        // session round trip
        byte[] exp = new byte[64];
        AdbPairing.Session c = new AdbPairing.Session(true, "123456", exp), s = new AdbPairing.Session(false, "123456", exp);
        c.init(s.msg); s.init(c.msg);
        byte[] info = new byte[8192]; info[1] = 42;
        check(Arrays.equals(s.decrypt(c.encrypt(info)), info) && Arrays.equals(c.decrypt(s.encrypt(info)), info), "AES-GCM session round trip");
        // key + cert
        File dir = Files.createTempDirectory("adbkey").toFile();
        AdbKey k = AdbKey.loadOrCreate(dir), k2 = AdbKey.loadOrCreate(dir);
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
        check(k.cert.getPublicKey().equals(k2.publicKey), "key persists and reloads");
        k.cert.verify(k.publicKey);
        check(k.adbPublicKey("x@y").length() > 700, "adb public key format " + k.adbPublicKey("KikoHop@TV").substring(0, 24) + "...");
    }

    static String server(int port, String code, boolean quiet) throws Exception {
        KeyPair kp = java.security.KeyPairGenerator.getInstance("RSA").generateKeyPair();
        AdbKey key = AdbKey.fromKeyPair(kp);
        try (SSLServerSocket ss = (SSLServerSocket) key.sslContext().getServerSocketFactory().createServerSocket(port)) {
            ss.setNeedClientAuth(true);
            ss.setEnabledProtocols(new String[]{"TLSv1.3"});
            System.out.println("pairing server listening on " + port);
            try (SSLSocket s = (SSLSocket) ss.accept()) {
                s.startHandshake();
                byte[] exported = android.net.ssl.SSLSockets.exportKeyingMaterial(s, AdbPairing.EXPORT_LABEL, null, AdbPairing.EXPORT_LEN);
                AdbPairing.Session sess = new AdbPairing.Session(false, code, exported);
                DataInputStream in = new DataInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();
                byte[] theirMsg = AdbPairing.readPacket(in, AdbPairing.TYPE_SPAKE2);
                AdbPairing.writePacket(out, AdbPairing.TYPE_SPAKE2, sess.msg);
                sess.init(theirMsg);
                byte[] info = sess.decrypt(AdbPairing.readPacket(in, AdbPairing.TYPE_PEER_INFO));
                int end = 1;
                while (end < info.length && info[end] != 0) end++;
                String peer = new String(info, 1, end - 1, StandardCharsets.US_ASCII);
                System.out.println("PASS decrypted client PeerInfo type=" + info[0] + " len=" + info.length + " key=" + peer.substring(0, Math.min(40, peer.length())) + "... name=" + peer.substring(peer.indexOf(' ') + 1));
                byte[] mine = new byte[AdbPairing.PEER_INFO_SIZE];
                mine[0] = AdbPairing.PEER_DEVICE_GUID;
                byte[] guid = "adb-TESTSERVER".getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(guid, 0, mine, 1, guid.length);
                AdbPairing.writePacket(out, AdbPairing.TYPE_PEER_INFO, sess.encrypt(mine));
                Thread.sleep(500);
                return peer;
            }
        }
    }

    static void selfpair(String code) throws Exception {
        Thread t = new Thread(() -> { try { server(37779, code, true); } catch (Exception e) { e.printStackTrace(); } });
        t.start();
        Thread.sleep(800);
        File dir = new File("/data/local/tmp/selfadb-key");
        String guid = AdbPairing.pair(AdbKey.loadOrCreate(dir), "127.0.0.1", 37779, code, "KikoHop@test");
        for (File f : dir.listFiles()) f.delete();
        dir.delete();
        check("adb-TESTSERVER".equals(guid), "our client paired with our server, guid=" + guid);
        t.join();
    }

    static void connect(String host, int port, String pemPath, String service) throws Exception {
        String pem = new String(Files.readAllBytes(new File(pemPath).toPath()), StandardCharsets.US_ASCII)
                .replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        RSAPrivateCrtKey priv = (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        java.security.PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(priv.getModulus(), priv.getPublicExponent()));
        AdbKey key = AdbKey.fromKeyPair(new KeyPair(pub, priv));
        File pubFile = new File(pemPath + ".pub");
        if (pubFile.isFile()) {
            String real = new String(Files.readAllBytes(pubFile.toPath()), StandardCharsets.US_ASCII).split(" ")[0].trim();
            check(real.equals(key.adbPublicKey("x").split(" ")[0]), "adb public key encoding matches " + pubFile.getName());
        }
        try (AdbConnection c = AdbConnection.open(key, host, port)) {
            System.out.println("PASS connected, banner=" + c.banner);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.openStream(service)));
            String line;
            long until = System.currentTimeMillis() + 60000;
            while ((line = r.readLine()) != null && System.currentTimeMillis() < until) System.out.println("> " + line);
            System.out.println("stream ended");
        }
    }
}
