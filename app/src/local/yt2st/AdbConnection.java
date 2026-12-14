package local.yt2st;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.SSLSocket;

/**
 * Minimal adb client over TLS (wireless debugging): CNXN -> STLS -> TLS 1.3 with our certificate
 * -> CNXN, then one stream (OPEN "shell:...") whose output is exposed as an InputStream.
 * Protocol: adb/protocol.txt (AOSP). One stream per connection keeps this tiny.
 */
final class AdbConnection implements Closeable {
    static final int A_CNXN = 0x4e584e43, A_STLS = 0x534c5453, A_OPEN = 0x4e45504f, A_OKAY = 0x59414b4f,
            A_CLSE = 0x45534c43, A_WRTE = 0x45545257, A_AUTH = 0x48545541;
    static final int A_VERSION = 0x01000001, A_STLS_VERSION = 0x01000000, MAX_PAYLOAD = 1024 * 1024;

    private final Socket raw;
    private SSLSocket tls;
    private DataInputStream in;
    private OutputStream out;
    /** Device banner from the final CNXN, e.g. "device::ro.product.name=...". */
    String banner = "";

    private AdbConnection(Socket raw) { this.raw = raw; }

    /** Connects and authenticates; throws if the key is not paired with this adbd. */
    static AdbConnection open(AdbKey key, String host, int port) throws Exception {
        Socket raw = new Socket();
        AdbConnection c = new AdbConnection(raw);
        try {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setSoTimeout(10000);
            raw.setTcpNoDelay(true);
            c.in = new DataInputStream(raw.getInputStream());
            c.out = raw.getOutputStream();
            c.send(A_CNXN, A_VERSION, MAX_PAYLOAD, "host::\0".getBytes(StandardCharsets.US_ASCII));
            Msg m = c.read();
            if (m.cmd == A_AUTH) throw new IOException("adbd asked for legacy AUTH (not wireless debugging?)");
            if (m.cmd != A_STLS) throw new IOException("expected STLS, got " + cmdName(m.cmd));
            c.send(A_STLS, A_STLS_VERSION, 0, new byte[0]);
            SSLSocket s = (SSLSocket) key.sslContext().getSocketFactory().createSocket(raw, host, port, true);
            s.setUseClientMode(true);
            s.setEnabledProtocols(new String[]{"TLSv1.3"});
            s.startHandshake();
            c.tls = s;
            c.in = new DataInputStream(s.getInputStream());
            c.out = s.getOutputStream();
            Msg cnxn;
            try {
                cnxn = c.read();
            } catch (IOException e) {
                // adbd checks the client certificate after the TLS 1.3 handshake and drops us here.
                throw new IOException("adbd refused our key (not paired, or pairing expired)", e);
            }
            if (cnxn.cmd != A_CNXN) throw new IOException("expected CNXN, got " + cmdName(cnxn.cmd));
            c.banner = new String(cnxn.data, StandardCharsets.UTF_8).trim();
            return c;
        } catch (Exception e) {
            c.close();
            throw e;
        }
    }

    /**
     * Opens one service stream (e.g. "shell:logcat ...") and returns its output. Reading blocks
     * until data arrives; end of stream = the service closed or the connection dropped.
     * The socket read timeout is lifted for this long-lived stream.
     */
    InputStream openStream(String service) throws IOException {
        final int localId = 1;
        send(A_OPEN, localId, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        Msg m = read();
        while (m.cmd == A_WRTE || m.cmd == A_CNXN) m = read();   // ignore anything stray
        if (m.cmd == A_CLSE) throw new IOException("adbd refused service: " + service);
        if (m.cmd != A_OKAY) throw new IOException("expected OKAY, got " + cmdName(m.cmd));
        final int remoteId = m.arg0;
        raw.setSoTimeout(0);
        if (tls != null) tls.setSoTimeout(0);   // Conscrypt keeps its own timeout for layered sockets
        return new InputStream() {
            private byte[] buf = new byte[0];
            private int pos;
            private boolean eof;

            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                while (pos >= buf.length) {
                    if (eof) return -1;
                    Msg w = AdbConnection.this.read();
                    if (w.cmd == A_WRTE && w.arg1 == localId) {
                        send(A_OKAY, localId, remoteId, new byte[0]);
                        buf = w.data;
                        pos = 0;
                    } else if (w.cmd == A_CLSE) {
                        eof = true;
                    }
                }
                int n = Math.min(len, buf.length - pos);
                System.arraycopy(buf, pos, b, off, n);
                pos += n;
                return n;
            }
        };
    }

    // ---- framing ----
    static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private synchronized void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd);
        out.write(h.array());
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private Msg read() throws IOException {
        byte[] hb = new byte[24];
        in.readFully(hb);
        ByteBuffer h = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int len = h.getInt();
        h.getInt();
        int magic = h.getInt();
        if (magic != ~m.cmd) throw new IOException("bad adb packet magic");
        if (len < 0 || len > MAX_PAYLOAD) throw new IOException("bad adb payload length " + len);
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    static String cmdName(int cmd) {
        byte[] b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(cmd).array();
        return new String(b, StandardCharsets.US_ASCII);
    }

    @Override public void close() {
        try { if (tls != null) tls.close(); } catch (IOException ignored) {}
        try { raw.close(); } catch (IOException ignored) {}
    }
}
