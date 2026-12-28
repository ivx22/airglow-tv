package tv.airglow;

import com.dd.plist.BinaryPropertyListWriter;
import com.dd.plist.NSArray;
import com.dd.plist.NSData;
import com.dd.plist.NSDictionary;

import java.util.LinkedHashMap;
import java.util.Map;

/** What this TV says about itself to phones looking for a screen. */
final class Profile {
    static final String VERSION = "220.68", MODEL = "AppleTV3,2";
    private static final int FLAGS = 0x44;
    /** Bits: mirroring 7, sound 9, encryption 2 12 14, artwork 15, song names 17, ALAC/AAC/AAC-ELD 19-21, pairing 27, RAOP 30. */
    private static final long FEATURES = bits(2, 7, 9, 12, 14, 15, 17, 19, 20, 21, 27, 30);
    /** Playing videos by address: video 0, volume 3, HTTP live streaming 4, play queue 33. */
    private static final long VIDEO = bits(0, 3, 4, 33);

    final String name, mac;
    final byte[] publicKey;
    final boolean video;

    Profile(String name, String mac, byte[] publicKey, boolean video) {
        this.name = name;
        this.mac = mac;
        this.publicKey = publicKey;
        this.video = video;
    }

    private static long bits(int... b) {
        long m = 0;
        for (int x : b) m |= 1L << x;
        return m;
    }

    private String key() { return net.i2p.crypto.eddsa.Utils.bytesToHex(publicKey); }
    private long mask() { return video ? FEATURES | VIDEO : FEATURES; }
    private String features() { return String.format(java.util.Locale.ROOT, "0x%X,0x%X", (int) mask(), (int) (mask() >>> 32)); }

    /** Asked before a video is handed over. Apps expect this older, shorter description here. */
    static byte[] serverInfo() {
        NSDictionary d = new NSDictionary();
        d.put("features", bits(0, 1, 2, 4, 5, 6));
        d.put("protovers", 1.0);
        d.put("srcvers", 101.28);
        return Cast.xml(d);
    }

    String raopName() { return mac.replace(":", "") + "@" + name; }

    Map<String, String> airplayRecord() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("deviceid", mac);
        m.put("features", features());
        m.put("srcvers", VERSION);
        m.put("flags", "0x44");
        m.put("vv", "2");
        m.put("model", MODEL);
        m.put("rhd", "5.6.0.0");
        m.put("pw", "false");
        m.put("pk", key());
        return m;
    }

    Map<String, String> raopRecord() {
        String[] kv = { "ch", "2", "cn", "1,3", "da", "true", "et", "0,3,5", "ek", "1", "ft", features(), "am", MODEL, "md", "0,1,2",
                "sr", "44100", "ss", "16", "sv", "false", "sm", "false", "tp", "UDP", "txtvers", "1", "sf", "0x44", "vs", VERSION,
                "vn", "65537", "pk", key() };
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    byte[] info(int width, int height, int fps) throws java.io.IOException {
        NSArray formats = new NSArray(2), latencies = new NSArray(2);
        for (int i = 0; i < 2; i++) {
            NSDictionary f = new NSDictionary();
            f.put("type", 100 + i);
            f.put("audioInputFormats", 0x3FFFFFC);
            f.put("audioOutputFormats", 0x3FFFFFC);
            formats.setValue(i, f);
            NSDictionary l = new NSDictionary();
            l.put("type", 100 + i);
            l.put("audioType", "default");
            l.put("inputLatencyMicros", false);
            latencies.setValue(i, l);
        }
        NSDictionary d = new NSDictionary();
        d.put("features", 14);
        d.put("width", width);
        d.put("height", height);
        d.put("widthPixels", width);
        d.put("heightPixels", height);
        d.put("widthPhysical", false);
        d.put("heightPhysical", false);
        d.put("maxFPS", fps);
        d.put("refreshRate", 60);
        d.put("overscanned", false);
        d.put("rotation", false);
        d.put("uuid", uuid("display"));
        NSDictionary r = new NSDictionary();
        r.put("audioFormats", formats);
        r.put("audioLatencies", latencies);
        r.put("displays", new NSArray(d));
        r.put("features", mask());
        r.put("keepAliveSendStatsAsBody", 1);
        r.put("model", MODEL);
        r.put("name", name);
        r.put("deviceID", mac);
        r.put("macAddress", mac);
        r.put("pi", uuid("pi"));
        r.put("sourceVersion", VERSION);
        r.put("statusFlags", FLAGS);
        r.put("vv", 2);
        r.put("pk", new NSData(publicKey));
        return BinaryPropertyListWriter.writeToArray(r);
    }

    private String uuid(String what) {
        return java.util.UUID.nameUUIDFromBytes((mac + what).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }
}
