package local.yt2st;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * SPAKE2 over Ed25519, wire-compatible with BoringSSL's spake25519 (used by `adb pair`).
 * Written from boringssl/crypto/curve25519/spake25519.cc. BigInteger arithmetic: slow-ish
 * (a few ms) and not constant-time, which is fine for a one-time local pairing.
 */
final class Spake2 {
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.shiftLeft(1).mod(P);
    private static final BigInteger SQRT_M1 = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
    /** Order of the prime-order subgroup. */
    static final BigInteger L = BigInteger.ONE.shiftLeft(252).add(new BigInteger("27742317777372353535851937790883648493"));

    static final Point B = Point.fromY(BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P), 0);
    // Encoded points from spake25519.cc
    static final Point M = Point.decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"));
    static final Point N = Point.decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"));

    /** Extended twisted-Edwards coordinates (a = -1). */
    static final class Point {
        final BigInteger x, y, z, t;
        Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) { this.x = x; this.y = y; this.z = z; this.t = t; }
        static final Point ZERO = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);

        static Point affine(BigInteger x, BigInteger y) { return new Point(x, y, BigInteger.ONE, x.multiply(y).mod(P)); }

        /** Recovers x from y and the sign bit; null if not on the curve. */
        static Point fromY(BigInteger y, int sign) {
            if (y.compareTo(P) >= 0) return null;
            BigInteger y2 = y.multiply(y).mod(P);
            BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
            BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
            BigInteger xx = u.multiply(v.modInverse(P)).mod(P);
            BigInteger x = xx.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
            if (!x.multiply(x).mod(P).equals(xx)) {
                x = x.multiply(SQRT_M1).mod(P);
                if (!x.multiply(x).mod(P).equals(xx)) return null;
            }
            if (x.testBit(0) != (sign == 1)) x = P.subtract(x).mod(P);
            return affine(x, y);
        }

        static Point decode(byte[] s) {
            if (s.length != 32) return null;
            byte[] le = s.clone();
            int sign = (le[31] >> 7) & 1;
            le[31] &= 0x7f;
            return fromY(leToInt(le), sign);
        }

        byte[] encode() {
            BigInteger zi = z.modInverse(P);
            BigInteger ax = x.multiply(zi).mod(P), ay = y.multiply(zi).mod(P);
            byte[] out = intToLe(ay, 32);
            if (ax.testBit(0)) out[31] |= (byte) 0x80;
            return out;
        }

        Point add(Point q) {
            BigInteger a = y.subtract(x).multiply(q.y.subtract(q.x)).mod(P);
            BigInteger b = y.add(x).multiply(q.y.add(q.x)).mod(P);
            BigInteger c = t.multiply(D2).multiply(q.t).mod(P);
            BigInteger d = z.shiftLeft(1).multiply(q.z).mod(P);
            BigInteger e = b.subtract(a), f = d.subtract(c), g = d.add(c), h = b.add(a);
            return new Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P));
        }

        Point negate() { return new Point(P.subtract(x).mod(P), y, z, P.subtract(t).mod(P)); }

        Point mul(BigInteger k) {
            Point r = ZERO;
            for (int i = k.bitLength() - 1; i >= 0; i--) {
                r = r.add(r);
                if (k.testBit(i)) r = r.add(this);
            }
            return r;
        }
    }

    // ---- protocol ----
    final boolean alice;
    private final byte[] myName, theirName;
    private BigInteger privateKey, passwordScalar;
    private byte[] passwordHash, myMsg;

    /** Names are used exactly as given (adb passes C string literals including the trailing NUL). */
    Spake2(boolean alice, byte[] myName, byte[] theirName) {
        this.alice = alice;
        this.myName = myName;
        this.theirName = theirName;
    }

    byte[] generateMsg(byte[] password) throws Exception {
        return generateMsg(password, null);
    }

    /** @param random64 optional fixed randomness (tests); null = SecureRandom. */
    byte[] generateMsg(byte[] password, byte[] random64) throws Exception {
        byte[] r = random64 != null ? random64 : new byte[64];
        if (random64 == null) new SecureRandom().nextBytes(r);
        // x25519_sc_reduce then left_shift_3 (multiply by the cofactor)
        privateKey = leToInt(r).mod(L).shiftLeft(3);
        Point p = B.mul(privateKey);

        passwordHash = MessageDigest.getInstance("SHA-512").digest(password);
        BigInteger w = leToInt(passwordHash).mod(L);
        // BoringSSL's "password scalar hack": add l, 2l, 4l to clear the low three bits.
        BigInteger order = L;
        for (int bit = 0; bit < 3; bit++) {
            if (w.testBit(bit)) w = w.add(order);
            order = order.shiftLeft(1);
        }
        passwordScalar = w;
        Point mask = (alice ? M : N).mul(passwordScalar);
        myMsg = p.add(mask).encode();
        return myMsg.clone();
    }

    /** Returns the 64-byte shared key, or throws if the peer's message is invalid. */
    byte[] processMsg(byte[] theirMsg) throws Exception {
        if (theirMsg.length != 32) throw new IllegalArgumentException("bad SPAKE2 message length");
        Point q = Point.decode(theirMsg);
        if (q == null) throw new IllegalArgumentException("SPAKE2 point not on curve");
        Point peersMask = (alice ? N : M).mul(passwordScalar);
        Point shared = q.add(peersMask.negate()).mul(privateKey);
        byte[] dh = shared.encode();

        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        if (alice) {
            update(sha, myName); update(sha, theirName); update(sha, myMsg); update(sha, theirMsg);
        } else {
            update(sha, theirName); update(sha, myName); update(sha, theirMsg); update(sha, myMsg);
        }
        update(sha, dh);
        update(sha, passwordHash);
        return sha.digest();
    }

    private static void update(MessageDigest sha, byte[] data) {
        long l = data.length;
        for (int i = 0; i < 8; i++) { sha.update((byte) l); l >>>= 8; }
        sha.update(data);
    }

    // ---- helpers ----
    static BigInteger leToInt(byte[] le) {
        byte[] be = new byte[le.length + 1];
        for (int i = 0; i < le.length; i++) be[le.length - i] = le[i];
        return new BigInteger(be);
    }

    static byte[] intToLe(BigInteger v, int len) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < len && i < be.length; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}
