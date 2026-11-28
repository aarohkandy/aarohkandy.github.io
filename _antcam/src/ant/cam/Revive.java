package ant.cam;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.SystemClock;
import android.util.Log;

// Brings the server back on its own: after a reboot (once the phone has been unlocked; Android holds boot broadcasts
// until then on a phone with a PIN) and every ~15 minutes in case Android killed it.
// It opens Main for a moment rather than starting the service directly, because Android blocks the camera for a
// service started from the background ("disabled by policy"); one started from a screen keeps it. Opening a screen
// from the background needs the "display over other apps" permission (granted over adb).
public class Revive extends BroadcastReceiver {
    static final String EXTRA = "revive";

    @Override public void onReceive(Context ctx, Intent intent) {
        flashlightOff(ctx); // every boot and every 15 minutes, whether or not the server (and its watchdog) is running
        if (Server.up) return; // already serving
        Log.w(Server.TAG, "server isn't running (" + intent.getAction() + "); reopening it");
        ctx.startActivity(new Intent(ctx, Main.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA, true));
    }

    private static void flashlightOff(Context ctx) {
        CameraManager mgr = ctx.getSystemService(CameraManager.class);
        try {
            for (String c : mgr.getCameraIdList()) {
                try { mgr.setTorchMode(c, false); }
                catch (IllegalArgumentException noFlash) { /* this camera has no flash */ }
                catch (CameraAccessException inUse) { // normally Ant cam, whose requests keep the flash off; worth knowing if not
                    Log.w(Server.TAG, "camera " + c + " is busy; couldn't force its flashlight off this time", inUse);
                }
            }
        } catch (CameraAccessException e) {
            Log.e(Server.TAG, "revive couldn't list cameras to switch the flashlight off", e);
        }
    }

    static void schedule(Context ctx) {
        PendingIntent p = PendingIntent.getBroadcast(ctx, 0, new Intent(ctx, Revive.class), PendingIntent.FLAG_IMMUTABLE);
        ctx.getSystemService(AlarmManager.class).setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_FIFTEEN_MINUTES, AlarmManager.INTERVAL_FIFTEEN_MINUTES, p);
    }
}
