package tv.airglow;

import com.dd.plist.BinaryPropertyListParser;
import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSDictionary;
import com.dd.plist.NSNumber;
import com.dd.plist.NSObject;
import com.dd.plist.PropertyListParser;
import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.protocol.fairplay.FairPlayAudioDecryptor;
import com.github.serezhka.airplay.protocol.fairplay.FairPlayVideoDecryptor;
import com.github.serezhka.airplay.protocol.pairing.PairingIdentity;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** The AirPlay receiver. One phone shows at a time; the newest one wins. */
final class AirServer {
    static final int PORT = 7000;
    private static final int MAX_BODY = 8 << 20, MAX_FRAME = 8 << 20;
    /** A connected phone sends something every two seconds. Silence this long means it left the Wi-Fi. */
    static int silenceMs = 12_000;

    private final Profile profile;
    private final PairingIdentity identity;
    private final Sink sink;
    private final Consumer<String> log;
    private final int width, height, fps;
    private final Object lock = new Object();
    private ServerSocket server;
    private Phone active;
    private final Map<String, Cast> casts = new HashMap<>();
    private volatile Cast casting;
    private boolean showing;

    AirServer(Profile profile, PairingIdentity identity, int width, int height, int fps, Sink sink, Consumer<String> log) {
        this.profile = profile;
        this.identity = identity;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.sink = sink;
        this.log = log;
    }

