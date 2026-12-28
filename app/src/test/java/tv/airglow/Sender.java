package tv.airglow;

import com.dd.plist.*;
import com.github.serezhka.airplay.protocol.crypto.AirPlayKeyLabels;
import com.github.serezhka.airplay.protocol.fairplay.*;
import com.github.serezhka.airplay.protocol.mirror.*;
import net.i2p.crypto.eddsa.*;
import org.whispersystems.curve25519.*;

import javax.crypto.Cipher;
import javax.crypto.spec.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Pretends to be a phone, for tests and for streaming to a real TV from a computer. Handshake data: java-airplay (MIT). */
final class Sender implements Closeable {
    private static final byte[] EKEY = {
            70, 80, 76, 89, 1, 2, 1, 0, 0, 0, 0, 60, 0, 0, 0, 0, 63, 121, 70, -69, 3, -8, 117, -13, 83, 72,
            105, -51, -11, -43, -1, 17, 0, 0, 0, 16, 24, -109, 13, 105, -32, -125, -73, -128, 21, 29, -31, 72,
            -41, 112, -36, -75, 57, 110, 71, -72, -25, -59, 102, 22, 19, -43, 35, 74, -20, 86, 15, 16, 126, 5,
            15, -45};
    private static final byte[] FP1 = {
            70, 80, 76, 89, 3, 1, 1, 0, 0, 0, 0, 4, 2, 0, 0, -69};
    private static final byte[] FP2 = {
            70, 80, 76, 89, 3, 1, 3, 0, 0, 0, 0, -104, 0, -113, 26, -100, -40, -92, -10, 52, 109, 20, 120, 6,
            -62, -67, -118, 75, -47, -71, -109, -45, -61, 106, -95, 1, 36, -104, -7, 78, -1, -13, 70, 123,
            -49, 27, 49, -104, 98, 92, -94, 69, -114, 62, -48, 30, -35, 53, -25, 41, 53, 125, -7, 75, -128,
            -51, 10, -50, 35, 84, -42, -116, -29, 127, 94, 24, -16, -49, -46, 109, 65, 103, 21, 63, -64, -76,
            54, 35, 22, 111, 8, -58, 111, -45, 1, 56, 14, -80, -98, -97, -115, -24, 59, -46, -82, -57, -92,
            1, -15, -5, -67, -13, 46, 10, -43, 81, -24, 121, 63, -25, -63, 25, 35, 51, -103, -91, 53, 76,
            -59, 67, 7, 30, -68, -50, -32, -84, -123, 34, -82, 27, -85, 51, -44, 65, -60, 120, -11, 99, -50,
            -3, 66, 117, -5, 85, 90, 58, -29, 58, -40, -71, -7, -108, -7, -75};
    private static final byte[] EIV = java.util.Base64.getDecoder().decode("91IdM6RTh4keicMei2GfQA==");
    final Socket control;
    private final InputStream in;
    private final InetAddress host;
    private int cseq;
    private byte[] aes, secret;
    private Socket video;
    private FairPlayVideoCipher videoCipher;
    private long pts = System.nanoTime();
    final DatagramSocket audio = new DatagramSocket(), audioControl = new DatagramSocket();
    private int audioPort, audioControlPort;
    int seq = 1;
    /** Sent packets, for answering "send that again". */
    final Map<Integer, byte[]> sent = new LinkedHashMap<>() { protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> e) { return size() > 512; } };
    volatile int resent;

    Sender(String host, int port) throws Exception {
        this.host = InetAddress.getByName(host);
        control = new Socket(this.host, port);
        control.setTcpNoDelay(true);
        in = new BufferedInputStream(control.getInputStream());
        Thread t = new Thread(this::answerResends);
        t.setDaemon(true);
        t.start();
    }

    byte[] ask(String method, String path, String type, byte[] body) throws IOException {
        String h = method + " " + path + " RTSP/1.0\r\nCSeq: " + ++cseq + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length + "\r\n\r\n";
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(h.getBytes(StandardCharsets.US_ASCII));
        o.write(body);
        control.getOutputStream().write(o.toByteArray());
        String status = line();
        int len = 0;
        for (String l; !(l = line()).isEmpty(); ) if (l.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(l.substring(15).trim());
        byte[] r = new byte[len];
        new DataInputStream(in).readFully(r);
        if (!status.contains(" 200 ")) throw new IOException(method + " " + path + ": " + status);
        return r;
    }

    private String line() throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) { if (c < 0) throw new EOFException(); if (c != '\r') b.append((char) c); }
        return b.toString();
    }

    void connect() throws Exception {
        String bin = "application/octet-stream";
        ask("GET", "/info", bin, new byte[0]);
        ask("POST", "/pair-setup", bin, new byte[32]);
        var keys = new KeyPairGenerator().generateKeyPair();
        Curve25519 curve = Curve25519.getInstance(Curve25519.BEST);
        Curve25519KeyPair mine = curve.generateKeyPair();
        byte[] v1 = new byte[68];
        v1[0] = 1;
        System.arraycopy(mine.getPublicKey(), 0, v1, 4, 32);
        System.arraycopy(((EdDSAPublicKey) keys.getPublic()).getAbyte(), 0, v1, 36, 32);
        byte[] a = ask("POST", "/pair-verify", bin, v1), theirs = Arrays.copyOf(a, 32);
        secret = curve.calculateAgreement(theirs, mine.getPrivateKey());
        Cipher ctr = Cipher.getInstance("AES/CTR/NoPadding");
        ctr.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sha(AirPlayKeyLabels.PAIR_VERIFY_AES_KEY), "AES"), new IvParameterSpec(sha(AirPlayKeyLabels.PAIR_VERIFY_AES_IV)));
        ctr.update(a, 32, 64);
        byte[] toSign = Arrays.copyOf(mine.getPublicKey(), 64);
        System.arraycopy(theirs, 0, toSign, 32, 32);
        EdDSAEngine sign = new EdDSAEngine();
        sign.initSign(keys.getPrivate());
        byte[] v2 = new byte[68];
        System.arraycopy(ctr.update(sign.signOneShot(toSign)), 0, v2, 4, 64);
        ask("POST", "/pair-verify", bin, v2);
        ask("POST", "/fp-setup", bin, FP1);
        ask("POST", "/fp-setup", bin, FP2);
        FairPlayHandshake same = new FairPlayHandshake();
        same.fairPlaySetup(new ByteArrayInputStream(FP1), new ByteArrayOutputStream());
        same.fairPlaySetup(new ByteArrayInputStream(FP2), new ByteArrayOutputStream());
        aes = same.decryptAesKey(EKEY);
        NSDictionary d = new NSDictionary();
        d.put("ekey", EKEY);
        d.put("eiv", EIV);
        setup(d);
    }

    private byte[] sha(String label) throws Exception {
        MessageDigest m = MessageDigest.getInstance("SHA-512");
        m.update(label.getBytes(StandardCharsets.UTF_8));
        m.update(secret);
        return Arrays.copyOf(m.digest(), 16);
    }

    private NSDictionary setup(NSDictionary d) throws Exception {
        return (NSDictionary) BinaryPropertyListParser.parse(ask("SETUP", "rtsp://tv/1", "application/x-apple-binary-plist", BinaryPropertyListWriter.writeToArray(d)));
    }

    private NSDictionary stream(NSDictionary s) throws Exception {
        NSDictionary d = new NSDictionary();
        d.put("streams", new NSArray(s));
        return (NSDictionary) ((NSArray) setup(d).get("streams")).getArray()[0];
    }

    void openVideo() throws Exception {
        long id = new Random().nextLong();
        NSDictionary s = new NSDictionary();
        s.put("type", 110);
        s.put("streamConnectionID", id);
        int port = ((NSNumber) stream(s).get("dataPort")).intValue();
        videoCipher = new FairPlayVideoCipher(aes, secret, Long.toUnsignedString(id));
        video = new Socket(host, port);
        video.setTcpNoDelay(true);
    }

    void openAudio(int ct, int spf) throws Exception {
        NSDictionary s = new NSDictionary();
        s.put("type", 96);
        s.put("ct", ct);
        s.put("spf", spf);
        s.put("audioFormat", ct == 2 ? 0x40000 : ct == 4 ? 0x400000 : 0x1000000);
        s.put("controlPort", audioControl.getLocalPort());
        NSDictionary r = stream(s);
        audioPort = ((NSNumber) r.get("dataPort")).intValue();
        audioControlPort = ((NSNumber) r.get("controlPort")).intValue();
    }

    void format(byte[] sps, byte[] pps) throws IOException { packet(1, MirrorVideoFraming.buildType1CodecData(sps, pps)); }

    void frame(List<MirrorVideoFraming.Nal> nals) throws Exception {
        byte[] d = MirrorVideoFraming.toAvcc(nals);
        videoCipher.crypt(d);
        packet(0, d);
    }

    private void packet(int type, byte[] d) throws IOException {
        byte[] h = MirrorPacketHeaders.legacy(d.length, type, pts += 16_666_667), p = Arrays.copyOf(h, h.length + d.length);
        System.arraycopy(d, 0, p, h.length, d.length);
        video.getOutputStream().write(p);
    }

    void sound(byte[] d, boolean lose) throws Exception {
        byte[] p = new byte[12 + d.length];
        p[0] = (byte) 0x80;
        p[1] = 0x60;
        p[2] = (byte) (seq >> 8);
        p[3] = (byte) seq;
        MessageDigest m = MessageDigest.getInstance("SHA-512");
        m.update(aes);
        m.update(secret);
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Arrays.copyOf(m.digest(), 16), "AES"), new IvParameterSpec(EIV));
        byte[] e = d.clone();
        c.update(d, 0, d.length / 16 * 16, e, 0);
        System.arraycopy(e, 0, p, 12, d.length);
        synchronized (sent) { sent.put(seq, p); }
        if (!lose) audio.send(new DatagramPacket(p, p.length, host, audioPort));
        seq = seq + 1 & 0xffff;
    }

    private void answerResends() {
        byte[] b = new byte[64];
        while (true) {
            try {
                DatagramPacket q = new DatagramPacket(b, b.length);
                audioControl.receive(q);
                int first = (b[4] & 0xff) << 8 | b[5] & 0xff, n = (b[6] & 0xff) << 8 | b[7] & 0xff;
                for (int i = 0; i < n; i++) {
                    byte[] p;
                    synchronized (sent) { p = sent.get(first + i & 0xffff); }
                    if (p == null) continue;
                    byte[] r = new byte[p.length + 4];
                    r[0] = (byte) 0x80;
                    r[1] = (byte) 0xd6;
                    System.arraycopy(p, 0, r, 4, p.length);
                    audioControl.send(new DatagramPacket(r, r.length, host, audioControlPort));
                    resent++;
                }
            } catch (IOException e) { if (audioControl.isClosed()) return; }
        }
    }

    void set(String type, byte[] body) throws IOException { ask("SET_PARAMETER", "rtsp://tv/1", type, body); }
    void feedback() throws IOException { ask("POST", "/feedback", "application/octet-stream", new byte[0]); }
    void teardown() throws IOException { ask("TEARDOWN", "rtsp://tv/1", "application/octet-stream", new byte[0]); }
    /** Vanishes without a goodbye, like a phone leaving the Wi-Fi. */
    @Override public void close() throws IOException { control.close(); if (video != null) video.close(); audio.close(); audioControl.close(); }

    static List<byte[]> packets(byte[] f) {
        List<byte[]> l = new ArrayList<>();
        for (int i = 0; i + 2 <= f.length; ) { int n = (f[i] & 0xff) << 8 | f[i + 1] & 0xff; l.add(Arrays.copyOfRange(f, i + 2, i += 2 + n)); }
        return l;
    }

    /** Usage: host port seconds fps video.h264|- sound.bin|- codec samplesPerPacket lossPercent [end: teardown|vanish|freeze] */
    public static void main(String[] a) throws Exception {
        double seconds = Double.parseDouble(a[2]);
        int fps = Integer.parseInt(a[3]), ct = Integer.parseInt(a[6]), spf = Integer.parseInt(a[7]), loss = Integer.parseInt(a[8]);
        Sender s = new Sender(a[0], Integer.parseInt(a[1]));
        s.connect();
        Random rnd = new Random(1);
        long start = System.nanoTime();
        List<Thread> all = new ArrayList<>();
        if (!a[4].equals("-")) {
            List<List<MirrorVideoFraming.Nal>> frames = new ArrayList<>();
            for (var n : MirrorVideoFraming.splitAnnexB(Files.readAllBytes(Path.of(a[4])))) {
                if (n.type() == 9) frames.add(new ArrayList<>());
                else frames.get(frames.size() - 1).add(n);
            }
            s.openVideo();
            all.add(new Thread(() -> {
                try {
                    for (int i = 0; i < seconds * fps; i++) {
                        List<MirrorVideoFraming.Nal> f = new ArrayList<>(frames.get(i % frames.size()));
                        byte[] sps = null, pps = null;
                        for (var n : f) { if (n.type() == 7) sps = n.data(); if (n.type() == 8) pps = n.data(); }
                        if (sps != null) s.format(sps, pps);
                        f.removeIf(n -> n.type() == 7 || n.type() == 8);
                        pace(start + i * 1_000_000_000L / fps);
                        s.frame(f);
                    }
                } catch (Exception e) { System.out.println("video: " + e); }
            }));
        }
        if (!a[5].equals("-")) {
            List<byte[]> p = packets(Files.readAllBytes(Path.of(a[5])));
            s.openAudio(ct, spf);
            all.add(new Thread(() -> {
                try {
                    for (int i = 0; i * (double) spf / 44100 < seconds; i++) {
                        pace(start + (long) (i * 1e9 * spf / 44100));
                        s.sound(p.get(i % p.size()), rnd.nextInt(100) < loss);
                    }
                } catch (Exception e) { System.out.println("sound: " + e); }
            }));
            s.set("text/parameters", "volume: -29.0\r\n".getBytes());
        }
        for (Thread t : all) t.start();
        while (all.stream().anyMatch(Thread::isAlive)) { Thread.sleep(1000); s.feedback(); }
        String end = a.length > 9 ? a[9] : "teardown";
        if (end.equals("teardown")) s.teardown();
        if (end.equals("freeze")) Thread.sleep(20_000);
        System.out.println("done, resent " + s.resent + " sound packets, end: " + end);
        System.exit(0);
    }

    private static void pace(long until) throws InterruptedException { long d = (until - System.nanoTime()) / 1_000_000; if (d > 0) Thread.sleep(d); }
}
