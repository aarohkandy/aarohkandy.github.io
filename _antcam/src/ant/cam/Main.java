package ant.cam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.TextView;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;

// Asks for the camera once, starts the server and says where to find it. The server keeps running after this closes.
public class Main extends Activity {
    private TextView text;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        text = new TextView(this);
        text.setTextSize(18);
        text.setPadding(56, 140, 56, 56);
        setContentView(text);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start();
        else requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) start();
        else text.setText("Ant cam can't run without the camera permission.");
    }

    private void start() {
        startForegroundService(new Intent(this, Server.class));
        if (getIntent().getBooleanExtra(Revive.EXTRA, false)) { finish(); return; } // opened by Revive: just start it and go
        text.setText("Ant cam is serving.\n\nOn your Wi-Fi: http://" + wifiAddress() + ":" + Server.PORT + "/video\n\n"
                + "You can leave this screen. The notification stays up while it runs.");
    }

    private static String wifiAddress() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
                if (n.getName().startsWith("wlan"))
                    for (InetAddress a : Collections.list(n.getInetAddresses()))
                        if (a instanceof Inet4Address) return a.getHostAddress();
        } catch (SocketException e) {
            return "(couldn't read the address: " + e.getMessage() + ")";
        }
        return "(not on Wi-Fi)";
    }
}
