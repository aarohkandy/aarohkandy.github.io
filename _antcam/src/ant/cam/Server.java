package ant.cam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

// The phone is the server: a foreground service that keeps the CPU and Wi-Fi awake and answers exactly four requests
// on PORT. Everything else is a 404, so a tunnel can expose the whole port without exposing anything else.
//   GET  /video   MJPEG from the back camera; the camera only runs while someone is watching
//   POST /focus   {"x":..,"y":..} as fractions of the frame from its top left: focus there (once a second, for everyone)
//   POST /lens    {"d":..} manual focus, 0 (far) to 1 (nearest); a few times a second at most, for everyone
//   GET  /status  battery, power, temperature, camera and lens state as JSON, for the monitor and the page
public class Server extends Service {
    static final String TAG = "antcam";
    static final int PORT = 8080, MAX_VIEWERS = 6, MAX_CONNECTIONS = 16;
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] EMPTY_PART = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final AtomicInteger viewers = new AtomicInteger(), connections = new AtomicInteger();
    private volatile ServerSocket sock;
    private Cam cam;
    static volatile boolean up; // read by Revive: is a server running in this process?
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private long lastFocus = Long.MIN_VALUE / 2, lastLens = Long.MIN_VALUE / 2;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (cam != null) return START_STICKY; // already serving
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("serving", "Serving", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "serving").setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Ant cam is serving on port " + PORT).setOngoing(true).build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antcam:cpu");
        cpu.acquire();
        wifi = getApplicationContext().getSystemService(WifiManager.class)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "antcam:wifi");
        wifi.acquire();
        cam = new Cam(this);
        up = true;
        new Thread(this::serve, "http").start();
        Revive.schedule(this);
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { if (sock != null) sock.close(); } catch (IOException e) { Log.w(TAG, "closing the server socket", e); }
        up = false;
        if (cam != null) cam.shutdown();
        if (cpu != null) cpu.release();
        if (wifi != null) wifi.release();
    }

    private void serve() {
        try (ServerSocket s = new ServerSocket(PORT)) {
            sock = s;
            while (true) {
                Socket c = s.accept();
                if (connections.incrementAndGet() > MAX_CONNECTIONS) { connections.decrementAndGet(); c.close(); continue; }
                new Thread(() -> { try { handle(c); } finally { connections.decrementAndGet(); } }, "conn").start();
            }
        } catch (IOException e) {
            Log.e(TAG, "server stopped", e); // also how it ends when onDestroy closes the socket
            stopSelf();
        }
    }

    private void handle(Socket c) {
        try (Socket s = c) {
            s.setSoTimeout(10_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String head = Pure.readHead(in);
            if (head == null) { reply(out, "400 Bad Request"); return; }
            String[] line = head.split("\r\n", 2)[0].split(" ");
            String method = line[0], path = line.length > 1 ? line[1].split("\\?", 2)[0] : "";
            if (method.equals("GET") && path.equals("/video")) video(head, out);
            else if (method.equals("POST") && path.equals("/focus")) focus(in, head, out);
            else if (method.equals("POST") && path.equals("/lens")) lens(in, head, out);
            else if (method.equals("GET") && path.equals("/status")) status(head, out);
            else reply(out, "404 Not Found");
        } catch (IOException e) {
            // a viewer closing the tab mid-stream lands here; there's nothing to clean up beyond the finally blocks
        }
    }

    private void video(String head, OutputStream out) throws IOException {
        // CORS only for the /ants page (and local previews), which reads the stream with fetch so it can tell when
        // the stream drops. Other sites can still show it as an <img> but not read it; /focus has no CORS at all.
        String origin = Pure.allowedOrigin(head);
        String cors = origin == null ? "" : "Access-Control-Allow-Origin: " + origin + "\r\nVary: Origin\r\n";
        if (viewers.incrementAndGet() > MAX_VIEWERS) { // full: the page needs CORS to read this and say "capacity reached"
            viewers.decrementAndGet();
            out.write(("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 20\r\nContent-Length: 0\r\n" + cors + "Connection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return;
        }
        cam.watch(1);
        try {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-store\r\n" + cors + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            // The first picture waits for the camera to open. After that a still nest sends nothing new, so every 2 s
            // without a picture an empty part tells the page the stream is alive; if the camera itself has stopped
            // producing frames, hang up so the page reconnects.
            Cam.Frame f = cam.next(0, 8000);
            if (f == null) return;
            long seq = f.seq;
            for (;;) {
                if (f != null) {
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.jpeg.length + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.write(f.jpeg);
                } else if (cam.alive()) {
                    out.write(EMPTY_PART);
                } else {
                    return;
                }
                out.write(CRLF);
                out.flush();
                Cam.Frame n = cam.next(seq, 2000);
                if (n != null) seq = n.seq;
                f = n;
            }
        } finally {
            cam.watch(-1);
            viewers.decrementAndGet();
        }
    }

    private void focus(InputStream in, String head, OutputStream out) throws IOException {
        int len = Pure.contentLength(head);
        if (len < 0 || len > 256) { reply(out, "400 Bad Request"); return; }
        byte[] body = new byte[len];
        new DataInputStream(in).readFully(body);
        float[] p = Pure.parseFocus(new String(body, StandardCharsets.UTF_8));
        if (p == null) { reply(out, "400 Bad Request"); return; }
        boolean tooSoon;
        synchronized (this) {
            long now = SystemClock.elapsedRealtime();
            tooSoon = now - lastFocus < 1000;
            if (!tooSoon) lastFocus = now;
        }
        if (tooSoon) { reply(out, "429 Too Many Requests"); return; }
        cam.focus(p[0], p[1]);
        reply(out, "204 No Content");
    }

    private void lens(InputStream in, String head, OutputStream out) throws IOException {
        int len = Pure.contentLength(head);
        if (len < 0 || len > 256) { reply(out, "400 Bad Request"); return; }
        byte[] body = new byte[len];
        new DataInputStream(in).readFully(body);
        Float d = Pure.parseLens(new String(body, StandardCharsets.UTF_8));
        if (d == null) { reply(out, "400 Bad Request"); return; }
        boolean tooSoon;
        synchronized (this) {
            long now = SystemClock.elapsedRealtime();
            tooSoon = now - lastLens < 150; // dragging the slider sends a stream of these
            if (!tooSoon) lastLens = now;
        }
        if (tooSoon) { reply(out, "429 Too Many Requests"); return; }
        cam.lens(d);
        reply(out, "204 No Content");
    }

    // plugged rather than "charging": with Protect battery the phone stops charging at 85% while still on power
    private void status(String head, OutputStream out) throws IOException {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)); // the last battery broadcast
        int level = b == null ? -1 : b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        boolean plugged = b != null && b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        double temp = b == null ? -1 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -10) / 10.0;
        byte[] body = ("{\"battery\":" + level + ",\"plugged\":" + plugged + ",\"tempC\":" + temp + ",\"viewers\":" + viewers.get()
                + ",\"camera\":" + cam.streaming() + ",\"flashTripped\":" + cam.flashTripped()
                + ",\"lens\":" + cam.lens() + ",\"phoneUpMin\":" + SystemClock.elapsedRealtime() / 60000 + "}").getBytes(StandardCharsets.UTF_8);
        String origin = Pure.allowedOrigin(head); // the page reads the lens position to place its slider
        String cors = origin == null ? "" : "Access-Control-Allow-Origin: " + origin + "\r\nVary: Origin\r\n";
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\n" + cors + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void reply(OutputStream out, String status) throws IOException {
        // No CORS headers: the page posts /focus in no-cors mode and never reads the reply.
        out.write(("HTTP/1.1 " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}
