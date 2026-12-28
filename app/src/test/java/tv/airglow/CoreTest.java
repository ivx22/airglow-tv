package tv.airglow;

import static org.junit.Assert.*;

import com.github.serezhka.airplay.protocol.mirror.MirrorVideoFraming.Nal;
import com.github.serezhka.airplay.protocol.pairing.PairingIdentity;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;

public class CoreTest {
    private static byte[] file(String n) throws Exception { try (var i = CoreTest.class.getResourceAsStream("/" + n)) { return i.readAllBytes(); } }

    private static void exact(String name) throws Exception {
        short[] want = new short[4096 * 12 * 2], got = new short[4096 * 2];
        ByteBuffer.wrap(file("pcm.bin")).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(want);
        Alac a = new Alac(4096);
        int at = 0;
        for (byte[] p : Sender.packets(file(name))) {
            int n = a.decode(p, p.length, got);
            assertArrayEquals(name + " at " + at, Arrays.copyOfRange(want, at, at + n * 2), Arrays.copyOf(got, n * 2));
            at += n * 2;
        }
        assertEquals(want.length, at);
    }
    @Test public void losslessFromApple() throws Exception { exact("alac_apple.bin"); }
    @Test public void losslessFromFfmpeg() throws Exception { exact("alac_ffmpeg.bin"); }
    @Test public void damagedLosslessNeverHangsOrCrashes() throws Exception {
        List<byte[]> p = Sender.packets(file("alac_apple.bin"));
        Random r = new Random(2);
        for (int i = 0; i < 3000; i++) {
            byte[] d = p.get(i % p.size()).clone();
            for (int k = 0; k < 4; k++) d[r.nextInt(k == 0 ? 60 : d.length)] ^= (byte) (1 << r.nextInt(8));
            try { new Alac(4096).decode(d, d.length - r.nextInt(50), new short[8192]); } catch (IllegalArgumentException ok) { }
        }
    }

    @Test public void ordersSkipsAndWraps() {
        Jitter j = new Jitter();
        int out = 0;
        for (int i = 0; i < 200_000; i++) { // three trips round the 16-bit counter
            int seq = 65_000 + i & 0xffff;
            j.put(seq, new byte[] { (byte) seq });
            j.put(seq, new byte[] { 99 }); // repeats are ignored
            byte[] d = j.take(0, 50);
            assertEquals((byte) seq, d[0]);
            out++;
        }
        assertEquals(200_000, out);
        j.clear();
        j.put(65_534, new byte[] { 1 }); j.put(1, new byte[] { 4 }); j.put(65_535, new byte[] { 2 });
        assertEquals(1, j.take(0, 50)[0]); assertEquals(2, j.take(0, 50)[0]);
        assertArrayEquals(new int[] { 0, 1 }, j.missing());
        assertNull(j.take(10, 50)); assertNull(j.take(59, 50));
        assertEquals(4, j.take(60, 50)[0]);
        assertNull(j.take(61, 50)); assertNull(j.missing());
        j.put(0, new byte[] { 3 }); // too late now
        assertNull(j.take(62, 50));
    }

    @Test public void songNames() {
        byte[] b = { 'm', 'l', 'i', 't', 0, 0, 0, 20, 'm', 'i', 'n', 'm', 0, 0, 0, 2, 'H', 'i', 'a', 's', 'a', 'r', 0, 0, 0, 2, 'M', 'e' };
        Map<String, String> m = new HashMap<>();
        AirServer.dmap(b, 0, b.length, m);
        assertEquals(Map.of("minm", "Hi", "asar", "Me"), m);
        b[7] = 127;
        AirServer.dmap(b, 0, b.length, new HashMap<>());
    }

    @Test public void sameIdentityFromSameSeed() {
        assertArrayEquals(PairingIdentity.fromSeed(new byte[32]).publicKey(), PairingIdentity.fromSeed(new byte[32]).publicKey());
    }

