package tv.airglow;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import com.github.serezhka.airplay.protocol.mirror.H264SpsDimensions;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.Consumer;

/** Decodes the phone's screen with the TV's video chip, showing every frame as soon as it is ready. */
final class VideoPlayer {
    interface Listener { void size(int width, int height); void failed(String why); }

    private static final int MAX_WAITING = 600;
    private final HandlerThread thread = new HandlerThread("airglow-decoder", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
    private final Handler h;
    private final Listener listener;
    private final Consumer<String> log;
    /** Frames and formats in order. Only a session's first frame is complete, so nothing may be dropped. */
    private final ArrayDeque<Object> waiting = new ArrayDeque<>();
    private final ArrayDeque<Integer> free = new ArrayDeque<>();
    private Surface surface;
    private MediaCodec codec;
    private Format current;
    private long fed, shown, worstNs, totalNs;
    private final long[] fedAt = new long[256];

    private record Format(byte[] sps, byte[] pps) {
        boolean same(Format o) { return o != null && Arrays.equals(sps, o.sps) && Arrays.equals(pps, o.pps); }
    }

    VideoPlayer(Listener listener, Consumer<String> log) {
        this.listener = listener;
        this.log = log;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    void format(byte[] sps, byte[] pps) { h.post(() -> { waiting.add(new Format(sps, pps)); pump(); }); }

    void frame(byte[] data) {
        h.post(() -> {
            if (waiting.size() >= MAX_WAITING) { fail("too far behind"); return; }
            waiting.add(data);
            pump();
        });
    }

    void surface(Surface s) { h.post(() -> { surface = s; pump(); }); }

    /** Must have let go of the surface before this returns. */
    void surfaceGone() {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        h.post(() -> { reset(); surface = null; done.countDown(); });
        try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    void stop() { h.post(this::reset); }
    /** Runs {@code then} once the screen is free for another player. */
    void stop(Runnable then) { h.post(() -> { reset(); then.run(); }); }
    void quit() { h.post(() -> { reset(); thread.quit(); }); }

    private void reset() {
        if (shown > 0) log.accept(shown + " frames shown, decode avg " + totalNs / Math.max(1, shown - 60) / 1_000_000 + " ms, worst " + worstNs / 1_000_000 + " ms");
        waiting.clear();
        release();
        current = null;
        fed = shown = worstNs = totalNs = 0;
    }

    private void release() {
        free.clear();
        MediaCodec c = codec;
        codec = null;
        if (c == null) return;
        try { c.stop(); } catch (IllegalStateException ignored) { }
        c.release();
    }

    private void fail(String why) { reset(); listener.failed(why); }

    private void pump() {
        if (surface == null) return;
        try {
            while (!waiting.isEmpty()) {
                if (waiting.peek() instanceof Format f) {
                    waiting.remove();
                    if (!f.same(current)) { release(); current = f; open(f); }
                    continue;
                }
                if (codec == null) { waiting.remove(); continue; } // nothing can be decoded before the first format
                if (free.isEmpty()) return;
                byte[] d = (byte[]) waiting.remove();
                int i = free.remove();
                ByteBuffer b = codec.getInputBuffer(i);
                if (b.capacity() < d.length) { fail("frame too large"); return; }
                b.clear();
                b.put(d);
                fedAt[(int) (fed % fedAt.length)] = System.nanoTime();
                codec.queueInputBuffer(i, 0, d.length, fed++, 0);
            }
        } catch (Exception e) { fail("decoder: " + e); }
    }

    private void open(Format f) throws Exception {
        byte[] start = { 0, 0, 0, 1 };
        H264SpsDimensions.Dimensions size = H264SpsDimensions.parse(f.sps).orElse(new H264SpsDimensions.Dimensions(1920, 1080));
        MediaFormat m = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width(), size.height());
        m.setByteBuffer("csd-0", ByteBuffer.wrap(join(start, f.sps)));
        m.setByteBuffer("csd-1", ByteBuffer.wrap(join(start, f.pps)));
        m.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 << 20);
        m.setInteger(MediaFormat.KEY_PRIORITY, 0);
        MediaCodec c = MediaCodec.createByCodecName(new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)));
        boolean quick = c.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency);
        if (quick) m.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        c.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec mc, int i) {
                if (mc != codec) return;
                free.add(i);
                pump();
            }
            @Override public void onOutputBufferAvailable(MediaCodec mc, int i, MediaCodec.BufferInfo info) {
                if (mc != codec) return;
                mc.releaseOutputBuffer(i, true);
                long took = System.nanoTime() - fedAt[(int) (info.presentationTimeUs % fedAt.length)];
                if (++shown <= 60) return; // the first second is catching up
                totalNs += took;
                worstNs = Math.max(worstNs, took);
            }
            @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) { if (mc == codec) fail("decoder: " + e.getDiagnosticInfo()); }
            @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat o) {
                if (mc != codec) return;
                int w = o.getInteger(MediaFormat.KEY_WIDTH), ht = o.getInteger(MediaFormat.KEY_HEIGHT);
                if (o.containsKey("crop-right")) {
                    w = o.getInteger("crop-right") - o.getInteger("crop-left") + 1;
                    ht = o.getInteger("crop-bottom") - o.getInteger("crop-top") + 1;
                }
                listener.size(w, ht);
            }
        }, h);
        codec = c;
        c.configure(m, surface, null, 0);
        c.start();
        listener.size(size.width(), size.height());
        log.accept("picture " + size.width() + "x" + size.height() + " with " + c.getName() + (quick ? ", low latency" : ""));
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
