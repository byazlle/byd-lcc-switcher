package com.byazlle.lccswitch;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.CRC32;

/**
 * 纯 Java 实现的 ADB 客户端（仅依赖本机 adbd 的 TCP 端口 5555）。
 * 支持：AUTH(签名 + 公钥授权)、shell_v2(raw) 命令执行、经 stdin 上传文件。
 */
public class AdbClient {

    private static final int A_CNXN = 0x4e584e43; // CNXN
    private static final int A_AUTH = 0x48545541; // AUTH
    private static final int A_OPEN = 0x4e45504f; // OPEN
    private static final int A_OKAY = 0x59414b4f; // OKAY
    private static final int A_CLSE = 0x45534c43; // CLSE
    private static final int A_WRTE = 0x45545257; // WRTE

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static final int MY_MAX_DATA = 256 * 1024;
    private static final int SHELL_STDIN = 0;
    private static final int SHELL_STDOUT = 1;
    private static final int SHELL_STDERR = 2;
    private static final int SHELL_EXIT = 3;
    private static final int SHELL_CLOSE_STDIN = 4;

    public interface Listener {
        void onLog(String msg);
        /** 车机屏幕上已弹出“允许 USB 调试吗？”，需要用户点允许 */
        void onNeedAuthorize();
    }

    public interface Progress {
        void onProgress(long sent, long total);
    }

    public static class ExecResult {
        public int exit = Integer.MIN_VALUE;
        public String stdout = "";
        public String stderr = "";

        public String text() {
            return (stdout + (stderr.isEmpty() ? "" : "\n" + stderr)).trim();
        }
    }

    private static class Msg {
        int cmd, a0, a1;
        byte[] data;
    }

    private final File keyDir;
    private final Listener listener;
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private int maxData = MY_MAX_DATA;
    private int nextLocal = 1;
    private PrivateKey privKey;
    private PublicKey pubKey;
    private volatile boolean connected = false;
    private String banner = "";

    public AdbClient(File keyDir, Listener listener) {
        this.keyDir = keyDir;
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected && socket != null && socket.isConnected() && !socket.isClosed();
    }

    public String getBanner() {
        return banner;
    }

    // ------------------------------------------------------------------ connect

