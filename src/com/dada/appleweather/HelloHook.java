package com.dada.appleweather;

import android.content.ContentValues;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Hello Weather side: hook NativeForecast constructors, keep only apple_weather source,
 * normalize units to metric, write snapshot JSON to bridge provider.
 * Never touches credentials/tokens.
 */
final class HelloHook {
    private static volatile ClassLoader loader;
    private static volatile long lastAutoRefreshMs = 0;
    static final String ACTION_REFRESH = "com.dada.appleweather.REFRESH_HELLO";
    private static volatile String lastSignature = "";
    private static volatile long lastWriteMs = 0;
    private static volatile boolean unitsLogged = false;

    private HelloHook() {}

    static void install(ClassLoader cl) {
        loader = cl;
        try {
            Class<?> cls = Class.forName(
                    "com.helloweatherapp.feature.forecast.compose.NativeForecast", false, cl);
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try { capture(param.thisObject); }
                    catch (Throwable t) { Util.log("hello capture failed: " + t); }
                }
            });
            Util.log("HelloHook installed");
            startForecastFilePoller();
            startForecastFileObserver();
            scheduleAutoRefreshCheck();
        } catch (Throwable t) {
            Util.log("HelloHook install failed: " + t);
        }
    }

    // v1.2: on-device evidence (2026-12-24) shows NativeForecast is only
    // constructed as empty placeholders (sourceKey/source/temperature all
    // null), while the real Apple Weather payload lands in files/forecast.json
    // (sourceKey=apple_weather, source="Apple Weather"). Poll that cache file
    // inside the Hello process and convert it to the same snapshot format.
    private static volatile long lastFetchedAt = 0;
    private static volatile long lastPollMtime = 0;
    private static volatile long lastPollLen = -1;

    // v1.4: on-device evidence (2026-12-24) shows Samsung freezes the Hello
    // process (wchan=get_signal) seconds after it leaves foreground, so a
    // 60s background poll thread never gets to run. Poll in a burst while
    // foreground, and re-trigger from NativeForecast construction (which
    // happens foreground when data loads).
    private static volatile long lastPollTriggerMs = 0;

    private static void startForecastFilePoller() {
        Thread t = new Thread(() -> {
            long[] burst = {0L, 2_000L, 3_000L, 5_000L, 10_000L, 20_000L};
            for (long wait : burst) {
                try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
                try { pollForecastFile(); }
                catch (Throwable e) { Util.log("hello forecast.json poll failed: " + e); }
            }
            while (true) {
                try { Thread.sleep(60_000L); } catch (InterruptedException ignored) {}
                try { pollForecastFile(); }
                catch (Throwable e) { Util.log("hello forecast.json poll failed: " + e); }
            }
        }, "appleweather-forecast-poll");
        t.setDaemon(true);
        t.start();
    }

    // v1.5 full automation: user never opens Hello. Root bridge daemon
    // periodically (30min day / 60min night) sends a widget-update
    // broadcast, which starts this process with no UI. On process start,
    // if forecast.json is stale (>20min), enqueue Hello's own WidgetWorker
    // via WorkManager reflection to fetch fresh Apple data in background.
    // FileObserver + root file bridge then feed Samsung. Also registers a
    // dynamic receiver so the daemon can explicitly trigger a refresh.
    private static void scheduleAutoRefreshCheck() {
        Thread t = new Thread(() -> {
            try { Thread.sleep(3000L); } catch (InterruptedException ignored) {}
            registerRefreshReceiver();
            maybeAutoRefresh("process-start");
        }, "appleweather-auto-refresh");
        t.setDaemon(true);
        t.start();
    }

    private static void registerRefreshReceiver() {
        try {
            Context ctx = Util.currentContext();
            if (ctx == null) return;
            android.content.BroadcastReceiver r = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    boolean force = i != null && i.getBooleanExtra("force", false);
                    Util.log("hello refresh broadcast received force=" + force);
                    new Thread(() -> maybeAutoRefresh(force ? "manual-force" : "broadcast"),
                            "appleweather-refresh-bcast").start();
                }
            };
            android.content.IntentFilter filter =
                    new android.content.IntentFilter(ACTION_REFRESH);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(r, filter);
            }
            Util.log("hello refresh receiver registered");
        } catch (Throwable e) {
            Util.log("hello refresh receiver register failed: " + e);
        }
    }

    private static void maybeAutoRefresh(String why) {
        try {
            Context ctx = Util.currentContext();
            if (ctx == null) { Util.log("hello auto-refresh: no context"); return; }
            long now = System.currentTimeMillis();
            boolean force = "manual-force".equals(why);
            if (!force && now - lastAutoRefreshMs < 15 * 60 * 1000L) return;
            if (force && now - lastAutoRefreshMs < 30 * 1000L) return;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "forecast.json");
            long mtimeAge = f.exists() ? now - f.lastModified() : Long.MAX_VALUE;
            long fetchedAge = lastFetchedAt > 0 ? now - lastFetchedAt : mtimeAge;
            long ageMs = Math.max(mtimeAge, fetchedAge);
            if (!force && ageMs < 15 * 60 * 1000L) {
                Util.log("hello auto-refresh skip fresh ageMin=" + (ageMs / 60000));
                return;
            }
            lastAutoRefreshMs = now;
            Util.log("hello auto-refresh enqueue WidgetWorker why=" + why
                    + " ageMin=" + (ageMs == Long.MAX_VALUE ? -1 : ageMs / 60000));
            enqueueWidgetWorker(ctx);
        } catch (Throwable e) {
            Util.log("hello auto-refresh failed: " + e);
        }
    }

    private static void enqueueWidgetWorker(Context ctx) throws Exception {
        ClassLoader cl = loader;
        Class<?> workerCls = Class.forName(
                "com.helloweatherapp.feature.widget.WidgetWorker", false, cl);
        try {
            Class<?> builderCls = Class.forName(
                    "androidx.work.OneTimeWorkRequest$Builder", false, cl);
            Object builder = builderCls
                    .getConstructor(Class.class).newInstance(workerCls);
            Object request = builderCls.getMethod("build").invoke(builder);
            Class<?> wmCls = Class.forName("androidx.work.WorkManager", false, cl);
            Object wm = wmCls.getMethod("getInstance", Context.class).invoke(null, ctx);
            Class<?> workRequestCls = Class.forName("androidx.work.WorkRequest", false, cl);
            wmCls.getMethod("enqueue", workRequestCls).invoke(wm, request);
            Util.log("hello WidgetWorker enqueued (androidx)");
            return;
        } catch (ClassNotFoundException e) {
            // v2.0 root cause (2026-12-24): Hello 17.1.5 R8 shrank/renamed
            // WorkManager API: androidx.work.OneTimeWorkRequest$Builder
            // does not exist, auto-refresh always failed, forecast.json
            // went stale 54min+ and Samsung temp drifted from iPhone.
            // Obfuscated names verified by jadx on device dex:
            // h6.q = OneTimeWorkRequest.Builder (a()=build),
            // i6.o = WorkManager (d(Context)=getInstance,
            // c(String,int,h6.r)=enqueueUniqueWork), ad/b.c() is
            // Hello's own widget enqueue using exactly these.
            Class<?> builderCls = Class.forName("h6.q", false, cl);
            Object builder = builderCls
                    .getConstructor(Class.class).newInstance(workerCls);
            Object request = builderCls.getMethod("a").invoke(builder);
            Class<?> wmCls = Class.forName("i6.o", false, cl);
            Object wm = wmCls.getMethod("d", Context.class).invoke(null, ctx);
            wmCls.getMethod("c", String.class, int.class, request.getClass())
                    .invoke(wm, "dadaAppleRefresh", 0, request);
            Util.log("hello WidgetWorker enqueued (obfuscated h6.q/i6.o)");
        }
    }

    // v1.5 (Gemini suggestion): event-driven sync. FileObserver on
    // forecast.json CLOSE_WRITE/MOVED_TO triggers capture the moment Hello
    // writes new Apple data, instead of waiting for the next poll burst.
    private static volatile android.os.FileObserver forecastObserver;

    private static void startForecastFileObserver() {
        Thread t = new Thread(() -> {
            Context ctx = null;
            for (int i = 0; i < 60 && ctx == null; i++) {
                ctx = Util.currentContext();
                if (ctx == null) {
                    try { Thread.sleep(1000L); } catch (InterruptedException ignored) {}
                }
            }
            if (ctx == null) { Util.log("hello observer: no context"); return; }
            try {
                final String dir = ctx.getFilesDir().getAbsolutePath();
                android.os.FileObserver fo = new android.os.FileObserver(dir,
                        android.os.FileObserver.CLOSE_WRITE
                                | android.os.FileObserver.MOVED_TO) {
                    @Override public void onEvent(int event, String path) {
                        if ("forecast.json".equals(path)) {
                            Util.log("hello observer forecast.json event=" + event);
                            triggerPoll(true);
                        }
                    }
                };
                fo.startWatching();
                forecastObserver = fo;
                Util.log("hello forecast.json observer watching " + dir);
            } catch (Throwable e) {
                Util.log("hello observer start failed: " + e);
            }
        }, "appleweather-observer-init");
        t.setDaemon(true);
        t.start();
    }

    private static void triggerPoll() {
        triggerPoll(false);
    }

    private static void triggerPoll(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastPollTriggerMs < 10_000L) return;
        lastPollTriggerMs = now;
        Thread t = new Thread(() -> {
            // forecast.json is written around the same time the UI builds
            // NativeForecast; small delays cover write ordering.
            long[] waits = {0L, 1_500L, 4_000L};
            for (long wait : waits) {
                try { Thread.sleep(wait); } catch (InterruptedException ignored) {}
                try { pollForecastFile(); }
                catch (Throwable e) { Util.log("hello forecast.json poll failed: " + e); }
            }
        }, "appleweather-forecast-trigger");
        t.setDaemon(true);
        t.start();
    }

    private static Float num(JSONObject o, String k) {
        if (o == null || o.isNull(k)) return null;
        double d = o.optDouble(k, Double.NaN);
        return Double.isNaN(d) ? null : (float) d;
    }

    private static void pollForecastFile() throws Exception {
        Context ctx = Util.currentContext();
        if (ctx == null) { Util.log("hello poll: no context yet"); return; }
        java.io.File f = new java.io.File(ctx.getFilesDir(), "forecast.json");
        if (!f.exists() || f.length() == 0 || f.length() > 4_000_000L) {
            Util.log("hello poll: forecast.json missing/empty");
            return;
        }
        long mtime = f.lastModified();
        long flen = f.length();
        if (lastFetchedAt > 0 && mtime == lastPollMtime && flen == lastPollLen) {
            return;
        }
        String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        JSONObject wrapper = new JSONObject(text);
        long fetchedAt = wrapper.optLong("fetchedAt", 0L);
        if (fetchedAt <= lastFetchedAt) {
            lastPollMtime = mtime;
            lastPollLen = flen;
            return; // strictly increasing only
        }
        // v1.5: conversion shared with SamsungHook root file bridge.
        JSONObject root = ForecastConvert.convert(text);
        if (root == null) {
            lastFetchedAt = fetchedAt;
            lastPollMtime = mtime;
            lastPollLen = flen;
            return;
        }
        JSONObject cur = root.optJSONObject("current");
        JSONArray hourly = root.optJSONArray("hourly");
        JSONArray daily = root.optJSONArray("daily");
        if (deliver(ctx, root.toString())) {
            lastFetchedAt = fetchedAt;
            lastPollMtime = mtime;
            lastPollLen = flen;
            Util.log("hello snapshot written from forecast.json tempC="
                    + (cur == null ? Double.NaN : cur.optDouble("tempC", Double.NaN))
                    + " icon=" + (cur == null ? "" : cur.optString("icon"))
                    + " hourly=" + (hourly == null ? 0 : hourly.length())
                    + " daily=" + (daily == null ? 0 : daily.length()));
        } else {
            Util.log("hello forecast.json snapshot deliver failed");
        }
    }


    // v1.3: provider insert from Hello process throws "Unknown URL" (package
    // visibility). Deliver via explicit broadcast to module receiver (writes
    // snapshot.json) + push broadcast to Samsung package (dynamic receiver
    // registered by SamsungHook). Provider insert kept as best-effort.
    private static boolean deliver(Context ctx, String payload) {
        boolean sent = false;
        try {
            Intent i = new Intent(Util.ACTION_SNAPSHOT);
            i.setComponent(new ComponentName(Util.PKG_MODULE,
                    Util.PKG_MODULE + ".SnapshotReceiver"));
            i.putExtra("payload", payload);
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(i);
            sent = true;
        } catch (Throwable e) { Util.log("hello broadcast to module failed: " + e); }
        try {
            Intent push = new Intent(Util.ACTION_PUSH);
            push.setPackage(Util.PKG_SAMSUNG);
            push.putExtra("payload", payload);
            push.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(push);
            sent = true;
        } catch (Throwable e) { Util.log("hello push to samsung failed: " + e); }
        try {
            ContentValues values = new ContentValues();
            values.put("payload", payload);
            ctx.getContentResolver().insert(BridgeProvider.URI_SNAPSHOT, values);
        } catch (Throwable ignored) {}
        return sent;
    }

    /** "8-13m/s" -> 13, "37km" -> 37. */
    private static Float parseRangeMax(String s) {
        if (s == null) return null;
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("[0-9]+(?:\\.[0-9]+)?").matcher(s);
        Float last = null;
        while (m.find()) {
            try { last = Float.parseFloat(m.group()); } catch (Throwable ignored) {}
        }
        return last;
    }

    private static void putF(JSONObject o, String k, Float v) throws Exception {
        if (v != null && !v.isNaN() && !v.isInfinite()) o.put(k, v.doubleValue());
    }
    private static void putI(JSONObject o, String k, Integer v) throws Exception {
        if (v != null) o.put(k, v.intValue());
    }
    private static void putS(JSONObject o, String k, String v) throws Exception {
        if (v != null && !v.isEmpty()) o.put(k, v);
    }

    private static void capture(Object forecast) throws Exception {
        triggerPoll();
        if (forecast == null) return;
        String sourceKey = Util.asString(Util.get(forecast, "sourceKey"));
        String source = Util.asString(Util.get(forecast, "source"));
        Object currently = Util.get(forecast, "currently");
        Float rawTemp = currently == null ? null
                : Util.asFloat(Util.get(currently, "temperature"));
        boolean appleExplicit = "apple_weather".equals(sourceKey)
                || (source != null && source.toLowerCase().contains("apple"));
        boolean sourceUnknown = (sourceKey == null || sourceKey.isEmpty())
                && (source == null || source.isEmpty());
        // v1.1: free-tier default source is Apple Weather but NativeForecast may
        // leave sourceKey/source null (verified on device: 6 hits, all null).
        // Accept unknown source only when real data is present; an explicit
        // non-Apple sourceKey/source is still skipped.
        boolean acceptUnknown = sourceUnknown && currently != null && rawTemp != null;
        if (!appleExplicit && !acceptUnknown) {
            Util.log("hello skip non-apple sourceKey=" + sourceKey + " source=" + source
                    + " tempSample=" + rawTemp);
            return;
        }
        if (acceptUnknown) {
            Util.log("hello accept unknown-source (free default=apple) tempSample=" + rawTemp);
        }
        if (currently == null) return;
        Object units = Util.get(forecast, "units");
        String tempUnit = units == null ? null : Util.asString(Util.get(units, "temperature"));
        String windUnit = units == null ? null : Util.asString(Util.get(units, "windSpeed"));
        String pressureUnit = units == null ? null : Util.asString(Util.get(units, "pressure"));
        String visibilityUnit = units == null ? null : Util.asString(Util.get(units, "visibility"));
        if (!unitsLogged) {
            unitsLogged = true;
            Util.log("hello units sample temp=" + tempUnit + " wind=" + windUnit
                    + " pressure=" + pressureUnit + " visibility=" + visibilityUnit
                    + " sourceKey=" + sourceKey);
        }

        String curTime = Util.asString(Util.get(currently, "time"));
        String signature = sourceKey + "|" + curTime + "|" + rawTemp;
        long now = System.currentTimeMillis();
        if (signature.equals(lastSignature) && now - lastWriteMs < 10 * 60 * 1000L) return;

        JSONObject root = new JSONObject();
        root.put("updatedAtMs", now);
        root.put("sourceKey", sourceKey);
        putS(root, "timezone", Util.asString(Util.get(forecast, "timezone")));
        putF(root, "lat", Util.asFloat(Util.get(forecast, "latitude")));
        putF(root, "lon", Util.asFloat(Util.get(forecast, "longitude")));

        JSONObject cur = new JSONObject();
        if (rawTemp != null) putF(cur, "tempC", Util.tempToC(rawTemp, tempUnit));
        Float feels = Util.asFloat(Util.get(currently, "apparentTemperature"));
        if (feels != null) putF(cur, "feelsC", Util.tempToC(feels, tempUnit));
        Float dew = Util.asFloat(Util.get(currently, "dewPoint"));
        if (dew != null) putF(cur, "dewC", Util.tempToC(dew, tempUnit));
        putS(cur, "icon", Util.asString(Util.get(currently, "icon")));
        putS(cur, "summary", Util.asString(Util.get(currently, "summary")));
        putS(cur, "time", curTime);
        putF(cur, "humidity", Util.ratioToPercent(Util.asFloat(Util.get(currently, "humidity"))));
        putF(cur, "cloudCover", Util.asFloat(Util.get(currently, "cloudCover")));
        putF(cur, "precipIntensity", Util.asFloat(Util.get(currently, "precipIntensity")));
        Float pressure = Util.asFloat(Util.get(currently, "pressure"));
        if (pressure != null) putF(cur, "pressureHpa", Util.pressureToHpa(pressure, pressureUnit));
        putI(cur, "uv", Util.asInt(Util.get(currently, "uvIndex")));
        putI(cur, "aqi", Util.asInt(Util.get(currently, "aqi")));
        Float gust = Util.asFloat(Util.get(currently, "windGust"));
        if (gust != null) putF(cur, "windGustKmh", Util.windToKmh(gust, windUnit));
        Float wind = Util.asFloat(Util.get(currently, "windSpeed"));
        if (wind == null) wind = parseRangeMax(Util.asString(Util.get(currently, "windSpeedWithUnits")));
        if (wind != null) putF(cur, "windKmh", Util.windToKmh(wind, windUnit));
        putS(cur, "windBearingCode", Util.asString(Util.get(currently, "windBearingCode")));
        putF(cur, "windBearing", Util.asFloat(Util.get(currently, "windBearing")));
        Float vis = Util.asFloat(Util.get(currently, "visibility"));
        if (vis == null) vis = parseRangeMax(Util.asString(Util.get(currently, "visibilityWithUnitsLong")));
        if (vis != null) putF(cur, "visibilityKm", Util.visibilityToKm(vis, visibilityUnit));
        root.put("current", cur);

        JSONArray hourly = new JSONArray();
        Object hourlyObj = Util.get(forecast, "hourly");
        List<Object> hours = hourlyObj == null ? null : Util.asList(Util.get(hourlyObj, "data"));
        if (hours != null) {
            for (Object h : hours) {
                if (h == null || hourly.length() >= 72) continue;
                JSONObject o = new JSONObject();
                putS(o, "time", Util.asString(Util.get(h, "time")));
                Float t = Util.asFloat(Util.get(h, "temperature"));
                if (t != null) putF(o, "tempC", Util.tempToC(t, tempUnit));
                Float f = Util.asFloat(Util.get(h, "apparentTemperature"));
                if (f != null) putF(o, "feelsC", Util.tempToC(f, tempUnit));
                putS(o, "icon", Util.asString(Util.get(h, "icon")));
                putF(o, "precipProb", Util.ratioToPercent(Util.asFloat(Util.get(h, "precipProbability"))));
                putF(o, "humidity", Util.ratioToPercent(Util.asFloat(Util.get(h, "humidity"))));
                putF(o, "cloudCover", Util.ratioToPercent(Util.asFloat(Util.get(h, "cloudCover"))));
                Float hd = Util.asFloat(Util.get(h, "dewPoint"));
                if (hd != null) putF(o, "dewC", Util.tempToC(hd, tempUnit));
                Float hp = Util.asFloat(Util.get(h, "pressure"));
                if (hp != null) putF(o, "pressureHpa", Util.pressureToHpa(hp, pressureUnit));
                Float hv = Util.asFloat(Util.get(h, "visibility"));
                if (hv == null) hv = parseRangeMax(Util.asString(Util.get(h, "visibilityWithUnitsLong")));
                if (hv != null) putF(o, "visibilityKm", Util.visibilityToKm(hv, visibilityUnit));
                Float hg = Util.asFloat(Util.get(h, "windGust"));
                if (hg != null) putF(o, "windGustKmh", Util.windToKmh(hg, windUnit));
                Float w = Util.asFloat(Util.get(h, "windSpeed"));
                if (w == null) w = parseRangeMax(Util.asString(Util.get(h, "windSpeedWithUnits")));
                if (w != null) putF(o, "windKmh", Util.windToKmh(w, windUnit));
                putS(o, "windBearingCode", Util.asString(Util.get(h, "windBearingCode")));
                putF(o, "windBearing", Util.asFloat(Util.get(h, "windBearing")));
                putI(o, "uv", Util.asInt(Util.get(h, "uvIndex")));
                hourly.put(o);
            }
        }
        root.put("hourly", hourly);

        JSONArray daily = new JSONArray();
        Object dailyObj = Util.get(forecast, "daily");
        List<Object> days = dailyObj == null ? null : Util.asList(Util.get(dailyObj, "data"));
        if (days != null) {
            for (Object d : days) {
                if (d == null || daily.length() >= 16) continue;
                JSONObject o = new JSONObject();
                putS(o, "time", Util.asString(Util.get(d, "time")));
                Float max = Util.asFloat(Util.get(d, "temperatureMax"));
                if (max != null) putF(o, "maxC", Util.tempToC(max, tempUnit));
                Float min = Util.asFloat(Util.get(d, "temperatureMin"));
                if (min != null) putF(o, "minC", Util.tempToC(min, tempUnit));
                putS(o, "icon", Util.asString(Util.get(d, "icon")));
                putF(o, "precipProb", Util.ratioToPercent(Util.asFloat(Util.get(d, "precipProbability"))));
                putS(o, "sunrise", Util.asString(Util.get(d, "sunriseTime")));
                putS(o, "sunset", Util.asString(Util.get(d, "sunsetTime")));
                putI(o, "uv", Util.asInt(Util.get(d, "uvIndex")));
                putI(o, "aqi", Util.asInt(Util.get(d, "aqi")));
                daily.put(o);
            }
        }
        root.put("daily", daily);

        Context ctx = Util.currentContext();
        if (ctx == null) { Util.log("hello capture: no context yet"); return; }
        if (deliver(ctx, root.toString())) {
            lastSignature = signature;
            lastWriteMs = now;
            Util.log("hello snapshot written tempC=" + cur.optDouble("tempC", Double.NaN)
                    + " icon=" + cur.optString("icon") + " hourly=" + hourly.length()
                    + " daily=" + daily.length());
        } else {
            Util.log("hello snapshot deliver failed");
        }
    }
}
