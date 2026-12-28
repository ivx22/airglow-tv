package tv.airglow;

import com.dd.plist.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.function.UnaryOperator;

/** Pretends to be a video app that hands over an address, for tests and for trying a real TV from a computer. */
final class Caster implements Closeable {
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private final Socket asks, line;
    private final InputStream asksIn, lineIn;
    /** Opens addresses only the "phone" can. */
    private final UnaryOperator<String> files;
    final BlockingQueue<String> told = new LinkedBlockingQueue<>();

    Caster(String host, int port, UnaryOperator<String> files) throws IOException {
        asks = new Socket(host, port);
        line = new Socket(host, port);
        asksIn = new BufferedInputStream(asks.getInputStream());
        lineIn = new BufferedInputStream(line.getInputStream());
        this.files = files;
    }

    private static String[] read(InputStream in) throws IOException {
        String first = null;
        int len = 0;
        while (true) {
            StringBuilder b = new StringBuilder();
            for (int c; (c = in.read()) != '\n'; ) { if (c < 0) throw new EOFException(); if (c != '\r') b.append((char) c); }
            String l = b.toString();
            if (l.isEmpty()) break;
            if (first == null) first = l;
            if (l.toLowerCase().startsWith("content-length:")) len = Integer.parseInt(l.substring(15).trim());
        }
        byte[] d = new byte[len];
        new DataInputStream(in).readFully(d);
        return new String[] { first, new String(d, StandardCharsets.UTF_8) };
    }

    private static void write(Socket s, String head, byte[] body) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write((head + "Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        o.write(body);
        s.getOutputStream().write(o.toByteArray());
    }

    synchronized String ask(String method, String path, NSDictionary d) throws IOException {
        write(asks, method + " " + path + " HTTP/1.1\r\nX-Apple-Session-ID: " + ID + "\r\nContent-Type: application/x-apple-binary-plist\r\n",
                d == null ? new byte[0] : BinaryPropertyListWriter.writeToArray(d));
        String[] r = read(asksIn);
        if (!r[0].contains(" 200 ")) throw new IOException(r[0]);
        return r[1];
    }

    void openLine() throws IOException {
        write(line, "POST /reverse HTTP/1.1\r\nUpgrade: PTTH/1.0\r\nConnection: Upgrade\r\nX-Apple-Purpose: event\r\nX-Apple-Session-ID: " + ID + "\r\n", new byte[0]);
        if (!read(lineIn)[0].contains(" 101 ")) throw new IOException("no line");
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    NSDictionary e = (NSDictionary) PropertyListParser.parse(read(lineIn)[1].getBytes(StandardCharsets.UTF_8));
                    line.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes());
                    if (e.get("request") instanceof NSDictionary q) {
                        String u = q.get("FCUP_Response_URL").toString(), body = files.apply(u);
                        NSDictionary a = new NSDictionary(), p = new NSDictionary();
                        p.put("FCUP_Response_URL", u);
                        p.put("FCUP_Response_StatusCode", body == null ? 404 : 200);
                        if (body != null) p.put("FCUP_Response_Data", new NSData(body.getBytes(StandardCharsets.UTF_8)));
                        a.put("type", "unhandledURLResponse");
                        a.put("params", p);
                        ask("POST", "/action", a);
                    } else told.add(String.valueOf(e.containsKey("state") ? e.get("state") : e.get("type")));
                }
            } catch (Exception end) { told.add("closed"); }
        });
        t.setDaemon(true);
        t.start();
    }

    String next() throws InterruptedException { return told.poll(5, TimeUnit.SECONDS); }

    void play(String url, double start) throws IOException {
        NSDictionary d = new NSDictionary();
        d.put("Content-Location", url);
        if (start > 0) d.put("Start-Position-Seconds", start);
        d.put("clientProcName", "test");
        try { ask("POST", "/play", d); } finally { if (sinkVolume != null) sinkVolume.run(); }
    }
    Runnable sinkVolume;

    @Override public void close() throws IOException { asks.close(); line.close(); }

    /** Usage: host port url start [folder for mlhls:// playlists] then commands with waits, such as 5 scrub=30 4 rate=0 2 rate=1 3 stop */
    public static void main(String[] a) throws Exception {
        Path dir = a[4].equals("-") ? null : Path.of(a[4]);
        Caster c = new Caster(a[0], Integer.parseInt(a[1]), u -> {
            System.out.println("  asked the phone for " + u);
            try { return new String(Files.readAllBytes(dir.resolve(u.substring(u.lastIndexOf('/') + 1))), StandardCharsets.UTF_8); } catch (Exception e) { return null; }
        });
        c.openLine();
        c.sinkVolume = () -> { try { c.ask("POST", "/volume?volume=0.03", null); } catch (IOException ignored) { } };
        c.play(a[2], Double.parseDouble(a[3]));
        for (int i = 5; i < a.length; i++) {
            if (a[i].matches("[\\d.]+")) { Thread.sleep((long) (1000 * Double.parseDouble(a[i]))); report(c, a[i] + "s later"); }
            else if (a[i].equals("stop")) c.ask("POST", "/stop", null);
            else if (a[i].startsWith("scrub")) c.ask("POST", "/scrub?position=" + a[i].substring(6), null);
            else if (a[i].startsWith("rate")) c.ask("POST", "/rate?value=" + a[i].substring(5), null);
        }
        Thread.sleep(300);
        System.out.println("told: " + c.told);
        System.exit(0);
    }

    private static void report(Caster c, String when) throws Exception {
        NSDictionary d = (NSDictionary) PropertyListParser.parse(c.ask("GET", "/playback-info", null).getBytes(StandardCharsets.UTF_8));
        System.out.println(when + ": " + d.get("position").toJavaObject() + " / " + d.get("duration").toJavaObject() + " rate " + d.get("rate").toJavaObject() + " ready " + d.get("readyToPlay").toJavaObject());
    }
}
