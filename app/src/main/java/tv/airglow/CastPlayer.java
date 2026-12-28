package tv.airglow;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Plays a video from its address. Main thread only, except {@link #state}. */
final class CastPlayer {
    interface Listener { void size(int w, int h); void hasPicture(boolean yes); void changed(); void finished(); void failed(String why); }

    private final Context context;
    private final Listener listener;
    private final Consumer<String> log;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::tick, begin = this::begin;
    private ExoPlayer player;
    private Surface surface;
    private Cast cast;
    private boolean list, retried, placed, begun;
    private int ticks;
    private volatile Cast.State state = Cast.State.NONE;

    CastPlayer(Context c, Listener l, Consumer<String> log) { context = c; listener = l; this.log = log; }

    Cast.State state() { return state; }

    void play(Cast c, float volume) {
        stop();
        cast = c;
        retried = placed = begun = false;
        String path = String.valueOf(Uri.parse(c.url).getPath()).toLowerCase(Locale.ROOT);
        list = c.url.startsWith("mlhls:") || path.contains(".m3u8");
        // The TV has little memory to spare, so hold less than the usual 50 seconds.
        player = new ExoPlayer.Builder(context, new DefaultRenderersFactory(context), new ProgressiveMediaSource.Factory(this::source))
                .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 30_000, 1000, 2000).setTargetBufferBytes(24 << 20).build())
                .setWakeMode(C.WAKE_MODE_NONE).build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().setMaxVideoSize(1920, 1080).build());
        player.setVolume(volume);
        player.addListener(new Events(player));
        player.setPlayWhenReady(true);
        // Starting without a screen would leave the picture missing until the video's next complete frame.
        if (surface != null) begin();
        else main.postDelayed(begin, 3000);
        main.postDelayed(tick, 250);
    }

    private void begin() {
        main.removeCallbacks(begin);
        if (player == null || begun) return;
        begun = true;
        if (surface != null) player.setVideoSurface(surface);
        open();
    }

    private void open() {
        MediaItem i = MediaItem.fromUri(cast.url);
        player.setMediaSource(list ? new HlsMediaSource.Factory(this::source).createMediaSource(i)
                : new ProgressiveMediaSource.Factory(this::source).createMediaSource(i));
        if (cast.start > 0 && !cast.startIsShare) player.seekTo((long) (cast.start * 1000));
        player.prepare();
    }

    void stop() {
        main.removeCallbacks(tick);
        main.removeCallbacks(begin);
        state = Cast.State.NONE;
        cast = null;
        ExoPlayer p = player;
        player = null;
        if (p == null) return;
        var shown = p.getVideoDecoderCounters();
        if (shown != null) log.accept("video stopped: " + shown.renderedOutputBufferCount + " frames shown, " + shown.droppedBufferCount + " dropped");
        p.release();
    }

    void surface(Surface s) {
        surface = s;
        if (player == null) return;
        if (!begun && s != null) begin();
        else player.setVideoSurface(s);
    }
    void volume(float v) { if (player != null) player.setVolume(v); }
    void playing(boolean on) { if (player != null) { player.setPlayWhenReady(on); note(); } }
    void seek(double seconds) {
        if (player == null) return;
        long to = Math.max(0, (long) (seconds * 1000)), end = player.getDuration();
        player.seekTo(end == C.TIME_UNSET ? to : Math.min(to, Math.max(0, end - 500)));
        note();
    }

    private void tick() {
        note();
        if (++ticks % 8 == 0) listener.changed();
        main.postDelayed(tick, 250);
    }

    private void note() {
        ExoPlayer p = player;
        if (p == null) return;
        long d = p.isCurrentMediaItemLive() ? C.TIME_UNSET : p.getDuration();
        state = new Cast.State(d == C.TIME_UNSET ? 0 : d / 1000.0, p.getCurrentPosition() / 1000.0, p.getPlayWhenReady(), p.getPlaybackState() >= Player.STATE_READY);
    }

    private final class Events implements Player.Listener {
        private final ExoPlayer p;
        Events(ExoPlayer p) { this.p = p; }

        @Override public void onPlaybackStateChanged(int s) {
            if (p != player) return;
            note();
            if (s == Player.STATE_READY) {
                if (!placed) {
                    placed = true;
                    log.accept("video playing" + (list ? " from a playlist" : "") + ", " + (long) state.duration() + " s long");
                    if (cast.start > 0 && cast.startIsShare && state.duration() > 0) seek(cast.start * state.duration());
                }
                listener.changed();
            }
            if (s == Player.STATE_ENDED) listener.finished();
        }
        @Override public void onPlayWhenReadyChanged(boolean on, int why) { if (p == player) { note(); listener.changed(); } }
        @Override public void onVideoSizeChanged(VideoSize v) {
            if (p == player && v.width > 0) listener.size(Math.round(v.width * v.pixelWidthHeightRatio), v.height);
        }
        @Override public void onTracksChanged(Tracks t) { if (p == player && !t.isEmpty()) listener.hasPicture(t.isTypeSelected(C.TRACK_TYPE_VIDEO)); }
        @Override public void onPlayerError(PlaybackException e) {
            if (p != player) return;
            // An address doesn't always say whether it's a playlist or a plain video. Try the other way once.
            boolean misread = e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED || e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED;
            if (misread && !retried && !cast.url.startsWith("mlhls:")) { retried = true; list = !list; open(); return; }
            Throwable c = e;
            while (c.getCause() != null) c = c.getCause();
            listener.failed(e.getErrorCodeName() + ": " + c);
        }
    }

    private DataSource source() { return new Source(cast); }

    /** Web addresses go out directly; the phone's private ones go through the phone. Nothing else opens. */
    private static final class Source implements DataSource {
        private final Cast cast;
        private final DefaultHttpDataSource web = new DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
                .setUserAgent("AppleCoreMedia/1.0.0.11B554a (Apple TV; U; CPU OS 7_0_4 like Mac OS X; en_us)").createDataSource();
        private DataSource open;

        Source(Cast c) { cast = c; }
        @Override public void addTransferListener(TransferListener l) { web.addTransferListener(l); }
        @Override public long open(DataSpec s) throws IOException {
            String scheme = String.valueOf(s.uri.getScheme()).toLowerCase(Locale.ROOT);
            if (scheme.equals("mlhls")) open = new ByteArrayDataSource(cast.fetch(s.uri.toString()).getBytes(StandardCharsets.UTF_8));
            else if (scheme.equals("http") || scheme.equals("https")) open = web;
            else throw new IOException("won't open " + scheme);
            return open.open(s);
        }
        @Override public int read(byte[] b, int at, int n) throws IOException { return open.read(b, at, n); }
        @Override public Uri getUri() { return open == null ? null : open.getUri(); }
        @Override public Map<String, List<String>> getResponseHeaders() { return open == null ? Map.of() : open.getResponseHeaders(); }
        @Override public void close() throws IOException { DataSource o = open; open = null; if (o != null) o.close(); }
    }
}