    private static final class Fake implements Sink {
        final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        final BlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        volatile AudioStream audio;
        public void sessionStarted() { events.add("start"); }
        public void videoFormat(byte[] s, byte[] p) { events.add("format " + s.length + " " + p.length); }
        public void videoFrame(byte[] d) { frames.add(d); }
        public void videoEnded() { events.add("video ended"); }
        public void audioStarted(AudioStream s) { audio = s; events.add("audio"); }
        public void audioEnded() { events.add("audio ended"); }
        public void volume(float v) { events.add("volume " + Math.round(v * 100)); }
        public void nowPlaying(String t, String a) { events.add(t + "/" + a); }
        public void artwork(byte[] i) { events.add("art " + i.length); }
        volatile Cast.State state = Cast.State.NONE;
        volatile Cast cast;
        public void castPlay(Cast c) { cast = c; events.add("play " + c.url + " " + c.start + (c.startIsShare ? " share" : "")); }
        public void castPlaying(boolean on) { events.add(on ? "resume" : "pause"); }
        public void castSeek(double s) { events.add("seek " + s); }
        public Cast.State castState() { return state; }
        public void castEnded() { events.add("cast ended"); }
        public void sessionEnded() { events.add("end"); }
        void expect(String... all) throws Exception { for (String e : all) assertEquals(e, events.poll(5, TimeUnit.SECONDS)); }
    }

    private static AirServer server(Fake f) {
        PairingIdentity id = PairingIdentity.generate();
        return new AirServer(new Profile("Test", "02:00:00:00:00:01", id.publicKey(), true), id, 1920, 1080, 60, f, s -> { });
    }

    @Test(timeout = 40_000) public void wholeSession() throws Exception {
        Fake f = new Fake();
        AirServer s = server(f);
        int port = s.start();
        try (Sender p = new Sender("127.0.0.1", port)) {
            p.connect();
            p.openVideo();
            p.openAudio(2, 352);
            f.expect("start", "audio");
            p.format(new byte[] { 0x67, 1, 2, 3, 4 }, new byte[] { 0x68, 9 });
            f.expect("format 5 2");
            Random r = new Random(3);
            for (int i = 0; i < 60; i++) { // every size, so encryption carries over between frames correctly
                byte[] n = new byte[16 + r.nextInt(3000)];
                r.nextBytes(n);
                p.frame(List.of(new Nal(n), new Nal(new byte[] { 6, 7, 8 })));
                ByteArrayOutputStream want = new ByteArrayOutputStream();
                want.writeBytes(new byte[] { 0, 0, 0, 1 }); want.writeBytes(n); want.writeBytes(new byte[] { 0, 0, 0, 1, 6, 7, 8 });
                assertArrayEquals(want.toByteArray(), f.frames.poll(5, TimeUnit.SECONDS));
            }
            p.seq = 65_500; // cross the wrap, losing every 7th packet
            for (int i = 0; i < 300; i++) {
                byte[] d = new byte[100 + i];
                Arrays.fill(d, (byte) i);
                p.sound(d, i % 7 == 3);
                Thread.sleep(1);
            }
            for (int i = 0; i < 300; i++) {
                byte[] d = f.audio.take(1000, 1000);
                assertEquals(100 + i, d.length);
                for (byte b : d) assertEquals((byte) i, b);
            }
            assertTrue(p.resent >= 42);
            p.set("text/parameters", "volume: -20.0\r\n".getBytes());
            p.set("image/jpeg", new byte[5]);
            f.expect("volume 10", "art 5");
            p.teardown();
            f.expect("audio ended", "end");
        } finally { s.stop(); }
    }

