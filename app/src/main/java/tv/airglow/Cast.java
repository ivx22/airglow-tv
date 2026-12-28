package tv.airglow;

import com.dd.plist.NSArray;
import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;
import com.dd.plist.NSNumber;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A video the TV plays by itself after a phone hands over its address, and the line back to that phone. */
final class Cast {
    /** What the player is doing, in seconds. Duration is 0 when unknown or live. */
    record State(double duration, double position, boolean playing, boolean ready) {
        static final State NONE = new State(0, 0, false, false);
    }

    static final String XML = "text/x-apple-plist+xml";
    private static final String AGENT = "AppleCoreMedia/1.0.0.11B554a (Apple TV; U; CPU OS 7_0_4 like Mac OS X; en_us)";
    static int answerMs = 10_000;

    final String id;
    final InetAddress phone;
    /** Set for each new video. */
    volatile String url, item;
    volatile double start;
    /** The start is a share of the length (0 to 1) rather than seconds. */
    volatile boolean startIsShare;
    volatile boolean finished;
    volatile int plays;
    volatile long soughtAt, pausedAt;
    private volatile Socket back;
    private final LinkedBlockingQueue<byte[]> events = new LinkedBlockingQueue<>();
    private final Semaphore answered = new Semaphore(0);
    private volatile boolean waiting;
    private int requests;
    private final Map<String, CompletableFuture<String>> asked = new ConcurrentHashMap<>();

    Cast(String id, InetAddress phone) { this.id = id; this.phone = phone; }

