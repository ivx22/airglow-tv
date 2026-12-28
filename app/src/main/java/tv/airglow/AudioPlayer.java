package tv.airglow;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;

/** Decodes and plays one sound stream on its own thread. */
final class AudioPlayer extends Thread {
    private final AudioStream in;
    private final Consumer<String> log;
    /** With a picture, sound stays close to it. Music alone can wait longer and survive worse Wi-Fi. */
    private final java.util.function.BooleanSupplier withPicture;
    private volatile float volume;
    private AudioTrack track;
    private MediaCodec codec;
    private int written, underruns, flushes, played, lateDrops;

    AudioPlayer(AudioStream in, float volume, java.util.function.BooleanSupplier withPicture, Consumer<String> log) {
        super("airglow-sound");
        this.in = in;
        this.volume = volume;
        this.withPicture = withPicture;
        this.log = log;
    }

    void volume(float v) { volume = v; }

    @Override public void run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        try {
            open();
            Alac alac = in.codec == AudioStream.ALAC ? new Alac(in.samplesPerFrame) : null;
            short[] pcm = new short[in.samplesPerFrame * 2];
            while (!in.closed()) {
                if (flushes != in.flushes()) { flushes = in.flushes(); restart(); track.flush(); }
                boolean picture = withPicture.getAsBoolean();
                byte[] d = in.take(100, picture ? 60 : 250);
                int limit = picture ? 250 : 2500;
                if (in.queuedMs() > limit) { in.trim(limit / 2); lateDrops++; }
                if (d == null) continue;
                try {
                    if (alac != null) write(pcm, alac.decode(d, d.length, pcm) * 2);
                    else decode(d);
                } catch (IllegalArgumentException damaged) { continue; }
                played++;
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            log.accept("sound failed: " + e);
        } finally {
            log.accept(played + " sound packets played, " + underruns + " gaps, " + lateDrops + " catch-ups");
            if (codec != null) codec.release();
            if (track != null) track.release();
        }
    }

    private void open() throws Exception {
        int min = AudioTrack.getMinBufferSize(in.rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(in.rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(Math.max(min, in.rate * 4 / 2)).build();
        if (in.codec == AudioStream.ALAC) return;
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, in.rate, 2);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(config()));
        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        codec.configure(f, null, null, 0);
        codec.start();
    }

    /** The decoder's description of the stream: low-delay AAC when mirroring, plain AAC otherwise. */
    private byte[] config() {
        int rate = in.rate == 48000 ? 3 : 4;
        if (in.codec == AudioStream.AAC_LC) return new byte[] { (byte) (2 << 3 | rate >> 1), (byte) (rate << 7 | 2 << 3) };
        int bits = 31 << 27 | 7 << 21 | rate << 17 | 2 << 13 | (in.samplesPerFrame == 480 ? 1 : 0) << 12;
        return new byte[] { (byte) (bits >> 24), (byte) (bits >> 16), (byte) (bits >> 8), (byte) bits };
    }

    private void decode(byte[] d) {
        int i = codec.dequeueInputBuffer(20_000);
        if (i >= 0) {
            ByteBuffer b = codec.getInputBuffer(i);
            b.clear();
            b.put(d);
            codec.queueInputBuffer(i, 0, d.length, 0, 0);
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int o;
        while ((o = codec.dequeueOutputBuffer(info, 2_000)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
            if (o < 0) continue;
            ByteBuffer b = codec.getOutputBuffer(o).order(ByteOrder.nativeOrder());
            b.position(info.offset).limit(info.offset + info.size);
            short[] s = new short[info.size / 2];
            b.asShortBuffer().get(s);
            codec.releaseOutputBuffer(o, false);
            write(s, s.length);
            return; // one packet in, one block out
        }
    }

    private void write(short[] pcm, int n) {
        int u = track.getUnderrunCount();
        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING && u > underruns) restart(); // ran dry: build up a little again
        underruns = Math.max(underruns, u);
        track.setVolume(volume);
        track.write(pcm, 0, n, AudioTrack.WRITE_BLOCKING);
        written += n / 2;
        if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING && written >= in.rate * (withPicture.getAsBoolean() ? 70 : 400) / 1000) track.play();
    }

    private void restart() {
        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.pause();
        written = 0;
    }
}
