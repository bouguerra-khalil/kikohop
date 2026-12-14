package local.yt2st;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;

/**
 * `adb pair` client: registers KikoHop's key with the TV's adbd using the 6-digit code from
 * Developer options > Wireless debugging > Pair device with pairing code.
 * Protocol: adb/pairing_connection/pairing_connection.cpp + pairing_auth/*.cpp (AOSP).
 */
final class AdbPairing {
    static final byte[] CLIENT_NAME = "adb pair client\0".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SERVER_NAME = "adb pair server\0".getBytes(StandardCharsets.US_ASCII);
    static final String EXPORT_LABEL = "adb-label\0";
    static final int EXPORT_LEN = 64;
    static final int PEER_INFO_SIZE = 8192;
    static final int TYPE_SPAKE2 = 0, TYPE_PEER_INFO = 1;
    static final int PEER_RSA_PUB_KEY = 0, PEER_DEVICE_GUID = 1;

    /** Pairs and returns the device GUID reported by adbd. Throws with a readable message on failure. */
    static String pair(AdbKey key, String host, int port, String code, String deviceName) throws Exception {
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 5000);
        raw.setSoTimeout(15000);
        raw.setTcpNoDelay(true);
        try (SSLSocket s = (SSLSocket) key.sslContext().getSocketFactory().createSocket(raw, host, port, true)) {
            s.setUseClientMode(true);
            s.setEnabledProtocols(new String[]{"TLSv1.3"});
            s.startHandshake();
            byte[] exported = android.net.ssl.SSLSockets.exportKeyingMaterial(s, EXPORT_LABEL, null, EXPORT_LEN);
            Session sess = new Session(true, code, exported);
            DataInputStream in = new DataInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            writePacket(out, TYPE_SPAKE2, sess.msg);
            byte[] theirMsg = readPacket(in, TYPE_SPAKE2);
            sess.init(theirMsg);

            byte[] info = new byte[PEER_INFO_SIZE];
            info[0] = PEER_RSA_PUB_KEY;
            byte[] pub = key.adbPublicKey(deviceName).getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(pub, 0, info, 1, Math.min(pub.length, PEER_INFO_SIZE - 2));
            writePacket(out, TYPE_PEER_INFO, sess.encrypt(info));

            byte[] reply;
            try {
                reply = readPacket(in, TYPE_PEER_INFO);
            } catch (IOException e) {
                throw new IOException("TV rejected the pairing (wrong or expired code?)", e);
            }
            byte[] theirInfo = sess.decrypt(reply);
            if (theirInfo.length != PEER_INFO_SIZE) throw new IOException("bad peer info size " + theirInfo.length);
            int end = 1;
            while (end < theirInfo.length && theirInfo[end] != 0) end++;
            return new String(theirInfo, 1, end - 1, StandardCharsets.US_ASCII);
        }
    }

    /** SPAKE2 + AES-128-GCM state for one pairing connection (either role). */
    static final class Session {
        final Spake2 spake;
        final byte[] msg;
        private SecretKeySpec aes;
        private long encSeq, decSeq;

        Session(boolean client, String code, byte[] exported) throws Exception {
            byte[] pw = code.getBytes(StandardCharsets.US_ASCII);
            byte[] password = new byte[pw.length + exported.length];
            System.arraycopy(pw, 0, password, 0, pw.length);
            System.arraycopy(exported, 0, password, pw.length, exported.length);
            spake = client ? new Spake2(true, CLIENT_NAME, SERVER_NAME) : new Spake2(false, SERVER_NAME, CLIENT_NAME);
            msg = spake.generateMsg(password);
        }

        void init(byte[] theirMsg) throws Exception {
            byte[] keyMaterial = spake.processMsg(theirMsg);
            aes = new SecretKeySpec(hkdfSha256(keyMaterial, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII), 16), "AES");
        }

        byte[] encrypt(byte[] plain) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, aes, new GCMParameterSpec(128, nonce(encSeq++)));
            return c.doFinal(plain);
        }

        byte[] decrypt(byte[] data) throws Exception {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, aes, new GCMParameterSpec(128, nonce(decSeq++)));
            return c.doFinal(data);
        }

        private static byte[] nonce(long seq) {
            return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(seq).array();
        }
    }

    /** HKDF-SHA256 with an empty salt (RFC 5869). */
    static byte[] hkdfSha256(byte[] ikm, byte[] info, int len) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(new byte[32], "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] out = new byte[len];
        byte[] t = new byte[0];
        for (int i = 1, off = 0; off < len; i++) {
            mac.update(t);
            mac.update(info);
            mac.update((byte) i);
            t = mac.doFinal();
            int n = Math.min(t.length, len - off);
            System.arraycopy(t, 0, out, off, n);
            off += n;
        }
        return out;
    }

    static void writePacket(OutputStream out, int type, byte[] payload) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN);
        h.put((byte) 1).put((byte) type).putInt(payload.length);
        out.write(h.array());
        out.write(payload);
        out.flush();
    }

    static byte[] readPacket(DataInputStream in, int expectedType) throws IOException {
        int version = in.readUnsignedByte();
        int type = in.readUnsignedByte();
        int len = in.readInt();
        if (version != 1) throw new IOException("unsupported pairing version " + version);
        if (type != expectedType) throw new IOException("unexpected pairing packet type " + type);
        if (len <= 0 || len > PEER_INFO_SIZE * 2) throw new IOException("bad pairing payload size " + len);
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    private AdbPairing() {}
}
