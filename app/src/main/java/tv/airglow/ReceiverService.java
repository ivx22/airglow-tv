package tv.airglow;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Surface;
import android.widget.Toast;

import com.github.serezhka.airplay.protocol.pairing.PairingIdentity;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Always running, so the TV is in the iPhone's Screen Mirroring list whatever is on screen. */
public final class ReceiverService extends Service implements Sink {
    static volatile ReceiverService live;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<NsdManager.RegistrationListener> adverts = new ArrayList<>();
    private AirServer server;
    private Profile profile;
    private int port, announced;
    private final Runnable retry = this::advertise;
    private volatile String problem = "Starting…";
    private String address;
    private ConnectivityManager.NetworkCallback networks;
    private AudioFocusRequest focus;
    VideoPlayer video;
    private AudioPlayer audio;
    private CastPlayer cast;
    private volatile boolean casting;
    private boolean castPicture, wasCast;
    private volatile float volume = 1;
    private volatile boolean picture;
    // For the player screen, main thread only.
    private PlayerActivity screen;
    private boolean session;
    private int width = 1920, height = 1080;
    private String title = "", artist = "";
    private byte[] art = new byte[0];

    static void start(Context c) { c.startForegroundService(new Intent(c, ReceiverService.class)); }

    @Override public void onCreate() {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("on", "Ready for phones", NotificationManager.IMPORTANCE_MIN));
        startForeground(1, new Notification.Builder(this, "on").setSmallIcon(R.drawable.icon).setContentTitle("Airglow is ready").build());
        video = new VideoPlayer(new VideoPlayer.Listener() {
            @Override public void size(int w, int h) { main.post(() -> { width = w; height = h; if (screen != null) screen.resize(w, h); }); }
            @Override public void failed(String why) { log(why); hangUp(); }
        }, ReceiverService::log);
        cast = new CastPlayer(this, new CastPlayer.Listener() {
            @Override public void size(int w, int h) { width = w; height = h; if (screen != null) screen.resize(w, h); }
            @Override public void hasPicture(boolean yes) { castPicture = yes; if (screen != null) screen.refresh(); }
            @Override public void changed() { server.castTick(); if (screen != null) screen.progress(); }
            @Override public void finished() { server.castFinished(); }
            @Override public void failed(String why) {
                log("video failed: " + why);
                Toast.makeText(ReceiverService.this, "This video can’t be played by address. It may be protected; try Screen Mirroring.", Toast.LENGTH_LONG).show();
                server.castFailed();
            }
        }, ReceiverService::log);
        if (!startServer()) return;
        live = this;
        watchNetwork();
    }

    /**
     * iPhones remember what a receiver can do by its identity, so with and without video hand-off are two identities.
     * Otherwise turning it off would leave apps like YouTube still trying.
     */
    private boolean startServer() {
        SharedPreferences p = getSharedPreferences("airglow", MODE_PRIVATE);
        boolean byAddress = p.getBoolean("video", true);
        byte[] seed = saved(p, byAddress ? "seed-video" : "seed", 32), mac = saved(p, byAddress ? "mac-video" : "mac", 6);
        mac[0] = (byte) (mac[0] & 0xfc | 2); // a made-up address, so the TV's real one isn't announced
        StringBuilder m = new StringBuilder();
        for (byte b : mac) m.append(m.length() == 0 ? "" : ":").append(String.format("%02X", b));
        PairingIdentity id = PairingIdentity.fromSeed(seed);
        // Android refuses two services with one name, and Google's remote service already uses the TV's own name.
        String own = deviceName(), name = p.getString("name", "");
        if (name.isEmpty()) name = tidy(own.replaceFirst("(?i) TV$", ""), 43) + " Airglow";
        profile = new Profile(name, m.toString(), id.publicKey(), byAddress);
        server = new AirServer(profile, id, 1920, 1080, 60, this, ReceiverService::log);
        try { port = server.start(); return true; }
        catch (java.io.IOException e) { problem = "Couldn’t start: " + e.getMessage(); log(problem); return false; }
    }

    boolean video() { return profile.video; }

    private String deviceName() {
        String s = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
        return s == null || s.isBlank() ? "TV" : s.trim();
    }

    /** Network names are limited in bytes, not letters. */
    static String tidy(String s, int bytes) {
        s = s.replaceAll("\\p{Cntrl}", "").trim();
        while (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > bytes) s = s.substring(0, s.offsetByCodePoints(s.length(), -1));
        return s.trim();
    }

    /** What iPhones show. Empty goes back to the usual name. Returns what's wrong with it, or null. */
    String rename(String to) {
        to = tidy(to, 50);
        if (to.equalsIgnoreCase(deviceName())) return "Google’s remote service already uses that exact name. Add something to it.";
        if (!to.equals(profile.name)) restart(getSharedPreferences("airglow", MODE_PRIVATE).edit().putString("name", to));
        return null;
    }

    void setVideo(boolean on) { restart(getSharedPreferences("airglow", MODE_PRIVATE).edit().putBoolean("video", on)); }

    private void restart(SharedPreferences.Editor change) {
        change.apply();
        withdraw();
        problem = "Changing…";
        AirServer old = server;
        new Thread(() -> {
            old.stop();
            main.post(() -> { if (startServer() && address != null) advertise(); });
        }).start();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) { return START_STICKY; }
    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        live = null;
        if (networks != null) getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networks);
        withdraw();
        AirServer s = server;
        new Thread(s::stop).start();
        cast.stop();
        video.quit();
    }

    static void log(String s) { Log.i("Airglow", s); }

    private static byte[] saved(SharedPreferences p, String key, int n) {
        String s = p.getString(key, null);
        if (s != null) return Base64.getDecoder().decode(s);
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        p.edit().putString(key, Base64.getEncoder().encodeToString(b)).commit();
        return b;
    }

    // Being found

    /** Announces the TV again whenever it joins a network or its address changes. */
    private void watchNetwork() {
        networks = new ConnectivityManager.NetworkCallback() {
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties l) {
                String a = null;
                for (var x : l.getLinkAddresses()) if (x.getAddress() instanceof java.net.Inet4Address) a = x.getAddress().getHostAddress();
                if (a == null || a.equals(address)) return;
                address = a;
                advertise();
            }
            @Override public void onLost(Network n) { address = null; withdraw(); problem = "Not connected to a network"; }
        };
        problem = "Not connected to a network";
        getSystemService(ConnectivityManager.class).registerNetworkCallback(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), networks, main);
    }

    private void advertise() {
        withdraw();
        announced = 0;
        problem = "Announcing this TV to your phones…";
        main.postDelayed(retry, 10_000); // Android doesn't always say when it refuses
        register(profile.name, "_airplay._tcp", profile.airplayRecord());
        register(profile.raopName(), "_raop._tcp", profile.raopRecord());
    }

    private void withdraw() {
        main.removeCallbacks(retry);
        NsdManager nsd = getSystemService(NsdManager.class);
        for (var l : adverts) try { nsd.unregisterService(l); } catch (IllegalArgumentException ignored) { }
        adverts.clear();
    }

    private void register(String name, String type, Map<String, String> record) {
        NsdServiceInfo i = new NsdServiceInfo();
        i.setServiceName(name);
        i.setServiceType(type);
        i.setPort(port);
        record.forEach(i::setAttribute);
        NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo s) { 
                main.post(() -> {
                    if (!adverts.contains(this)) return;
                    log("announced " + s.getServiceName() + " " + type);
                    if (++announced < 2) return;
                    problem = null;
                    main.removeCallbacks(retry);
                });
            }
            @Override public void onRegistrationFailed(NsdServiceInfo s, int e) { problem = "Couldn’t announce this TV (" + e + ")"; log(problem); }
            @Override public void onServiceUnregistered(NsdServiceInfo s) { }
            @Override public void onUnregistrationFailed(NsdServiceInfo s, int e) { }
        };
        adverts.add(l);
        getSystemService(NsdManager.class).registerService(i, NsdManager.PROTOCOL_DNS_SD, l);
    }

    String problem() { return problem; }
    String tvName() { return profile.name; }

    // From the phone

    @Override public void sessionStarted() {
        picture = false;
        volume = 1;
        main.post(() -> {
            session = true;
            title = artist = "";
            art = new byte[0];
            AudioManager am = getSystemService(AudioManager.class);
            if (focus == null) focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build();
            am.requestAudioFocus(focus);
        });
    }

    private void showPlayer() {
        main.post(() -> {
            if (!session) return;
            if (screen != null) { screen.refresh(); if (casting) screen.progress(); }
            else startActivity(new Intent(this, PlayerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        });
    }

    @Override public void videoFormat(byte[] sps, byte[] pps) {
        if (!picture) { picture = true; showPlayer(); }
        video.format(sps, pps);
    }
    @Override public void videoFrame(byte[] d) { video.frame(d); }
    @Override public void videoEnded() { picture = false; video.stop(); showPlayer(); }

    @Override public void audioStarted(AudioStream s) {
        audio = new AudioPlayer(s, volume, () -> picture, ReceiverService::log);
        audio.start();
        showPlayer();
    }
    @Override public void audioEnded() { audio = null; }
    @Override public void volume(float v) { volume = v; AudioPlayer a = audio; if (a != null) a.volume(v); main.post(() -> cast.volume(v)); }

    @Override public void castPlay(Cast c) {
        casting = true;
        video.stop(() -> main.post(() -> {
            if (!casting) return;
            castPicture = true;
            wasCast = true;
            cast.play(c, volume);
            showPlayer();
        }));
    }
    @Override public void castPlaying(boolean on) { main.post(() -> cast.playing(on)); }
    @Override public void castSeek(double s) { main.post(() -> cast.seek(s)); }
    @Override public Cast.State castState() { return cast.state(); }
    @Override public void castEnded() {
        casting = false;
        CountDownLatch done = new CountDownLatch(1);
        main.post(() -> { cast.stop(); if (screen != null) screen.refresh(); done.countDown(); });
        try { done.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    @Override public void nowPlaying(String t, String a) { main.post(() -> { title = t; artist = a; if (screen != null) screen.refresh(); }); }
    @Override public void artwork(byte[] i) { main.post(() -> { art = i; if (screen != null) screen.refresh(); }); }

    @Override public void sessionEnded() {
        picture = false;
        video.stop();
        main.post(() -> {
            session = false;
            if (focus != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);
            // A phone that reconnects or sends its next video straight away keeps the same screen.
            int wait = wasCast ? 1500 : 300;
            wasCast = false;
            main.postDelayed(() -> {
                if (session || screen == null) return;
                PlayerActivity old = screen;
                screen = null; // a new session gets a new screen, even while this one is still closing
                old.close();
            }, wait);
        });
    }

    // For the player screen

    void attach(PlayerActivity a) { screen = a; }
    void detach(PlayerActivity a) { if (screen == a) screen = null; }
    boolean inSession() { return session; }
    boolean picture() { return casting ? castPicture : picture; }
    boolean casting() { return casting; }
    void surface(Surface s) { video.surface(s); cast.surface(s); }
    void surfaceGone() { cast.surface(null); video.surfaceGone(); }
    int width() { return width; }
    int height() { return height; }
    String title() { return title; }
    String artist() { return artist; }
    byte[] art() { return art; }
    void hangUp() { AirServer s = server; new Thread(s::disconnect).start(); }
}
