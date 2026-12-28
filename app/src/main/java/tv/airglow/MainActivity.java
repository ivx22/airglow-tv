package tv.airglow;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Says whether the TV is ready and what to press on the iPhone. */
public final class MainActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::update;
    private TextView name, how, why;
    private Button allow, video;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ReceiverService.start(this);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setBackgroundColor(Color.rgb(16, 24, 32));
        ImageView i = new ImageView(this);
        i.setImageResource(R.drawable.icon);
        int s = (int) (96 * getResources().getDisplayMetrics().density);
        l.addView(i, s, s);
        name = text(l, 34, Color.rgb(234, 242, 248));
        how = text(l, 20, Color.rgb(150, 170, 184));
        allow = new Button(this);
        allow.setText("Allow Airglow to open by itself");
        allow.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); }
            catch (android.content.ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); }
        });
        l.addView(allow, new LinearLayout.LayoutParams(-2, -2));
        Button rename = new Button(this);
        rename.setText("Change TV name");
        rename.setOnClickListener(v -> rename());
        l.addView(rename, new LinearLayout.LayoutParams(-2, -2));
        video = new Button(this);
        video.setOnClickListener(v -> { ReceiverService r = ReceiverService.live; if (r != null) { r.setVideo(!r.video()); update(); } });
        l.addView(video, new LinearLayout.LayoutParams(-2, -2));
        why = text(l, 16, Color.rgb(150, 170, 184));
        setContentView(l);
    }

    private TextView text(LinearLayout l, int sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(48, 24, 48, 12);
        l.addView(t);
        return t;
    }

    private void rename() {
        ReceiverService r = ReceiverService.live;
        if (r == null) return;
        EditText e = new EditText(this);
        e.setSingleLine();
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        e.setHint(r.tvName());
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Name shown on iPhones").setView(e)
                .setPositiveButton("Save", (x, w) -> save(r, e.getText().toString()))
                .setNeutralButton("Use default", (x, w) -> { r.rename(""); update(); })
                .setNegativeButton("Cancel", null).show();
        e.setOnEditorActionListener((v, id, k) -> {
            if (id != EditorInfo.IME_ACTION_DONE && k == null) return false;
            if (k == null || k.getAction() == KeyEvent.ACTION_DOWN) { d.dismiss(); save(r, e.getText().toString()); }
            return true;
        });
    }

    private void save(ReceiverService r, String name) {
        String wrong = name.isBlank() ? null : r.rename(name);
        if (wrong != null) Toast.makeText(this, wrong, Toast.LENGTH_LONG).show();
        update();
    }

    private void update() {
        ReceiverService s = ReceiverService.live;
        String problem = s == null ? "Starting…" : s.problem();
        name.setText(s == null ? "Airglow" : s.tvName());
        how.setText(problem != null ? problem : "Ready. On your iPhone, open Control Centre, tap Screen Mirroring and choose this TV.\nIn a video app, tap the AirPlay button instead.\nYou can close this screen; it keeps working.");
        allow.setVisibility(Settings.canDrawOverlays(this) ? android.view.View.GONE : android.view.View.VISIBLE);
        boolean on = s == null || s.video();
        video.setText("Videos from apps: " + (on ? "On" : "Off"));
        why.setText(on ? "If a video app goes blank while you mirror your screen, turn this off." : "The AirPlay button in video apps sends only sound.");
        main.removeCallbacks(tick);
        main.postDelayed(tick, 1000);
    }

    @Override protected void onResume() { super.onResume(); update(); }
    @Override protected void onPause() { main.removeCallbacks(tick); super.onPause(); }
}
