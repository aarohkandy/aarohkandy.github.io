package ant.cam;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

// The back camera as JPEGs, running only while someone watches. The camera may drop to 5 fps in the dark so each
// exposure can run to 1/5 s; at most MAX_FPS frames a second are sent. Dark frames get Pure.lowLight (averaging plus
// brightening). Everything camera-side runs on one thread (h).
final class Cam {
    // ponytail: calibration knobs set blind; tune them against the real nest
    // 1080p at JPEG 75: frames only go out when something moves, so sharper frames cost little while the nest is still
    // At 1080p q75 a moving scene cost ~9.6 Mbps per viewer; q65 at 5 fps is about half that, and ants are slow.
    static final int W = 1920, H = 1080, MAX_FPS = 5, QUALITY = 65;
    static final Range<Integer> AE_FPS = new Range<>(5, 30); // one of the A12's offered ranges; the low end is what matters

    static final class Frame {
        final long seq;
        final byte[] jpeg;
        Frame(long seq, byte[] jpeg) { this.seq = seq; this.jpeg = jpeg; }
    }

    private final CameraManager mgr;
    private final SharedPreferences prefs; // the last focus point
    private final HandlerThread thread = new HandlerThread("cam");
    private final Handler h;
    private final byte[] nv21 = new byte[W * H * 3 / 2];
    private final int[] avg = new int[nv21.length]; // Pure.lowLight's running average
    private final float[] gain = {1f};
    private boolean fresh;                           // the next frame is the first since the camera (re)started
    private long lastSent;
    // ponytail: MOTION (block brightness change, 0-255) set blind; raise it if grain alone keeps triggering sends
    static final int MOTION = 6;
    // The calibration snapshot: the chip's own JPEG at the sensor's full 16:9 width, every minute. Between snapshots a
    // still nest sends nothing (the server sends empty keep-alives), so viewers keep the sharp snapshot on screen.
    static final int STILL_W = 4608, STILL_H = 2592, STILL_QUALITY = 80, STILL_EVERY_MS = 60_000;
    private ImageReader stills;      // null if this phone refused stills alongside the video
    private boolean stillsRefused;
    private volatile long lastFrameAt; // the camera's last frame, sent or not: is it still alive?
    private final Runnable snap = this::snap;
    private final int[] sig = new int[Pure.sigSize(W, H)], shippedSig = new int[sig.length];
    private long lastShipped;
    private String id;
    private Rect active;
    private float minFocus; // diopters at the lens's nearest (A12: 20, i.e. 5 cm); 0 means it can't focus
    private boolean running;
    private int watchers;
    private CameraDevice dev;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest.Builder req;
    private long seq;
    private Frame latest; // guarded by this
    private final Runnable closeIfIdle = () -> { if (watchers == 0) close(); };

