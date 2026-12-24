package com.dada.appleweather;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Cross-process bridge stored in module private filesDir.
 * Path: /snapshot only (Hello writes, Samsung reads). v1.5 pure Apple
 * source: QWeather removed; onCreate deletes legacy qweather.json and
 * clears stored host/key prefs.
 */
public class BridgeProvider extends ContentProvider {
    static final Uri URI_SNAPSHOT = Uri.parse("content://" + Util.AUTHORITY + "/snapshot");

    private final Object lock = new Object();

    @Override public boolean onCreate() {
        try {
            Context ctx = getContext();
            if (ctx != null) {
                java.io.File[] fs = ctx.getFilesDir().listFiles();
                if (fs != null) for (java.io.File f : fs) {
                    if (f.getName().toLowerCase().contains("qweather")) f.delete();
                }
                ctx.getSharedPreferences("apple_weather_config", Context.MODE_PRIVATE)
                        .edit().clear().apply();
            }
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean callerIs(String... pkgs) {
        try {
            Context ctx = getContext();
            if (ctx == null) return false;
            String[] mine = ctx.getPackageManager().getPackagesForUid(Binder.getCallingUid());
            if (mine == null) return false;
            for (String m : mine) for (String p : pkgs) if (p.equals(m)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private File fileFor(String name) {
        Context ctx = getContext();
        return ctx == null ? null : new File(ctx.getFilesDir(), name);
    }

    private String readFile(String name) {
        synchronized (lock) {
            File f = fileFor(name);
            if (f == null || !f.exists()) return null;
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) Math.min(f.length(), 4 * 1024 * 1024)];
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : null;
            } catch (Throwable e) { return null; }
        }
    }

    private boolean writeFile(String name, String content) {
        synchronized (lock) {
            File f = fileFor(name);
            if (f == null || content == null) return false;
            File tmp = new File(f.getParentFile(), name + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable e) { return false; }
            if (f.exists()) f.delete();
            return tmp.renameTo(f);
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        String path = uri.getLastPathSegment();
        if (!"snapshot".equals(path)) return null;
        if (!callerIs(Util.PKG_SAMSUNG, Util.PKG_MODULE)) return null;
        String payload = readFile(path + ".json");
        if (payload == null) return null;
        MatrixCursor c = new MatrixCursor(new String[]{"payload"});
        c.addRow(new Object[]{payload});
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        String path = uri.getLastPathSegment();
        if (values == null) return null;
        String payload = values.getAsString("payload");
        if (payload == null || payload.isEmpty()) return null;
        if (!"snapshot".equals(path)) return null;
        if (!callerIs(Util.PKG_HELLO, Util.PKG_MODULE)) return null;
        return writeFile(path + ".json", payload) ? uri : null;
    }

    @Override public int update(Uri uri, ContentValues v, String s, String[] a) {
        return insert(uri, v) != null ? 1 : 0;
    }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/vnd.appleweather.payload"; }
}
