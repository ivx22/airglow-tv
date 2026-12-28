package tv.airglow;

/** Apple Lossless, 16-bit mono or stereo: what iPhones use for music. Android TV has no decoder for it. */
final class Alac {
    private static final int HISTORY_MULT = 40, INITIAL_HISTORY = 10, K_LIMIT = 14;
    private final int frame;
    private final int[][] err, out;
    private byte[] in;
    private int pos, end;

    Alac(int samplesPerFrame) {
        frame = samplesPerFrame;
        err = new int[2][frame];
        out = new int[2][frame];
    }

    /** Decodes one packet to interleaved stereo and returns the number of samples per channel. */
    int decode(byte[] packet, int length, short[] pcm) {
        in = packet;
        pos = 0;
        end = length * 8;
        int channels = bits(3) + 1;
        if (channels > 2) throw new IllegalArgumentException("channels");
        bits(16);
        boolean sized = bits(1) == 1;
        if (bits(2) != 0) throw new IllegalArgumentException("not 16-bit");
        boolean raw = bits(1) == 1;
        int n = sized ? bits(16) << 16 | bits(16) : frame;
        if (n < 0 || n > frame || pcm.length < n * 2) throw new IllegalArgumentException("samples");
        int shift = 0, weight = 0;
        if (raw) {
            for (int i = 0; i < n; i++) for (int c = 0; c < channels; c++) out[c][i] = (short) bits(16);
        } else {
            int bps = 16 + channels - 1;
            shift = bits(8);
            weight = bits(8);
            int[] type = new int[2], quant = new int[2], rice = new int[2];
            int[][] coef = new int[2][];
            for (int c = 0; c < channels; c++) {
                type[c] = bits(4);
                quant[c] = bits(4);
                rice[c] = bits(3) * HISTORY_MULT / 4;
                coef[c] = new int[bits(5)];
                for (int i = coef[c].length - 1; i >= 0; i--) coef[c][i] = (short) bits(16);
            }
            for (int c = 0; c < channels; c++) {
                residual(err[c], n, bps, rice[c]);
                if (type[c] == 15) predict(err[c], err[c], n, bps, new int[31], 0);
                else if (type[c] != 0) throw new IllegalArgumentException("prediction");
                predict(err[c], out[c], n, bps, coef[c], quant[c]);
            }
        }
        for (int i = 0; i < n; i++) {
            int l = out[0][i], r = channels == 2 ? out[1][i] : l;
            if (channels == 2 && weight != 0) {
                int right = l - (r * weight >> shift);
                l = right + r;
                r = right;
            }
            pcm[2 * i] = (short) l;
            pcm[2 * i + 1] = (short) r;
        }
        return n;
    }

    private void residual(int[] e, int n, int bps, int mult) {
        int history = INITIAL_HISTORY, sign = 0;
        for (int i = 0; i < n; i++) {
            int x = scalar(Math.min(log2((history >> 9) + 3), K_LIMIT), bps) + sign;
            sign = 0;
            e[i] = x >>> 1 ^ -(x & 1);
            history = x > 0xffff ? 0xffff : history + x * mult - (history * mult >> 9);
            if (history < 128 && i + 1 < n) {
                int k = Math.min(7 - log2(history) + (history + 16 >> 6), K_LIMIT);
                int zeros = scalar(k, 16);
                for (int z = 0; z < zeros && i + 1 < n; z++) e[++i] = 0;
                if (zeros <= 0xffff) sign = 1;
                history = 0;
            }
        }
    }

    private int scalar(int k, int bps) {
        int x = 0;
        while (x < 9 && bits(1) == 1) x++;
        if (x > 8) return bits(bps);
        if (k > 1) {
            int extra = bits(k - 1) << 1 | peek();
            x = (x << k) - x;
            if (extra > 1) { x += extra - 1; pos++; }
        }
        return x;
    }

    private static void predict(int[] e, int[] o, int n, int bps, int[] coef, int quant) {
        int order = coef.length, drop = 32 - bps, i = 1;
        if (n == 0) return;
        o[0] = e[0];
        if (order == 0) { System.arraycopy(e, 1, o, 1, n - 1); return; }
        for (; i < n && (order == 31 || i <= order); i++) o[i] = o[i - 1] + e[i] << drop >> drop;
        for (; i < n; i++) {
            int base = o[i - order - 1], error = e[i], es = Integer.signum(error), sum = 0;
            for (int j = 0; j < order; j++) sum += (o[i - order + j] - base) * coef[j];
            if (quant > 0) sum = sum + (1 << quant - 1) >> quant;
            o[i] = sum + base + error << drop >> drop;
            for (int j = 0; j < order && error * es > 0; j++) {
                int d = base - o[i - order + j], s = Integer.signum(d) * es;
                coef[j] -= s;
                error -= (d * s >> quant) * (j + 1);
            }
        }
    }

    private static int log2(int v) { return v <= 0 ? 0 : 31 - Integer.numberOfLeadingZeros(v); }

    private int peek() { return pos < end ? in[pos >> 3] >> 7 - (pos & 7) & 1 : 0; }

    private int bits(int n) {
        if (pos + n > end) throw new IllegalArgumentException("truncated");
        int v = 0;
        while (n > 0) {
            int have = 8 - (pos & 7), use = Math.min(have, n);
            v = v << use | (in[pos >> 3] & 0xff) >> have - use & (1 << use) - 1;
            pos += use;
            n -= use;
        }
        return v;
    }
}
