package tv.airglow;

/** Puts sound packets back in order. Sequence numbers are 16-bit and wrap about every 12 minutes. */
final class Jitter {
    private static final int SIZE = 1024;
    private final byte[][] ring = new byte[SIZE][];
    private int next = -1, newest;
    private long gapSince = -1;

    /** Returns how many packets just before this one have gone missing. */
    synchronized int put(int seq, byte[] data) {
        int lost = 0;
        if (next < 0) { next = seq; newest = seq; }
        else {
            int ahead = (short) (seq - next);
            if (ahead < 0) return 0; // too late
            if (ahead >= SIZE) { clear(); next = seq; newest = seq; }
            else if ((short) (seq - newest) > 0) { lost = (short) (seq - newest) - 1; newest = seq; }
            else if (ring[seq % SIZE] != null) return 0; // repeated
        }
        ring[seq % SIZE] = data;
        notifyAll();
        return lost;
    }

    /** The next packet, or null if it isn't here yet. After {@code patienceMs} a lost packet is skipped. */
    synchronized byte[] take(long now, long patienceMs) {
        if (size() == 0) return null;
        if (ring[next % SIZE] == null) {
            if (gapSince < 0) gapSince = now;
            if (now - gapSince < patienceMs) return null;
            while (ring[next % SIZE] == null) step();
        }
        byte[] d = ring[next % SIZE];
        ring[next % SIZE] = null;
        step();
        gapSince = -1;
        return d;
    }

    /** If playback is stuck on lost packets: the first one and how many in a row. Otherwise null. */
    synchronized int[] missing() {
        if (size() == 0 || ring[next % SIZE] != null) return null;
        int n = 0;
        while (ring[(next + n & 0xffff) % SIZE] == null) n++;
        return new int[] { next, n };
    }

    /** Packets from the next one due to the newest received. */
    synchronized int size() { return next < 0 ? 0 : (short) (newest - next) + 1; }

    synchronized void clear() {
        java.util.Arrays.fill(ring, null);
        next = -1;
        gapSince = -1;
    }

    private void step() { next = next + 1 & 0xffff; }
}
