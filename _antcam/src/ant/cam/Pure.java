package ant.cam;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// The parts of the server that decide things, kept free of Android types so they run on any JVM.
// Self-check:  java _antcam/src/ant/cam/Pure.java
final class Pure {
    private Pure() {}

    /** Request line and headers, without the blank line that ends them; null past 8 KB or if the client stops first. */
    static String readHead(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != -1; ) {
            b.append((char) c);
            int n = b.length();
            if (n > 8192) return null;
            if (n >= 4 && b.charAt(n - 1) == '\n' && b.charAt(n - 2) == '\r' && b.charAt(n - 3) == '\n' && b.charAt(n - 4) == '\r')
                return b.substring(0, n - 4);
        }
        return null;
    }

    /** Content-Length, or -1 if there isn't one. */
    static int contentLength(String head) {
        Matcher m = Pattern.compile("(?im)^content-length:[ \\t]*(\\d{1,9})[ \\t]*\\r?$").matcher(head);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    /** The request's Origin if it may read /video with fetch (the published /ants page or a local preview), else null. */
    static String allowedOrigin(String head) {
        Matcher m = Pattern.compile("(?im)^origin:[ \\t]*(\\S+)[ \\t]*\\r?$").matcher(head);
        if (!m.find()) return null;
        String o = m.group(1);
        return o.matches("https://aarohkandy\\.github\\.io|http://(localhost|127\\.0\\.0\\.1)(:\\d{1,5})?") ? o : null;
    }

    /** {"x":0.42,"y":0.7} to {x, y}; null unless both are there and inside [0, 1]. */
    static float[] parseFocus(String body) {
        Float x = num(body, "x"), y = num(body, "y");
        return x == null || y == null ? null : new float[]{x, y};
    }

    private static Float num(String body, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]*\\.?[0-9]+)").matcher(body);
        if (!m.find()) return null;
        float v = Float.parseFloat(m.group(1));
        return v <= 1 ? v : null; // the pattern has no sign, so v >= 0
    }

    /**
     * The focus box on the sensor as {left, top, width, height} in active-array pixels, for a point given as fractions
     * of an outW x outH stream. With no zoom the stream is the largest centred crop of the sensor at the stream's aspect
     * ratio, so the point maps into that crop, and the box (a tenth of the crop's width) is kept inside it.
     */
    static int[] focusRegion(float x, float y, int arrayW, int arrayH, int outW, int outH) {
        int cw = arrayW, ch = (int) ((long) arrayW * outH / outW);
        if (ch > arrayH) { ch = arrayH; cw = (int) ((long) arrayH * outW / outH); }
        int cl = (arrayW - cw) / 2, ct = (arrayH - ch) / 2, s = cw / 10;
        int l = clamp(cl + Math.round(x * cw) - s / 2, cl, cl + cw - s);
        int t = clamp(ct + Math.round(y * ch) - s / 2, ct, ct + ch - s);
        return new int[]{l, t, s, s};
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    public static void main(String[] args) throws IOException {
        check(Arrays.equals(parseFocus("{\"x\":0.716,\"y\":0.641}"), new float[]{0.716f, 0.641f}), "parses what the page sends");
        check(Arrays.equals(parseFocus("{\"x\":0,\"y\":1}"), new float[]{0, 1}), "edges are allowed");
        check(parseFocus("{\"x\":1.5,\"y\":0.5}") == null, "rejects x > 1");
        check(parseFocus("{\"x\":-0.5,\"y\":0.5}") == null, "rejects negatives");
        check(parseFocus("{\"x\":0.5}") == null, "needs y");
        check(parseFocus("nonsense") == null, "rejects junk");
        check(contentLength("POST /focus HTTP/1.1\r\ncontent-length: 21\r\nHost: a") == 21, "Content-Length mid-head");
        check(contentLength("POST /focus HTTP/1.1\r\nContent-Length: 21") == 21, "Content-Length on the last line");
        check(contentLength("POST /focus HTTP/1.1\r\nHost: a") == -1, "no Content-Length is -1");
        check("https://aarohkandy.github.io".equals(allowedOrigin("GET /video HTTP/1.1\r\nOrigin: https://aarohkandy.github.io\r\nHost: a")), "the site may read");
        check("http://localhost:4200".equals(allowedOrigin("GET /video HTTP/1.1\r\norigin: http://localhost:4200")), "a local preview may read");
        check(allowedOrigin("GET /video HTTP/1.1\r\nOrigin: https://aarohkandy.github.io.evil.com") == null, "lookalike hosts may not");
        check(allowedOrigin("GET /video HTTP/1.1\r\nOrigin: https://example.com") == null, "other sites may not");
        check(allowedOrigin("GET /video HTTP/1.1\r\nHost: a") == null, "no Origin, no CORS");
        check("GET /video HTTP/1.1\r\nHost: a".equals(readHead(in("GET /video HTTP/1.1\r\nHost: a\r\n\r\nrest"))), "reads to the blank line");
        check(readHead(in("GET / HTTP/1.1\r\nHost: a\r\n")) == null, "null if the client stops early");
        check(readHead(in("GET /" + new String(new char[9000]).replace('\0', 'a'))) == null, "null past 8 KB");
        // The A12's 48 MP sensor (4608 x 3456) streaming 1280 x 720: the 16:9 crop is rows 432 to 3024.
        check(Arrays.equals(focusRegion(.5f, .5f, 4608, 3456, 1280, 720), new int[]{2074, 1498, 460, 460}), "centre");
        check(Arrays.equals(focusRegion(0, 0, 4608, 3456, 1280, 720), new int[]{0, 432, 460, 460}), "top left stays in the crop");
        check(Arrays.equals(focusRegion(1, 1, 4608, 3456, 1280, 720), new int[]{4148, 2564, 460, 460}), "bottom right stays in the crop");
        System.out.println("Pure: all checks pass");
    }

    private static InputStream in(String s) { return new ByteArrayInputStream(s.getBytes(StandardCharsets.ISO_8859_1)); }

    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
}