    /** Returns the port in use. */
    int start() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        try { s.bind(new InetSocketAddress(PORT)); }
        catch (IOException taken) { s = new ServerSocket(0); }
        server = s;
        final ServerSocket listening = s;
        thread("airglow-accept", () -> {
            while (!listening.isClosed()) {
                try {
                    Socket c = listening.accept();
                    if (isLocal(c.getInetAddress())) new Phone(c).start();
                    else c.close();
                } catch (IOException e) {
                    if (!listening.isClosed()) rest(200);
                }
            }
        });
        return s.getLocalPort();
    }

    void stop() {
        close(server);
        disconnect();
    }

    /** Ends the current session, which also tells the phone. */
    void disconnect() {
        Phone p;
        Cast c = casting;
        if (c != null) {
            c.tell("stopped", null, null);
            endCast(c);
        }
        synchronized (lock) { p = active; }
        if (p != null) p.hangUp();
    }

    /** Call with the lock held after a session or a video starts or stops. */
    private void changed() {
        boolean now = active != null || casting != null;
        if (now == showing) return;
        showing = now;
        if (now) sink.sessionStarted();
        else { sink.sessionEnded(); log.accept("session ended"); }
    }

    // Videos handed over by address

    private void play(Cast c, String url, double start, boolean share, String item) {
        synchronized (lock) {
            if (casting != null && casting != c) endCast(casting);
            if (active != null) {
                if (!active.socket.getInetAddress().equals(c.phone)) active.hangUp();
                else if (active.videoServer != null) { active.stopVideo(); sink.videoEnded(); }
            }
            c.forget();
            c.url = url;
            c.item = item;
            c.start = start;
            c.startIsShare = share;
            c.finished = false;
            c.pausedAt = c.soughtAt = 0;
            c.plays++;
            casting = c;
            changed();
            c.tell("loading", null, null);
            sink.castPlay(c);
            log.accept("video handed over: " + url.split(":", 2)[0]);
        }
    }

    private void endCast(Cast c) {
        synchronized (lock) {
            c.forget();
            if (casting != c) return;
            casting = null;
            sink.castEnded();
            changed();
        }
    }

    /** From the player: the video ran to its end. The phone may have another one queued. */
    void castFinished() {
        Cast c = casting;
        if (c == null || c.finished) return;
        c.tellFinished();
        int n = c.plays;
        thread("airglow-finished", () -> { rest(nextVideoMs); if (c.plays == n) endCast(c); });
    }
    static int nextVideoMs = 10_000;

    /** From the player. */
    void castFailed() {
        Cast c = casting;
        if (c == null) return;
        c.tell("stopped", "error", null);
        thread("airglow-failed", () -> endCast(c));
    }

    /** From the player, whenever something changes and every couple of seconds. */
    void castTick() { Cast c = casting; if (c != null) c.remind(sink.castState()); }

    /** Home-network addresses only: the TV can also have public IPv6 ones. */
    static boolean isLocal(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) return true;
        if (a instanceof Inet4Address) return a.isSiteLocalAddress();
        return (a.getAddress()[0] & 0xfe) == 0xfc;
    }

    private static final class Request {
        String method, uri, version;
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        String type() { return headers.getOrDefault("content-type", ""); }
    }

    private static final class Reply {
        int status = 200;
        String type;
        byte[] body = new byte[0];
        /** Done once the phone has its answer. */
        Runnable then;
        final StringBuilder extra = new StringBuilder();
        Reply with(String type, byte[] body) { this.type = type; this.body = body; return this; }
        Reply header(String k, String v) { extra.append(k).append(": ").append(v).append("\r\n"); return this; }
    }

    private final class Phone extends Thread {
        private final Socket socket;
        private final FairPlaySession crypto = new FairPlaySession(identity);
        private byte[] aesKey;
        private volatile ServerSocket videoServer;
        private volatile Socket videoSocket;
        private AudioStream audio;
        private DatagramSocket timing;
        private volatile String played;

        Phone(Socket s) { super("airglow-phone"); socket = s; }

        @Override public void run() {
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(600_000);
                InputStream in = new BufferedInputStream(socket.getInputStream());
                Request r;
                while ((r = read(in)) != null) {
                    Reply a;
                    try { a = handle(r); }
                    catch (IOException e) { throw e; }
                    catch (Exception e) { log.accept(r.method + " " + r.uri + " failed: " + e); a = new Reply(); a.status = 500; }
                    write(r, a);
                    if (a.then != null) a.then.run();
                    if (a.status == 101) { // from here on we ask and the phone answers
                        socket.setSoTimeout(0);
                        Cast c = cast(r);
                        synchronized (lock) { c.attach(socket); }
                        while (read(in) != null) c.answered();
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.accept("connection ended: " + e);
            } finally {
                hangUp();
                lineClosed();
            }
        }

        private void lineClosed() {
            synchronized (lock) {
                for (Cast c : new java.util.ArrayList<>(casts.values())) {
                    if (!c.uses(socket) && (c.attached() || !c.id.equals(played))) continue;
                    casts.remove(c.id);
                    c.detach();
                    endCast(c);
                }
            }
        }

        void hangUp() {
            endSession();
            close(socket);
        }

        private void write(Request r, Reply a) throws IOException {
            StringBuilder h = new StringBuilder(r.version).append(a.status == 200 ? " 200 OK" : " " + a.status + (a.status == 101 ? " Switching Protocols" : " Error")).append("\r\n");
            if (r.headers.containsKey("cseq")) h.append("CSeq: ").append(r.headers.get("cseq")).append("\r\n");
            h.append("Server: AirTunes/").append(Profile.VERSION).append("\r\n").append(a.extra);
            if (a.type != null) h.append("Content-Type: ").append(a.type).append("\r\n");
            if (a.status != 101) h.append("Content-Length: ").append(a.body.length).append("\r\n");
            h.append("\r\n");
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(h.toString().getBytes(StandardCharsets.US_ASCII));
            o.write(a.body);
            socket.getOutputStream().write(o.toByteArray());
        }

        private Reply handle(Request r) throws Exception {
            Reply a = new Reply();
            String path = r.uri.split("\\?", 2)[0];
            if (profile.video && casting(r, path, a)) return a;
            if (!r.version.startsWith("RTSP/")) { log.accept("not supported: " + r.method + " " + path); a.status = 404; return a; }
            ByteArrayInputStream in = new ByteArrayInputStream(r.body);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            switch (r.method) {
                case "GET":
                    if (path.equals("/info")) return a.with("application/x-apple-binary-plist", profile.info(width, height, fps));
                    break;
                case "POST":
                    switch (path) {
                        case "/pair-setup": crypto.pairSetup(out); return a.with("application/octet-stream", out.toByteArray());
                        case "/pair-verify": crypto.pairVerify(in, out); return a.with("application/octet-stream", out.toByteArray());
                        case "/fp-setup": crypto.fairPlaySetup(in, out); return a.with("application/octet-stream", out.toByteArray());
                        case "/feedback": case "/audioMode": case "/command": return a;
                        default: break;
                    }
                    break;
                case "OPTIONS":
                    return a.header("Public", "ANNOUNCE, SETUP, RECORD, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET");
                case "SETUP": return setup((NSDictionary) BinaryPropertyListParser.parse(r.body), r.body, a);
                case "RECORD": return a.header("Audio-Latency", "11025").header("Audio-Jack-Status", "connected; type=analog");
                case "GET_PARAMETER": return a.with("text/parameters", "volume: 0.000000\r\n".getBytes(StandardCharsets.US_ASCII));
                case "SET_PARAMETER": parameter(r); return a;
                case "FLUSH": if (audio != null) audio.flush(); return a;
                case "TEARDOWN": teardown(r.body); return a;
                default: break;
            }
            log.accept("not supported: " + r.method + " " + path);
            a.status = 404;
            return a;
        }

        private Cast cast(Request r) {
            String id = r.headers.getOrDefault("x-apple-session-id", socket.getInetAddress().getHostAddress());
            synchronized (lock) {
                Cast c = casts.get(id);
                if (casts.size() > 16) casts.values().removeIf(x -> x != casting && !x.attached());
                if (c == null || !c.phone.equals(socket.getInetAddress())) casts.put(id, c = new Cast(id, socket.getInetAddress()));
                return c;
            }
        }

        /** Everything to do with playing a video by its address. False if the request is about something else. */
        private boolean casting(Request r, String path, Reply a) throws Exception {
            switch (path) {
                case "/server-info": a.with(Cast.XML, Profile.serverInfo()); return true;
                case "/fp-setup": case "/fp-setup2": return r.version.startsWith("HTTP/"); // some apps ask; an empty answer satisfies them
                case "/reverse":
                    a.status = 101;
                    a.header("Upgrade", r.headers.getOrDefault("upgrade", "PTTH/1.0")).header("Connection", "Upgrade");
                    return true;
                case "/play": {
                    NSDictionary p = r.type().startsWith("text/parameters") ? lines(r.body) : plist(r.body);
                    if (p.get("volume") != null) sink.volume((float) Math.max(0, Math.min(1, decimal(p, "volume", 1))));
                    boolean seconds = p.containsKey("Start-Position-Seconds");
                    double start = Math.max(0, seconds ? decimal(p, "Start-Position-Seconds", 0) : decimal(p, "Start-Position", 0));
                    handOver(r, p, start, !seconds && start < 1, a);
                    return true;
                }
                case "/action": {
                    NSDictionary p = plist(r.body), q = p.get("params") instanceof NSDictionary d ? d : null;
                    String type = String.valueOf(p.get("type"));
                    if (type.equals("unhandledURLResponse")) cast(r).fetched(q);
                    else if (type.equals("playlistRemove")) endCast(cast(r));
                    else if (type.equals("playlistInsert") && q != null && q.get("item") instanceof NSDictionary item) handOver(r, item, 0, false, a);
                    return true;
                }
                case "/rate": rate(cast(r), !query(r.uri, "value", "1").matches("0(\\.0*)?")); return true;
                case "/scrub": {
                    Cast c = cast(r);
                    if (r.method.equals("GET")) {
                        Cast.State s = casting == c ? sink.castState() : Cast.State.NONE;
                        a.with("text/parameters", ("duration: " + s.duration() + "\r\nposition: " + s.position() + "\r\n").getBytes(StandardCharsets.US_ASCII));
                    } else if (casting == c && !c.finished) {
                        double to = Double.parseDouble(query(r.uri, "position", "0"));
                        c.soughtAt = now();
                        sink.castSeek(Math.max(0, to));
                        // Dragging the timeline pauses first and doesn't always say "play" afterwards.
                        if (c.pausedAt != 0 && now() - c.pausedAt < 2500) { c.pausedAt = 0; sink.castPlaying(true); }
                    }
                    return true;
                }
                case "/volume": sink.volume((float) Math.max(0, Math.min(1, Double.parseDouble(query(r.uri, "volume", "1"))))); return true;
                case "/stop": case "/stop2": { Cast c = cast(r); a.then = () -> endCast(c); return true; }
                case "/playback-info": {
                    Cast c = cast(r);
                    a.with(Cast.XML, c.progress(casting == c ? sink.castState() : Cast.State.NONE));
                    return true;
                }
                case "/setProperty": return true;
                case "/getProperty": a.with(Cast.XML, Cast.xml(new NSDictionary())); return true;
                default: return false;
            }
        }

        private void handOver(Request r, NSDictionary p, double start, boolean share, Reply a) {
            String url = p.get("Content-Location") == null ? "" : p.get("Content-Location").toString().trim();
            if (!url.matches("(?i)(https?|mlhls)://.*")) {
                log.accept("video without a usable address: " + url.split(":", 2)[0] + ", " + java.util.Arrays.toString(p.allKeys()));
                a.status = 501;
                return;
            }
            Cast c = cast(r);
            played = c.id;
            a.then = () -> play(c, url, start, share, p.get("uuid") == null ? null : p.get("uuid").toString());
        }

        private void rate(Cast c, boolean on) {
            if (casting != c || c.finished) return;
            if (!on && c.soughtAt != 0 && now() - c.soughtAt < 500) return; // the tail of dragging the timeline
            c.pausedAt = on ? 0 : now();
            sink.castPlaying(on);
        }

        private Reply setup(NSDictionary p, byte[] body, Reply a) throws Exception {
            NSDictionary answer = new NSDictionary();
            if (p.containsKey("ekey")) {
                crypto.rtspSetup(new ByteArrayInputStream(body));
                aesKey = crypto.getFairPlayAesKey();
                begin();
                socket.setSoTimeout(silenceMs);
                startTiming(number(p, "timingPort", 0));
                answer.put("eventPort", server.getLocalPort());
                answer.put("timingPort", timing.getLocalPort());
            }
            if (p.containsKey("streams")) {
                if (aesKey == null) throw new IllegalStateException("streams before keys");
                NSObject[] asked = ((NSArray) p.get("streams")).getArray();
                NSArray given = new NSArray(asked.length);
                for (int i = 0; i < asked.length; i++) given.setValue(i, stream((NSDictionary) asked[i]));
                answer.put("streams", given);
            }
            return a.with("application/x-apple-binary-plist", BinaryPropertyListWriter.writeToArray(answer));
        }

        private NSDictionary stream(NSDictionary s) throws Exception {
            NSDictionary reply = new NSDictionary();
            int type = number(s, "type", 0);
            byte[] secret = crypto.pairing().getSharedSecret();
            reply.put("type", type);
            if (type == 110) {
                Cast c = casting;
                if (c != null) endCast(c); // the phone's whole screen replaces its video
                stopVideo();
                String id = Long.toUnsignedString(((NSNumber) s.get("streamConnectionID")).longValue());
                FairPlayVideoDecryptor cipher = new FairPlayVideoDecryptor(aesKey, secret, id);
                ServerSocket v = videoServer = new ServerSocket(0);
                v.setSoTimeout(15_000);
                thread("airglow-video", () -> video(v, cipher));
                reply.put("dataPort", v.getLocalPort());
                log.accept("mirroring started");
            } else if (type == 96) {
                stopAudio();
                long format = s.containsKey("audioFormat") ? ((NSNumber) s.get("audioFormat")).longValue() : 0;
                boolean is48k = (format & (0x100000L | 0x200000L | 0x800000L | 0x2000000L)) != 0;
                int codec = number(s, "ct", AudioStream.AAC_ELD);
                int spf = number(s, "spf", codec == AudioStream.ALAC ? 352 : codec == AudioStream.AAC_LC ? 1024 : 480);
                if (codec != AudioStream.ALAC && codec != AudioStream.AAC_LC && codec != AudioStream.AAC_ELD || spf < 1 || spf > 4096)
                    throw new IllegalArgumentException("sound format " + codec + "/" + spf);
                audio = new AudioStream(codec, is48k ? 48000 : 44100, spf, socket.getInetAddress(), number(s, "controlPort", 0),
                        new FairPlayAudioDecryptor(aesKey, crypto.rtsp().getEiv(), secret));
                reply.put("dataPort", audio.dataPort());
                reply.put("controlPort", audio.controlPort());
                sink.audioStarted(audio);
                log.accept("sound started: codec " + codec + ", " + audio.rate + " Hz, " + spf + " samples");
            } else throw new IllegalArgumentException("stream type " + type);
            return reply;
        }

        private void teardown(byte[] body) throws Exception {
            NSDictionary p = body.length == 0 ? new NSDictionary() : (NSDictionary) BinaryPropertyListParser.parse(body);
            if (!p.containsKey("streams")) { endSession(); return; }
            for (NSObject o : ((NSArray) p.get("streams")).getArray()) {
                int type = number((NSDictionary) o, "type", 0);
                if (type == 110) { stopVideo(); sink.videoEnded(); }
                if (type == 96) stopAudio();
            }
        }

        private void parameter(Request r) {
            if (r.type().startsWith("text/parameters")) {
                for (String line : new String(r.body, StandardCharsets.US_ASCII).split("\r?\n")) {
                    if (!line.startsWith("volume:")) continue;
                    double db = Double.parseDouble(line.substring(7).trim());
                    sink.volume(db <= -30 ? 0 : (float) Math.pow(10, Math.min(0, db) / 20));
                }
            } else if (r.type().startsWith("application/x-dmap-tagged")) {
                Map<String, String> m = new HashMap<>();
                dmap(r.body, 0, r.body.length, m);
                sink.nowPlaying(m.getOrDefault("minm", ""), m.getOrDefault("asar", ""));
            } else if (r.type().startsWith("image/")) {
                sink.artwork(r.type().equals("image/none") ? new byte[0] : r.body);
            }
        }

        private void video(ServerSocket v, FairPlayVideoDecryptor cipher) {
            try (ServerSocket listening = v; Socket s = accept(listening)) {
                videoSocket = s;
                s.setTcpNoDelay(true);
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
                byte[] head = new byte[128];
                while (videoServer == v) {
                    in.readFully(head);
                    int size = head[0] & 0xff | (head[1] & 0xff) << 8 | (head[2] & 0xff) << 16 | (head[3] & 0xff) << 24;
                    if (size < 0 || size > MAX_FRAME) throw new IOException("frame of " + size);
                    byte[] d = new byte[size];
                    in.readFully(d);
                    int type = head[4] & 0xff;
                    if (type == 0 && size > 0) {
                        cipher.decrypt(d);
                        if (!toAnnexB(d)) throw new IOException("undecodable frame");
                        sink.videoFrame(d);
                    } else if (type == 1) format(d);
                }
            } catch (Exception e) {
                if (videoServer != v) return; // we closed it
                log.accept("picture ended: " + e);
                // Without a fresh start the phone would keep sending to a frozen screen.
                if (!(e instanceof java.io.EOFException)) hangUp();
            }
        }

        private Socket accept(ServerSocket v) throws IOException {
            while (true) {
                Socket s = v.accept();
                if (s.getInetAddress().equals(socket.getInetAddress())) return s;
                s.close();
            }
        }

        private void format(byte[] d) {
            if (d.length < 11) return; // phones send empty ones too
            int sps = (d[6] & 0xff) << 8 | d[7] & 0xff;
            if (sps == 0 || 8 + sps + 3 > d.length) return;
            int pps = (d[9 + sps] & 0xff) << 8 | d[10 + sps] & 0xff;
            if (pps == 0 || 11 + sps + pps > d.length) return;
            sink.videoFormat(java.util.Arrays.copyOfRange(d, 8, 8 + sps), java.util.Arrays.copyOfRange(d, 11 + sps, 11 + sps + pps));
        }

        private void begin() {
            synchronized (lock) {
                if (active == this) return;
                if (active != null) active.hangUp();
                if (casting != null && !casting.phone.equals(socket.getInetAddress())) endCast(casting);
                active = this;
                changed();
            }
        }

        private void endSession() {
            synchronized (lock) {
                stopVideo();
                stopAudio();
                close(timing);
                if (active != this) return;
                active = null;
                changed();
            }
        }

        private void stopVideo() {
            ServerSocket v = videoServer;
            videoServer = null;
            close(v);
            close(videoSocket);
        }

        private void stopAudio() {
            if (audio == null) return;
            audio.close();
            audio = null;
            sink.audioEnded();
        }

        /** Phones expect the TV to ask for the time every few seconds, as Apple's own receivers do. */
        private void startTiming(int phonePort) throws IOException {
            close(timing);
            DatagramSocket t = timing = new DatagramSocket();
            if (phonePort <= 0) return;
            thread("airglow-timing", () -> {
                byte[] q = new byte[32], reply = new byte[128];
                q[0] = (byte) 0x80;
                q[1] = (byte) 0xd2;
                q[3] = 7;
                while (!t.isClosed()) {
                    try {
                        long ms = System.currentTimeMillis(), ntp = ms / 1000 + 2_208_988_800L << 32 | (ms % 1000 << 32) / 1000;
                        for (int i = 0; i < 8; i++) q[24 + i] = (byte) (ntp >>> 56 - 8 * i);
                        t.send(new DatagramPacket(q, q.length, socket.getInetAddress(), phonePort));
                        t.setSoTimeout(1000);
                        t.receive(new DatagramPacket(reply, reply.length));
                    } catch (IOException ignored) { }
                    rest(3000);
                }
            });
        }
    }

    /** Swaps length prefixes for start codes in place. False means the frame is damaged. */
    static boolean toAnnexB(byte[] d) {
        int i = 0;
        while (i + 4 <= d.length) {
            int n = (d[i] & 0xff) << 24 | (d[i + 1] & 0xff) << 16 | (d[i + 2] & 0xff) << 8 | d[i + 3] & 0xff;
            if (n <= 0 || n > d.length - i - 4) return false;
            d[i] = d[i + 1] = d[i + 2] = 0;
            d[i + 3] = 1;
            i += 4 + n;
        }
        return i == d.length;
    }

    /** Song details: four-letter names, a length, then the value; "mlit" wraps the rest. */
    static void dmap(byte[] b, int at, int end, Map<String, String> out) {
        while (at + 8 <= end) {
            String tag = new String(b, at, 4, StandardCharsets.US_ASCII);
            int n = (b[at + 4] & 0xff) << 24 | (b[at + 5] & 0xff) << 16 | (b[at + 6] & 0xff) << 8 | b[at + 7] & 0xff;
            at += 8;
            if (n < 0 || n > end - at) return;
            if (tag.equals("mlit")) dmap(b, at, at + n, out);
            else if (tag.equals("minm") || tag.equals("asar")) out.put(tag, new String(b, at, n, StandardCharsets.UTF_8));
            at += n;
        }
    }

    private static int number(NSDictionary d, String key, int otherwise) {
        return d.get(key) instanceof NSNumber n ? n.intValue() : otherwise;
    }

    private static long now() { return System.nanoTime() / 1_000_000; }

    private static double decimal(NSDictionary d, String key, double otherwise) {
        return d.get(key) instanceof NSNumber n ? n.doubleValue() : otherwise;
    }

    private static NSDictionary plist(byte[] b) throws Exception { return (NSDictionary) PropertyListParser.parse(b); }

    /** The older way of saying the same: one "Name: value" per line. */
    private static NSDictionary lines(byte[] b) {
        NSDictionary d = new NSDictionary();
        for (String l : new String(b, StandardCharsets.UTF_8).split("\r?\n")) {
            int c = l.indexOf(':');
            if (c < 1) continue;
            String k = l.substring(0, c).trim(), v = l.substring(c + 1).trim();
            if (v.matches("\\d+(\\.\\d+)?")) d.put(k, Double.parseDouble(v));
            else d.put(k, v);
        }
        return d;
    }

    private static String query(String uri, String key, String otherwise) {
        int q = uri.indexOf('?');
        if (q >= 0) for (String p : uri.substring(q + 1).split("&")) if (p.startsWith(key + "=")) return p.substring(key.length() + 1);
        return otherwise;
    }

    private static Request read(InputStream in) throws IOException {
        String line = line(in);
        if (line == null) return null;
        String[] p = line.split(" ", 3);
        if (p.length < 2) throw new IOException("bad request");
        Request r = new Request();
        r.method = p[0];
        r.uri = p[1];
        r.version = p.length > 2 ? p[2] : "";
        for (int n = 0; ; n++) {
            line = line(in);
            if (line == null || n > 64) throw new IOException("bad headers");
            if (line.isEmpty()) break;
            int c = line.indexOf(':');
            if (c > 0) r.headers.put(line.substring(0, c).toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
        }
        int len;
        try { len = Integer.parseInt(r.headers.getOrDefault("content-length", "0")); }
        catch (NumberFormatException e) { throw new IOException("bad length"); }
        if (len < 0 || len > MAX_BODY) throw new IOException("body of " + len);
        r.body = new byte[len];
        new DataInputStream(in).readFully(r.body);
        return r;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') return b.toString();
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("line too long");
        }
        if (b.length() > 0) throw new IOException("cut off");
        return null;
    }

    private static void thread(String name, Runnable r) { new Thread(r, name).start(); }
    private static void rest(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }
    private static void close(java.io.Closeable c) { try { if (c != null) c.close(); } catch (IOException ignored) { } }
}