    @Test(timeout = 40_000) public void videoByAddress() throws Exception {
        Fake f = new Fake();
        AirServer s = server(f);
        int port = s.start(), wait = AirServer.nextVideoMs;
        AirServer.nextVideoMs = 400;
        try (Caster p = new Caster("127.0.0.1", port, u -> "list of " + u)) {
            assertTrue(p.ask("GET", "/server-info", null).contains("101.28"));
            p.openLine();
            p.play("http://192.0.2.1/a.mp4", 12.5);
            f.expect("start", "play http://192.0.2.1/a.mp4 12.5");
            assertEquals("loading", p.next());
            assertTrue(p.ask("GET", "/playback-info", null).contains("<key>readyToPlay</key>"));
            f.state = new Cast.State(100, 20, true, true);
            assertTrue(p.ask("GET", "/playback-info", null).replaceAll("\\s", "").contains("<key>position</key><real>20.0</real>"));
            s.castTick();
            assertEquals("playing", p.next());
            p.ask("POST", "/rate?value=0.000000", null); f.expect("pause");
            p.ask("POST", "/scrub?position=42.5", null); f.expect("seek 42.5", "resume");
            p.ask("POST", "/rate?value=0.000000", null); // the tail of the drag: ignored
            Thread.sleep(550);
            p.ask("POST", "/rate?value=0.000000", null); f.expect("pause");
            p.ask("POST", "/rate?value=1.000000", null); f.expect("resume");
            p.ask("POST", "/volume?volume=0.250000", null); f.expect("volume 25");
            // The end, and another straight after, as when an advert finishes
            s.castFinished();
            for (String e : new String[] { "loading", "itemPlayedToEnd", "stopped", "itemRemoved", "currentItemChanged", "stopped" }) assertEquals(e, p.next());
            p.play("mlhls://localhost/x/master.m3u8", 0);
            f.expect("play mlhls://localhost/x/master.m3u8 0.0 share");
            assertEquals("list of mlhls://localhost/x/master.m3u8", f.cast.fetch("mlhls://localhost/x/master.m3u8?y=1"));
            assertNull(f.events.poll(600, TimeUnit.MILLISECONDS)); // the first one's end must not end this one
            s.castFinished();
            f.expect("cast ended", "end");
            assertThrows(java.io.IOException.class, () -> p.play("file:///data/secret", 0));
            assertThrows(java.io.IOException.class, () -> p.play("content://x/y", 0));
            p.play("https://192.0.2.1/b.mp4", 0);
            f.expect("start", "play https://192.0.2.1/b.mp4 0.0 share");
            p.ask("POST", "/stop", null);
            f.expect("cast ended", "end");
            p.play("https://192.0.2.1/c.mp4", 0);
            f.expect("start", "play https://192.0.2.1/c.mp4 0.0 share");
            p.close(); // the app was closed
            f.expect("cast ended", "end");
        } finally { AirServer.nextVideoMs = wait; s.stop(); }
    }

    @Test(timeout = 40_000) public void videoAndMirroringTakeTurns() throws Exception {
        Fake f = new Fake();
        AirServer s = server(f);
        int port = s.start();
        try (Sender m = new Sender("127.0.0.1", port); Caster p = new Caster("127.0.0.1", port, u -> null)) {
            m.connect(); m.openVideo(); m.openAudio(2, 352);
            f.expect("start", "audio");
            p.openLine();
            p.play("http://192.0.2.1/a.mp4", 0);
            f.expect("video ended", "play http://192.0.2.1/a.mp4 0.0 share"); // same phone: sound link stays
            assertThrows(java.io.IOException.class, () -> f.cast.fetch("mlhls://localhost/refused"));
            m.openVideo();
            f.expect("cast ended");
            m.teardown();
            f.expect("audio ended", "end");
        } finally { s.stop(); }
    }

    @Test public void shortenedPlaylists() {
        String head = "#EXTM3U\n#YT-EXT-CONDENSED-URL:BASE-URI=\"https://h/videoplayback/id/7\",PARAMS=\"sq,sig\",PREFIX=\"s/\"\n#EXTINF:5,\n";
        assertEquals(head + "https://h/videoplayback/id/7/sq/0/sig/ab\n#EXTINF:5,\nhttps://h/other.ts\n", Cast.expand(head + "s/0/ab\n#EXTINF:5,\nhttps://h/other.ts\n"));
        assertEquals("#EXTM3U\ns/0/ab\n", Cast.expand("#EXTM3U\ns/0/ab\n"));
    }

    @Test public void onlyOffersVideoWhenOn() {
        byte[] k = new byte[32];
        assertEquals("0x483AD284,0x0", new Profile("T", "02:00:00:00:00:01", k, false).airplayRecord().get("features"));
        assertEquals("0x483AD29D,0x2", new Profile("T", "02:00:00:00:00:01", k, true).airplayRecord().get("features"));
    }

    @Test(timeout = 40_000) public void newestPhoneWinsAndVanishedPhonesAreNoticed() throws Exception {
        Fake f = new Fake();
        AirServer s = server(f);
        int port = s.start(), normal = AirServer.silenceMs;
        try (Sender a = new Sender("127.0.0.1", port); Sender b = new Sender("127.0.0.1", port)) {
            a.connect(); a.openVideo();
            b.connect();
            f.expect("start", "end", "start");
            a.close();
            assertNull(f.events.poll(300, TimeUnit.MILLISECONDS)); // the old phone leaving must not end the new session
            b.close();
            f.expect("end");
            AirServer.silenceMs = 700;
            try (Sender c = new Sender("127.0.0.1", port)) { // Wi-Fi gone: connection open but silent
                c.connect();
                f.expect("start", "end");
            }
        } finally { AirServer.silenceMs = normal; s.stop(); }
    }
}
