package tv.airglow;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Full-screen picture, or the song's name when only sound is playing. Leaving it ends the session. */
public final class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private ReceiverService service;
    private FrameLayout root;
    private SurfaceView picture;
    private LinearLayout music;
    private ImageView art;
    private TextView title, artist;
    private byte[] shownArt;
    private boolean closing;
    private LinearLayout bar;
    private TextView time;
    private ProgressBar line;
    private MediaSession keys;
    private final Runnable hideBar = () -> bar.setVisibility(View.GONE);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        service = ReceiverService.live;
        if (service == null || !service.inSession()) { finish(); return; }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        picture = new SurfaceView(this);
        picture.getHolder().addCallback(this);
        root.addView(picture, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        music = new LinearLayout(this);
        music.setOrientation(LinearLayout.VERTICAL);
        music.setGravity(Gravity.CENTER);
        music.setBackgroundColor(Color.rgb(16, 24, 32));
        art = new ImageView(this);
        int size = (int) (260 * getResources().getDisplayMetrics().density);
        music.addView(art, new LinearLayout.LayoutParams(size, size));
        title = text(28, Color.rgb(234, 242, 248));
        artist = text(20, Color.rgb(150, 170, 184));
        root.addView(music, new FrameLayout.LayoutParams(-1, -1));
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> { if (r - l != or - ol || bt - t != ob - ot) root.post(() -> resize(service.width(), service.height())); });
        bar();
        setContentView(root);
        keys = new MediaSession(this, "airglow"); // so remotes that send media keys work too
        keys.setCallback(new MediaSession.Callback() {
            @Override public boolean onMediaButtonEvent(Intent i) {
                KeyEvent e = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
                return e != null && (e.getAction() != KeyEvent.ACTION_DOWN || key(e.getKeyCode()));
            }
        });
        service.attach(this);
        refresh();
    }

    private void bar() {
        float d = getResources().getDisplayMetrics().density;
        bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding((int) (48 * d), (int) (14 * d), (int) (48 * d), (int) (22 * d));
        bar.setBackgroundColor(Color.argb(190, 16, 24, 32));
        time = new TextView(this);
        time.setTextSize(18);
        time.setTextColor(Color.rgb(234, 242, 248));
        bar.addView(time);
        line = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        line.setMax(1000);
        line.setProgressTintList(ColorStateList.valueOf(Color.rgb(76, 194, 255)));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, (int) (6 * d), 1);
        p.leftMargin = (int) (24 * d);
        bar.addView(line, p);
        bar.setVisibility(View.GONE);
        root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
    }

    /** While a video plays from its address, the TV's remote controls it as well as the phone. */
    private boolean key(int code) {
        if (service == null || !service.casting()) return false;
        Cast.State s = service.castState();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: service.castPlaying(!s.playing()); break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: service.castPlaying(true); break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: service.castPlaying(false); break;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_MEDIA_REWIND: service.castSeek(Math.max(0, s.position() - 10)); break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: service.castSeek(s.position() + 10); break;
            default: return false;
        }
        bar.setVisibility(View.VISIBLE);
        root.removeCallbacks(hideBar);
        root.postDelayed(hideBar, 3000);
        root.postDelayed(this::progress, 50);
        return true;
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) { return key(code) || super.onKeyDown(code, e); }

    void progress() {
        if (keys == null || !service.casting()) return;
        Cast.State s = service.castState();
        keys.setPlaybackState(new PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND)
                .setState(s.playing() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, (long) (s.position() * 1000), 1).build());
        keys.setActive(true);
        time.setText((s.playing() ? "" : "Paused  ") + clock(s.position()) + (s.duration() > 0 ? " / " + clock(s.duration()) : ""));
        line.setProgress(s.duration() > 0 ? (int) (1000 * s.position() / s.duration()) : 0);
    }

    private static String clock(double seconds) {
        int s = (int) seconds;
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(48, 20, 48, 0);
        t.setMaxLines(2);
        music.addView(t);
        return t;
    }

    /** The session is over; leaving now must not end the next one. */
    void close() { closing = true; finish(); }

    void refresh() {
        if (!service.casting()) { bar.setVisibility(View.GONE); keys.setActive(false); }
        music.setVisibility(service.picture() ? View.GONE : View.VISIBLE);
        title.setText(service.title().isEmpty() ? "Playing from iPhone" : service.title());
        artist.setText(service.artist());
        byte[] a = service.art();
        if (a == shownArt) return;
        shownArt = a;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(a, 0, a.length, o);
        o.inSampleSize = Math.max(1, Math.max(o.outWidth, o.outHeight) / 800);
        o.inJustDecodeBounds = false;
        Bitmap m = a.length == 0 ? null : BitmapFactory.decodeByteArray(a, 0, a.length, o);
        art.setImageBitmap(m);
        art.setVisibility(m == null ? View.GONE : View.VISIBLE);
    }

    /** Fits the phone's picture inside the TV without stretching it. */
    void resize(int w, int h) {
        int tw = root.getWidth(), th = root.getHeight();
        if (tw == 0 || w <= 0 || h <= 0) return;
        float s = Math.min((float) tw / w, (float) th / h);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(Math.round(w * s), Math.round(h * s), Gravity.CENTER);
        FrameLayout.LayoutParams old = (FrameLayout.LayoutParams) picture.getLayoutParams();
        if (old.width != p.width || old.height != p.height) picture.setLayoutParams(p);
    }

    @Override public void surfaceCreated(SurfaceHolder s) { service.surface(s.getSurface()); }
    @Override public void surfaceChanged(SurfaceHolder s, int f, int w, int h) { }
    @Override public void surfaceDestroyed(SurfaceHolder s) { service.surfaceGone(); }

    @Override protected void onStop() {
        super.onStop();
        if (service != null && !closing && service.inSession()) service.hangUp();
        finish();
    }

    @Override protected void onDestroy() {
        if (service != null) service.detach(this);
        if (keys != null) keys.release();
        super.onDestroy();
    }
}
