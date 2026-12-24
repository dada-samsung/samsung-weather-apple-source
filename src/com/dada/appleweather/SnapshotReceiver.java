package com.dada.appleweather;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * v1.3: Hello Weather cannot resolve our ContentProvider (Android package
 * visibility: module not in its <queries>, insert throws
 * IllegalArgumentException "Unknown URL"). Explicit broadcast to this
 * exported receiver is not visibility-filtered. Writes snapshot.json in
 * module filesDir, then forwards a push broadcast to Samsung weather.
 */
public class SnapshotReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        try {
            String payload = intent.getStringExtra("payload");
            if (payload == null || payload.isEmpty()) return;
            if ("com.dada.appleweather.SAMSUNG_ALERTS".equals(intent.getAction())) {
                JSONObject aroot = new JSONObject(payload);
                if (!aroot.has("alerts")) return;
                File af = new File(ctx.getFilesDir(), "samsung_alerts.json");
                File atmp = new File(ctx.getFilesDir(), "samsung_alerts.json.tmp");
                try (FileOutputStream out = new FileOutputStream(atmp)) {
                    out.write(payload.getBytes(StandardCharsets.UTF_8));
                }
                if (af.exists()) af.delete();
                atmp.renameTo(af);
                return;
            }
            JSONObject root = new JSONObject(payload);
            if (!root.has("current")) return;
            File f = new File(ctx.getFilesDir(), "snapshot.json");
            File tmp = new File(ctx.getFilesDir(), "snapshot.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            if (f.exists()) f.delete();
            tmp.renameTo(f);
            Intent push = new Intent(Util.ACTION_PUSH);
            push.setPackage(Util.PKG_SAMSUNG);
            push.putExtra("payload", payload);
            push.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(push);
        } catch (Throwable ignored) {}
    }
}
