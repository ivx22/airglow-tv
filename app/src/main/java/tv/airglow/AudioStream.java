package tv.airglow;

import com.github.serezhka.airplay.protocol.fairplay.FairPlayAudioDecryptor;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** Receives sound over UDP, asks the phone again for lost packets, and hands them out in order. */
final class AudioStream {
    static final int ALAC = 2, AAC_LC = 4, AAC_ELD = 8;
    final int codec, rate, samplesPerFrame;
    private final DatagramSocket data, control;
    private final InetAddress phone;
    private final int phoneControlPort;
    private final FairPlayAudioDecryptor cipher;
    private final Jitter jitter = new Jitter();
    private volatile int flushes;
    private int lastAsked = -1;
    private long askedAt;

    AudioStream(int codec, int rate, int samplesPerFrame, InetAddress phone, int phoneControlPort, FairPlayAudioDecryptor cipher)
            throws IOException {
        this.codec = codec;
        this.rate = rate;
        this.samplesPerFrame = samplesPerFrame;
        this.phone = phone;
        this.phoneControlPort = phoneControlPort;
        this.cipher = cipher;
        data = new DatagramSocket();
        control = new DatagramSocket();
        data.setReceiveBufferSize(256 * 1024);
        receive(data, "airglow-audio", false);
        receive(control, "airglow-audio-control", true);
    }

    int dataPort() { return data.getLocalPort(); }
    int controlPort() { return control.getLocalPort(); }
    /** Goes up whenever queued sound should be dropped (pause, skip). */
    int flushes() { return flushes; }
    int queuedMs() { return jitter.size() * samplesPerFrame * 1000 / rate; }

    void flush() { jitter.clear(); flushes++; }

    void close() { data.close(); control.close(); }
    boolean closed() { return data.isClosed(); }

    /** Waits up to {@code waitMs} for the next packet. */
    byte[] take(long waitMs, long patienceMs) throws InterruptedException {
        long now = now(), until = now + waitMs;
        synchronized (jitter) {
            while (true) {
                byte[] d = jitter.take(now, patienceMs);
                if (d != null || now >= until || closed()) return d;
                jitter.wait(Math.min(until - now, 5));
                now = now();
            }
        }
    }

    /** Throws away the oldest packets so that at most {@code ms} of sound is waiting. */
    void trim(int ms) { while (queuedMs() > ms) jitter.take(0, -1); }

    private static long now() { return System.nanoTime() / 1_000_000; }

    private void receive(DatagramSocket s, String name, boolean isControl) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            while (!s.isClosed()) {
                try {
                    p.setLength(buf.length);
                    s.receive(p);
                    if (!p.getAddress().equals(phone)) continue;
                    int type = buf[1] & 0x7f;
                    if (!isControl) packet(buf, 0, p.getLength());
                    else if (type == 0x56) packet(buf, 4, p.getLength()); // a packet we asked for again
                } catch (Exception e) {
                    if (s.isClosed()) return;
                }
            }
        }, name);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    private void packet(byte[] b, int at, int end) throws Exception {
        int len = end - at - 12;
        if (len <= 4) return; // silence markers carry no sound
        byte[] d = java.util.Arrays.copyOfRange(b, at + 12, end);
        cipher(d);
        int seq = (b[at + 2] & 0xff) << 8 | b[at + 3] & 0xff, gone = jitter.put(seq, d);
        int[] stuck = jitter.missing();
        if (gone > 0) askAgain(seq - gone & 0xffff, gone);
        else if (stuck != null) askAgain(stuck[0], stuck[1]);
    }

    private void cipher(byte[] d) throws Exception { synchronized (cipher) { cipher.decrypt(d, d.length); } }

    private synchronized void askAgain(int first, int count) throws IOException {
        long now = now();
        if (phoneControlPort <= 0 || count > 128 || first == lastAsked && now - askedAt < 40) return;
        lastAsked = first;
        askedAt = now;
        byte[] r = { (byte) 0x80, (byte) 0xd5, 0, 1, (byte) (first >> 8), (byte) first, (byte) (count >> 8), (byte) count };
        control.send(new DatagramPacket(r, r.length, phone, phoneControlPort));
    }
}