    public void connect(String host, int port) throws IOException {
        disconnect();
        try {
            loadOrCreateKeys();
        } catch (Exception e) {
            throw new IOException("生成密钥失败: " + e);
        }
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host, port), 6000);
            s.setTcpNoDelay(true);
            s.setSoTimeout(20000);
            socket = s;
            in = s.getInputStream();
            out = s.getOutputStream();

            maxData = MY_MAX_DATA;
            sendMsg(A_CNXN, 0x01000000, MY_MAX_DATA,
                    "host::features=shell_v2,cmd,stat_v2\0".getBytes(StandardCharsets.US_ASCII));

            int tokenCount = 0;
            while (true) {
                Msg m;
                try {
                    m = readMsg();
                } catch (SocketTimeoutException te) {
                    throw new IOException("等待车机响应超时（若车机屏幕已弹窗，请点“允许”）");
                }
                if (m.cmd == A_CNXN) {
                    banner = new String(m.data, StandardCharsets.US_ASCII).trim();
                    maxData = parseMaxData(m.a1, banner);
                    connected = true;
                    s.setSoTimeout(30000);
                    listener.onLog("ADB 已连接（maxdata=" + maxData + "）");
                    return;
                }
                if (m.cmd == A_AUTH) {
                    if (m.a0 == AUTH_TOKEN) {
                        tokenCount++;
                        if (tokenCount == 1) {
                            listener.onLog("收到认证请求，用本机密钥签名…");
                            try {
                                sendMsg(A_AUTH, AUTH_SIGNATURE, 0, signToken(m.data));
                            } catch (Exception e) {
                                throw new IOException("签名失败: " + e);
                            }
                        } else if (tokenCount == 2) {
                            listener.onNeedAuthorize();
                            s.setSoTimeout(180000);
                            sendMsg(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload());
                        } else {
                            if (tokenCount > 6) throw new IOException("车机拒绝了调试授权");
                            s.setSoTimeout(180000);
                            sendMsg(A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload());
                        }
                    }
                    continue;
                }
                if (m.cmd == A_CLSE) {
                    throw new IOException("连接被车机拒绝");
                }
            }
        } catch (IOException e) {
            disconnectQuietly();
            throw e;
        }
    }

    private static int parseMaxData(int arg1, String banner) {
        int v = arg1;
        int idx = banner.indexOf("maxdata=");
        if (idx >= 0) {
            int end = idx + 8;
            while (end < banner.length() && Character.isDigit(banner.charAt(end))) end++;
            try {
                v = Integer.parseInt(banner.substring(idx + 8, end));
            } catch (Exception ignored) {
            }
        }
        if (v < 4096) v = 4096;
        if (v > 1024 * 1024) v = 1024 * 1024;
        return v;
    }

    public void disconnect() {
        connected = false;
        disconnectQuietly();
    }

    private void disconnectQuietly() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    // ------------------------------------------------------------------ keys

    private void loadOrCreateKeys() throws Exception {
        File f = new File(keyDir, "adb_key.txt");
        if (f.exists()) {
            try {
                String all = new String(readAll(f), StandardCharsets.US_ASCII);
                String[] lines = all.split("\\r?\\n");
                byte[] pkcs8 = Base64.getDecoder().decode(lines[0].trim());
                byte[] x509 = Base64.getDecoder().decode(lines[1].trim());
                KeyFactory kf = KeyFactory.getInstance("RSA");
                privKey = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
                pubKey = kf.generatePublic(new X509EncodedKeySpec(x509));
                return;
            } catch (Exception ignored) {
            }
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        privKey = kp.getPrivate();
        pubKey = kp.getPublic();
        String s = Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded())
                + "\n"
                + Base64.getEncoder().encodeToString(kp.getPublic().getEncoded())
                + "\n";
        if (!keyDir.exists()) keyDir.mkdirs();
        FileOutputStream fo = new FileOutputStream(f);
        try {
            fo.write(s.getBytes(StandardCharsets.US_ASCII));
        } finally {
            fo.close();
        }
        listener.onLog("已生成 ADB 密钥");
    }

    private static byte[] readAll(File f) throws IOException {
        java.io.FileInputStream fis = new java.io.FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = fis.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        } finally {
            fis.close();
        }
    }

    private byte[] signToken(byte[] token) throws Exception {
        Signature sig = Signature.getInstance("SHA1withRSA");
        sig.initSign(privKey);
        sig.update(token);
        return sig.sign();
    }

    /** adb 公钥格式：524 字节 Android RSAPublicKey 结构体 base64 + 空格 + 标识 + NUL */
    private byte[] publicKeyPayload() {
        RSAPublicKey pub = (RSAPublicKey) pubKey;
        BigInteger n = pub.getModulus();
        BigInteger exp = pub.getPublicExponent();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.modInverse(r32).negate().mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n); // R^2 mod N, R = 2^2048

        ByteBuffer bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(524);
        bb.putInt(n0inv.intValue());
        bb.put(leBytes(n, 256));
        bb.put(leBytes(rr, 256));
        bb.putInt(exp.intValue());

        String b64 = Base64.getEncoder().encodeToString(bb.array());
        byte[] id = "byd@car\0".getBytes(StandardCharsets.US_ASCII);
        byte[] b64b = b64.getBytes(StandardCharsets.US_ASCII);
        byte[] outb = new byte[b64b.length + 1 + id.length];
        System.arraycopy(b64b, 0, outb, 0, b64b.length);
        outb[b64b.length] = ' ';
        System.arraycopy(id, 0, outb, b64b.length + 1, id.length);
        return outb;
    }

    private static byte[] leBytes(BigInteger v, int size) {
        byte[] be = v.toByteArray();
        byte[] le = new byte[size];
        int n = Math.min(be.length, size);
        for (int i = 0; i < n; i++) {
            le[i] = be[be.length - 1 - i];
        }
        return le;
    }

    // ------------------------------------------------------------------ transport

    private synchronized void sendMsg(int cmd, int a0, int a1, byte[] data) throws IOException {
        if (out == null) throw new IOException("ADB 未连接");
        int len = data == null ? 0 : data.length;
        ByteBuffer bb = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(cmd);
        bb.putInt(a0);
        bb.putInt(a1);
        bb.putInt(len);
        bb.putInt(crc32(data));
        bb.putInt(~cmd);
        if (len > 0) bb.put(data);
        out.write(bb.array());
        out.flush();
    }

    private static int crc32(byte[] d) {
        if (d == null || d.length == 0) return 0;
        CRC32 c = new CRC32();
        c.update(d);
        return (int) c.getValue();
    }

    private Msg readMsg() throws IOException {
        byte[] h = new byte[24];
        readFully(h);
        ByteBuffer bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = bb.getInt();
        m.a0 = bb.getInt();
        m.a1 = bb.getInt();
        int len = bb.getInt();
        bb.getInt(); // crc
        int magic = bb.getInt();
        if (magic != ~m.cmd) throw new IOException("协议错误：magic 不匹配");
        if (len < 0 || len > 4 * 1024 * 1024) throw new IOException("协议错误：长度非法 " + len);
        byte[] d = new byte[len];
        if (len > 0) readFully(d);
        m.data = d;
        return m;
    }

    private void readFully(byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("连接已断开");
            off += n;
        }
    }

    // ------------------------------------------------------------------ shell session

    private class Sess {
        int lid;
        int rid;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        StringBuilder outBuf = new StringBuilder();
        StringBuilder errBuf = new StringBuilder();
        int exit = Integer.MIN_VALUE;
        boolean closed = false;

        void feed(byte[] data) {
            raw.write(data, 0, data.length);
            byte[] a = raw.toByteArray();
            int pos = 0;
            while (a.length - pos >= 5) {
                int id = a[pos] & 0xff;
                int len = le32(a, pos + 1);
                if (len < 0 || a.length - pos - 5 < len) break;
                if (id == SHELL_STDOUT) {
                    outBuf.append(new String(a, pos + 5, len, StandardCharsets.UTF_8));
                } else if (id == SHELL_STDERR) {
                    errBuf.append(new String(a, pos + 5, len, StandardCharsets.UTF_8));
                } else if (id == SHELL_EXIT && len >= 1) {
                    exit = a[pos + 5] & 0xff;
                }
                pos += 5 + len;
            }
            raw.reset();
            if (pos < a.length) raw.write(a, pos, a.length - pos);
        }

        void sendRaw(byte[] payload) throws IOException {
            int off = 0;
            while (off < payload.length) {
                int n = Math.min(maxData, payload.length - off);
                byte[] part = (off == 0 && n == payload.length)
                        ? payload
                        : Arrays.copyOfRange(payload, off, off + n);
                sendMsg(A_WRTE, lid, rid, part);
                awaitAck();
                off += n;
            }
        }

        void awaitAck() throws IOException {
            while (true) {
                Msg m = readMsg();
                if (m.cmd == A_OKAY && m.a1 == lid) return;
                if (m.cmd == A_WRTE && m.a1 == lid) {
                    sendMsg(A_OKAY, lid, m.a0, null);
                    feed(m.data);
                    continue;
                }
                if (m.cmd == A_CLSE && m.a1 == lid) {
                    closed = true;
                    return;
                }
            }
        }

        void readToClose() throws IOException {
            while (!closed) {
                Msg m = readMsg();
                if (m.cmd == A_WRTE && m.a1 == lid) {
                    sendMsg(A_OKAY, lid, m.a0, null);
                    feed(m.data);
                } else if (m.cmd == A_CLSE && m.a1 == lid) {
                    closed = true;
                }
            }
        }
    }

    private static int le32(byte[] a, int p) {
        return (a[p] & 0xff)
                | ((a[p + 1] & 0xff) << 8)
                | ((a[p + 2] & 0xff) << 16)
                | ((a[p + 3] & 0xff) << 24);
    }

    private Sess openSess(String service) throws IOException {
        if (socket == null) throw new IOException("ADB 未连接");
        Sess s = new Sess();
        s.lid = nextLocal++;
        sendMsg(A_OPEN, s.lid, 0, (service + "\0").getBytes(StandardCharsets.UTF_8));
        while (true) {
            Msg m = readMsg();
            if (m.cmd == A_OKAY && m.a1 == s.lid) {
                s.rid = m.a0;
                return s;
            }
            if (m.cmd == A_CLSE && m.a1 == s.lid) {
                throw new IOException("车机拒绝打开通道: " + service);
            }
        }
    }

    /** 执行 shell 命令（shell_v2 raw 协议，无 pty），返回 stdout/stderr/exit */
    public ExecResult exec(String cmd, int timeoutMs) throws IOException {
        if (!isConnected()) throw new IOException("ADB 未连接");
        socket.setSoTimeout(timeoutMs);
        Sess s = openSess("shell,v2,raw:" + cmd);
        try {
            s.readToClose();
        } catch (SocketTimeoutException te) {
            throw new IOException("命令执行超时: " + cmd);
        } finally {
            try {
                socket.setSoTimeout(30000);
            } catch (Exception ignored) {
            }
        }
        ExecResult r = new ExecResult();
        r.exit = s.exit;
        r.stdout = s.outBuf.toString();
        r.stderr = s.errBuf.toString();
        return r;
    }

    /** 将 src 的 total 字节上传到车机 remotePath（经 shell stdin 管道写入，二进制安全） */
    public void pushStream(String remotePath, InputStream src, long total, Progress cb) throws IOException {
        if (!isConnected()) throw new IOException("ADB 未连接");
        if (remotePath == null || !remotePath.matches("[A-Za-z0-9/._-]+")) {
            throw new IOException("非法路径");
        }
        socket.setSoTimeout(120000);
        Sess s = openSess("shell,v2,raw:cat > " + remotePath);
        long sent = 0;
        try {
            byte[] buf = new byte[65536];
            while (true) {
                int n = src.read(buf);
                if (n <= 0) break;
                int off = 0;
                while (off < n) {
                    int part = Math.min(n - off, Math.max(1024, maxData - 5));
                    byte[] frame = new byte[5 + part];
                    frame[0] = SHELL_STDIN;
                    frame[1] = (byte) (part & 0xff);
                    frame[2] = (byte) ((part >> 8) & 0xff);
                    frame[3] = (byte) ((part >> 16) & 0xff);
                    frame[4] = (byte) ((part >> 24) & 0xff);
                    System.arraycopy(buf, off, frame, 5, part);
                    s.sendRaw(frame);
                    off += part;
                    sent += part;
                    if (cb != null) cb.onProgress(sent, total);
                }
            }
            s.sendRaw(new byte[]{SHELL_CLOSE_STDIN, 0, 0, 0, 0});
            s.readToClose();
        } catch (SocketTimeoutException te) {
            throw new IOException("传输超时");
        } finally {
            try {
                src.close();
            } catch (Exception ignored) {
            }
            try {
                socket.setSoTimeout(30000);
            } catch (Exception ignored) {
            }
        }
        if (s.exit != 0) throw new IOException("写入失败（exit=" + s.exit + "）" + s.errBuf);
        if (total > 0 && sent != total) throw new IOException("传输不完整 " + sent + "/" + total);
    }
}