    /** The phone gives us one connection on which we are the one asking. One question at a time. */
    void attach(Socket s) {
        back = s;
        new Thread(() -> {
            try {
                while (back == s) {
                    byte[] body = events.poll(1, TimeUnit.SECONDS);
                    if (body == null) continue;
                    waiting = true;
                    answered.drainPermits();
                    byte[] head = ("POST /event HTTP/1.1\r\nContent-Type: " + XML + "\r\nContent-Length: " + body.length
                            + "\r\nX-Apple-Session-ID: " + id + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    byte[] all = java.util.Arrays.copyOf(head, head.length + body.length);
                    System.arraycopy(body, 0, all, head.length, body.length);
                    s.getOutputStream().write(all);
                    answered.tryAcquire(5, TimeUnit.SECONDS);
                    waiting = false;
                }
            } catch (IOException | InterruptedException e) {
                waiting = false;
                try { s.close(); } catch (IOException ignored) { }
            }
        }, "airglow-events").start();
    }

    void answered() { answered.release(); }
    boolean uses(Socket s) { return back == s; }
    boolean attached() { return back != null; }

    void detach() {
        back = null;
        events.clear();
        forget();
    }

    /** Nothing is waiting for playlists any more. */
    void forget() {
        for (CompletableFuture<String> f : asked.values()) f.completeExceptionally(new IOException("stopped"));
        asked.clear();
    }

    private void send(NSDictionary d) { if (back != null) events.add(d.toXMLPropertyList().getBytes(StandardCharsets.UTF_8)); }

    private NSDictionary event() {
        NSDictionary e = new NSDictionary();
        e.put("category", "video");
        e.put("sessionID", 1);
        return e;
    }

    /** Tells the phone so its play button and timeline match the TV. */
    void tell(String state, String reason, State s) {
        NSDictionary e = event(), p = new NSDictionary();
        e.put("state", state);
        if (reason != null) e.put("reason", reason);
        if (item != null) p.put("uuid", item);
        if (s != null && s.duration > 0 && state.equals("playing")) {
            describe(p, s);
            p.put("rate", 1.0);
        }
        if (p.count() > 0) e.put("params", p);
        send(e);
    }

    /** Repeats the current state, unless something more important is on its way. */
    void remind(State s) {
        if (finished || !s.ready || waiting || !events.isEmpty()) return;
        tell(s.playing ? "playing" : "paused", null, s);
    }

    /** The order phones expect when a video ends, so a queued one (after an advert, say) follows. */
    void tellFinished() {
        finished = true;
        tell("loading", null, null);
        typed("itemPlayedToEnd", 1, item);
        tell("stopped", "ended", null);
        typed("itemRemoved", id, item);
        typed("currentItemChanged", 1, null);
        tell("stopped", null, null);
    }

    private void typed(String type, Object session, String uuid) {
        NSDictionary e = event();
        e.put("sessionID", session);
        e.put("type", type);
        if (uuid != null) e.put("uuid", uuid);
        send(e);
    }

    /** The answer to "how far are you?", which phones ask every second. */
    byte[] progress(State s) {
        NSDictionary d = new NSDictionary();
        if (finished && s.duration > 0) s = new State(s.duration, s.duration, true, true);
        describe(d, s);
        d.put("rate", s.playing ? 1.0 : 0.0);
        return xml(d);
    }

    static byte[] xml(NSDictionary d) { return d.toXMLPropertyList().getBytes(StandardCharsets.UTF_8); }

    private static void describe(NSDictionary d, State s) {
        boolean end = s.duration > 0 && s.position + 0.25 >= s.duration, full = s.ready && s.playing && !end;
        d.put("duration", s.duration);
        d.put("position", s.duration > 0 ? Math.min(s.position, s.duration) : s.position);
        d.put("readyToPlay", s.ready);
        d.put("playbackBufferEmpty", !full);
        d.put("playbackBufferFull", full);
        d.put("playbackLikelyToKeepUp", s.ready);
        for (String k : new String[] { "loadedTimeRanges", "seekableTimeRanges" }) {
            NSDictionary r = new NSDictionary();
            r.put("start", 0.0);
            r.put("duration", s.duration);
            d.put(k, new NSArray(r));
        }
    }

    /** Some apps (YouTube) give an address only they can open. The phone fetches it for us. */
    String fetch(String address) throws IOException {
        String u = plain(address);
        if (back == null) throw new IOException("no line back to the phone");
        CompletableFuture<String> f = asked.computeIfAbsent(u, k -> {
            NSDictionary headers = new NSDictionary(), r = new NSDictionary(), e = new NSDictionary();
            headers.put("X-Playback-Session-Id", id);
            headers.put("User-Agent", AGENT);
            r.put("FCUP_Response_ClientInfo", 1);
            r.put("FCUP_Response_ClientRef", 40_030_004);
            r.put("FCUP_Response_Headers", headers);
            synchronized (this) { r.put("FCUP_Response_RequestID", ++requests); }
            r.put("FCUP_Response_URL", k);
            r.put("sessionID", 1);
            e.put("request", r);
            e.put("sessionID", 1);
            e.put("type", "unhandledURLRequest");
            send(e);
            return new CompletableFuture<>();
        });
        try { return f.get(answerMs, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { throw new InterruptedIOException(); }
        catch (ExecutionException e) { throw new IOException("the phone couldn't open " + u, e.getCause()); }
        catch (TimeoutException e) { throw new IOException("the phone didn't answer"); }
        finally { asked.remove(u, f); }
    }

    /** The phone's reply to {@link #fetch}. */
    void fetched(NSDictionary p) {
        if (p == null || p.get("FCUP_Response_URL") == null) return;
        CompletableFuture<String> f = asked.get(plain(p.get("FCUP_Response_URL").toString()));
        if (f == null) return;
        if (p.get("FCUP_Response_Data") instanceof NSData d) f.complete(expand(new String(d.bytes(), StandardCharsets.UTF_8)));
        else f.completeExceptionally(new IOException("status " + (p.get("FCUP_Response_StatusCode") instanceof NSNumber n ? n.intValue() : 0)));
    }

    private static String plain(String u) { return u.split("\\?", 2)[0]; }

    private static final String SHORT = "#YT-EXT-CONDENSED-URL:";
    private static final Pattern PART = Pattern.compile("([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))");

    /** YouTube shortens the addresses in its playlists; players need them whole. */
    static String expand(String playlist) {
        String base = null, prefix = null;
        String[] names = null, lines = playlist.split("\r?\n");
        for (String l : lines) {
            if (!l.startsWith(SHORT)) continue;
            Matcher m = PART.matcher(l.substring(SHORT.length()));
            while (m.find()) {
                String v = m.group(2) != null ? m.group(2) : m.group(3);
                switch (m.group(1)) {
                    case "BASE-URI": base = v; break;
                    case "PREFIX": prefix = v; break;
                    case "PARAMS": names = v.split(","); break;
                    default: break;
                }
            }
        }
        if (base == null || prefix == null || prefix.isEmpty() || names == null) return playlist;
        StringBuilder out = new StringBuilder(playlist.length() * 4);
        for (String l : lines) {
            String[] v = l.startsWith(prefix) ? l.substring(prefix.length()).split("/") : null;
            if (v != null && v.length == names.length) {
                out.append(base);
                for (int i = 0; i < v.length; i++) out.append('/').append(names[i]).append('/').append(v[i]);
            } else out.append(l);
            out.append('\n');
        }
        return out.toString();
    }
}