    // The flash must never light: at nest distance it can hurt the ants. Three layers:
    //  1. every request sets the flash off, with auto-exposure that can't use it (configure)
    //  2. flashGuard: if a frame ever reports the flash firing or on, the camera shuts for good (until the app restarts)
    //  3. the torch watchdog below turns the flashlight straight back off whenever anything else turns it on
    private volatile boolean flashTripped; // set on the camera thread, read by /status
    private final CameraCaptureSession.CaptureCallback flashGuard = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest rq, TotalCaptureResult r) {
            Integer state = r.get(CaptureResult.FLASH_STATE), mode = r.get(CaptureResult.FLASH_MODE);
            boolean lit = state != null && (state == CameraMetadata.FLASH_STATE_FIRED || state == CameraMetadata.FLASH_STATE_PARTIAL);
            if (lit || (mode != null && mode != CameraMetadata.FLASH_MODE_OFF)) {
                Log.e(Server.TAG, "flash reported on (state " + state + ", mode " + mode + "): closing the camera for good");
                flashTripped = true;
                close();
            }
        }
    };

    private final CameraManager.TorchCallback torchWatch = new CameraManager.TorchCallback() {
        @Override public void onTorchModeChanged(String cameraId, boolean on) { if (on) torchOff(cameraId, 10); }
    };

    /** Turns the flashlight off; if that fails (say another app holds the camera), tries again every 0.3 s. */
    private void torchOff(String cameraId, int triesLeft) {
        try {
            mgr.setTorchMode(cameraId, false);
            Log.w(Server.TAG, "something turned the flashlight on; turned it off");
        } catch (CameraAccessException | IllegalArgumentException e) {
            Log.e(Server.TAG, "couldn't turn the flashlight off (" + triesLeft + " tries left)", e);
            if (triesLeft > 0) h.postDelayed(() -> torchOff(cameraId, triesLeft - 1), 300);
        }
    }

    Cam(Context ctx) {
        mgr = ctx.getSystemService(CameraManager.class);
        prefs = ctx.getSharedPreferences("cam", Context.MODE_PRIVATE);
        thread.start();
        h = new Handler(thread.getLooper());
        mgr.registerTorchCallback(torchWatch, h);
    }

    /** A viewer arrived (+1) or left (-1). The camera opens for the first and closes 30 s after the last. */
    void watch(int delta) {
        h.post(() -> {
            watchers += delta;
            h.removeCallbacks(closeIfIdle);
            if (watchers > 0 && !running) open();
            if (watchers == 0) h.postDelayed(closeIfIdle, 30_000); // a page reload shouldn't restart the camera
        });
    }

    /** The first frame newer than {@code after}, or null if none arrives within the timeout. */
    Frame next(long after, long timeoutMs) {
        long end = SystemClock.uptimeMillis() + timeoutMs;
        synchronized (this) {
            while (latest == null || latest.seq <= after) {
                long left = end - SystemClock.uptimeMillis();
                if (left <= 0) return null;
                try { wait(left); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
            }
            return latest;
        }
    }

    /** Focus and meter on a point given as fractions of the frame from its top left. */
    void focus(float x, float y) {
        h.post(() -> {
            if (session == null) return; // nobody is watching, so there's nothing to focus
            prefs.edit().putFloat("fx", x).putFloat("fy", y).remove("lens").apply(); // kept for the next time the camera opens
            applyFocus(x, y);
        });
    }

    /**
     * Manual focus, for when autofocus can't decide (fog on the glass): d from 0 (far) to 1 (as near as the lens goes),
     * linear in diopters, so 0.5 is twice the nearest distance. It replaces any tapped point until the next tap.
     */
    void lens(float d) {
        h.post(() -> {
            prefs.edit().putFloat("lens", d).remove("fx").remove("fy").apply();
            if (session != null) applyLens(d);
        });
    }

    /** The manual lens position for /status, or -1 when autofocus is in charge. */
    float lens() { return prefs.getFloat("lens", -1); }

    private void applyLens(float d) {
        try {
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(req.build(), flashGuard, h);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            req.set(CaptureRequest.LENS_FOCUS_DISTANCE, d * minFocus);
            session.setRepeatingRequest(req.build(), flashGuard, h);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(Server.TAG, "manual focus failed", e);
        }
    }

    /** Focus and meter on (x, y); camera thread only. */
    private void applyFocus(float x, float y) {
        int[] r = Pure.focusRegion(x, y, active.width(), active.height(), W, H);
        MeteringRectangle[] m = {new MeteringRectangle(active.left + r[0], active.top + r[1], r[2], r[3],
                MeteringRectangle.METERING_WEIGHT_MAX)};
        try {
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            session.capture(req.build(), flashGuard, h);
            req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
            req.set(CaptureRequest.CONTROL_AF_REGIONS, m);
            req.set(CaptureRequest.CONTROL_AE_REGIONS, m);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(req.build(), flashGuard, h);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(req.build(), flashGuard, h);
            req.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(Server.TAG, "focus failed", e);
        }
    }

    /** Stops for good: a last flashlight-off on the way out, since nothing watches it once this returns. */
    void shutdown() {
        // release the camera first: Android refuses torch changes while a camera is open
        boolean posted = h.post(() -> { close(); allTorchesOff(); mgr.unregisterTorchCallback(torchWatch); thread.quitSafely(); });
        if (!posted) allTorchesOff(); // the camera thread is already gone
    }

    private void allTorchesOff() {
        String[] ids;
        try { ids = mgr.getCameraIdList(); } catch (CameraAccessException e) { Log.e(Server.TAG, "can't list cameras to switch the flashlight off", e); return; }
        for (String c : ids) {
            try { mgr.setTorchMode(c, false); }
            catch (IllegalArgumentException noFlash) { /* this camera has no flash */ }
            catch (CameraAccessException e) { Log.e(Server.TAG, "couldn't switch the flashlight off on camera " + c, e); }
        }
    }

    /** For /status: whether the camera is running now and whether the flash guard has ever tripped. */
    synchronized boolean streaming() { return latest != null; }
    boolean flashTripped() { return flashTripped; }

    private void open() {
        if (flashTripped) { Log.e(Server.TAG, "not opening the camera: the flash guard tripped"); return; }
        running = true;
        try {
            if (id == null) pick();
            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (!running) { d.close(); return; } // everyone left while it was opening
                    dev = d;
                    configure();
                }
                @Override public void onDisconnected(CameraDevice d) { lost(d, "disconnected"); } // e.g. another app took it
                @Override public void onError(CameraDevice d, int error) { lost(d, "error " + error); }
            }, h);
        } catch (CameraAccessException | SecurityException | IllegalStateException | IllegalArgumentException e) {
            Log.e(Server.TAG, "can't open the camera", e);
            running = false;
            retry();
        }
    }

    private void pick() throws CameraAccessException {
        for (String c : mgr.getCameraIdList()) {
            CameraCharacteristics k = mgr.getCameraCharacteristics(c);
            Integer facing = k.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                id = c;
                active = k.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                Float mf = k.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                minFocus = mf == null ? 0 : mf;
                return;
            }
        }
        throw new IllegalStateException("no back camera");
    }

    private void configure() {
        try {
            reader = ImageReader.newInstance(W, H, ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onImage, h);
            if (!stillsRefused) {
                stills = ImageReader.newInstance(STILL_W, STILL_H, ImageFormat.JPEG, 1);
                stills.setOnImageAvailableListener(this::onStill, h);
            }
            req = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            req.set(CaptureRequest.JPEG_QUALITY, (byte) STILL_QUALITY);
            req.addTarget(reader.getSurface());
            req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, AE_FPS);
            fresh = true;
            req.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            req.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON); // plain auto-exposure: never auto-flash
            req.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
            // the chip's slower, better noise reduction and sharpening (the default is FAST); ants are slow
            req.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            req.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY);
            List<Surface> outs = stills == null ? Collections.singletonList(reader.getSurface())
                    : Arrays.asList(reader.getSurface(), stills.getSurface());
            dev.createCaptureSession(outs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (dev == null) { s.close(); return; } // closed while configuring
                    session = s;
                    try {
                        s.setRepeatingRequest(req.build(), flashGuard, h);
                        // back where someone last tapped, rather than wherever autofocus wanders (it likes the background)
                        float fx = prefs.getFloat("fx", -1), fy = prefs.getFloat("fy", -1), lens = lens();
                        if (lens >= 0) applyLens(lens);
                        else if (fx >= 0 && fy >= 0) applyFocus(fx, fy);
                        h.postDelayed(snap, 5000); // the first snapshot once focus has settled
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.e(Server.TAG, "can't start frames", e);
                        close();
                        retry();
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    if (stills != null) { Log.w(Server.TAG, "no snapshots alongside the video on this phone; streaming without"); stillsRefused = true; }
                    else Log.e(Server.TAG, "camera session failed");
                    close();
                    retry();
                }
            }, h);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(Server.TAG, "can't configure the camera", e);
            close();
            retry();
        }
    }

    private void onImage(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        long now = SystemClock.uptimeMillis();
        lastFrameAt = now;
        if (now - lastSent < 1000 / MAX_FPS - 10) { img.close(); return; } // in good light the camera outruns what we send
        lastSent = now;
        try {
            Image.Plane[] p = img.getPlanes();
            ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
            int ys = p[0].getRowStride(), cs = p[1].getRowStride(), cp = p[1].getPixelStride(); // U and V share strides
            for (int row = 0; row < H; row++) { y.position(row * ys); y.get(nv21, row * W, W); } // Y: 1 byte/pixel, rows may be padded
            for (int row = 0, o = W * H; row < H / 2; row++) // NV21 wants V then U, interleaved, at quarter resolution
                for (int col = 0; col < W / 2; col++, o += 2) {
                    int i = row * cs + col * cp;
                    nv21[o] = v.get(i);
                    nv21[o + 1] = u.get(i);
                }
        } catch (RuntimeException e) { // a frame laid out unlike Android promises: drop it, don't crash an unattended phone
            Log.e(Server.TAG, "dropped a malformed frame", e);
            return;
        } finally {
            img.close();
        }
        Pure.lowLight(nv21, W * H, avg, gain, fresh);
        fresh = false;
        // Bandwidth: a still nest needn't be re-sent. Send when something moved since the last frame sent (or it's the
        // first since the camera opened); the server keeps viewers' connections alive with empty parts meanwhile.
        Pure.signature(nv21, W, H, sig);
        // in the dark Pure.lowLight multiplies grain along with everything else, so the threshold scales with it
        if (lastShipped != 0 && !Pure.moved(sig, shippedSig, Math.round(MOTION * gain[0]))) return;
        System.arraycopy(sig, 0, shippedSig, 0, sig.length);
        lastShipped = now;
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);
        new YuvImage(nv21, ImageFormat.NV21, W, H, null).compressToJpeg(new Rect(0, 0, W, H), QUALITY, jpeg);
        Frame f = new Frame(++seq, jpeg.toByteArray());
        synchronized (this) { latest = f; notifyAll(); }
    }

    /** Asks the chip for one full-width JPEG; it arrives in onStill. Repeats every STILL_EVERY_MS. */
    private void snap() {
        if (session == null || stills == null) return;
        // the chip's JPEG skips Pure.lowLight, so in the dark it would be far darker than the video: skip it then
        if (gain[0] > 1.05f) { h.postDelayed(snap, STILL_EVERY_MS); return; }
        Surface s = stills.getSurface();
        try {
            req.addTarget(s); // same settings as the video: flash off, focus where it was tapped
            session.capture(req.build(), flashGuard, h);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(Server.TAG, "snapshot failed", e);
        } finally {
            req.removeTarget(s);
        }
        h.postDelayed(snap, STILL_EVERY_MS);
    }

    private void onStill(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        byte[] jpeg;
        try {
            ByteBuffer b = img.getPlanes()[0].getBuffer();
            jpeg = new byte[b.remaining()];
            b.get(jpeg);
        } finally {
            img.close();
        }
        Frame f = new Frame(++seq, jpeg);
        synchronized (this) { latest = f; notifyAll(); }
        Log.i(Server.TAG, "snapshot " + STILL_W + "x" + STILL_H + ", " + jpeg.length / 1024 + " KB");
    }

    /** Whether the camera has produced a frame in the last 5 s (frames aren't always sent, so viewers can't tell). */
    boolean alive() { return SystemClock.uptimeMillis() - lastFrameAt < 5000; }

    private void lost(CameraDevice d, String why) {
        Log.e(Server.TAG, "camera " + why);
        close();
        d.close();
        retry();
    }

    private void retry() { h.postDelayed(() -> { if (watchers > 0 && !running) open(); }, 3000); }

    private void close() {
        running = false;
        if (session != null) { session.close(); session = null; }
        if (dev != null) { dev.close(); dev = null; }
        if (reader != null) { reader.close(); reader = null; }
        h.removeCallbacks(snap);
        if (stills != null) { stills.close(); stills = null; }
        lastShipped = 0; // the first frame after a restart always goes out
        synchronized (this) { latest = null; }
    }
}
