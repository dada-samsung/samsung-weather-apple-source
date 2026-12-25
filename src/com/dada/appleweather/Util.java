package com.dada.appleweather;

import android.content.Context;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Locale;

final class Util {
    static final String TAG = "AppleWeatherSource";
    static final String PKG_HELLO = "com.helloweatherapp";
    static final String PKG_SAMSUNG = "com.sec.android.daemonapp";
    static final String PKG_MODULE = "com.dada.appleweather";
    static final String AUTHORITY = "com.dada.appleweather.bridge";
    static final String ACTION_SNAPSHOT = "com.dada.appleweather.SNAPSHOT";
    static final String ACTION_PUSH = "com.dada.appleweather.PUSH_SNAPSHOT";
    static final long SNAPSHOT_TTL_MS = 90L * 60L * 1000L;

    private Util() {}

    static void log(String msg) {
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) {}
    }

    static Context currentContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) {}
        return null;
    }

    static Object get(Object obj, String field) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(field);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable e) {
                return null;
            }
        }
        return null;
    }

    static boolean set(Object obj, String field, Object value) {
        if (obj == null) return false;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(field);
                f.setAccessible(true);
                Class<?> t = f.getType();
                if (t == float.class && value instanceof Number) f.setFloat(obj, ((Number) value).floatValue());
                else if (t == int.class && value instanceof Number) f.setInt(obj, ((Number) value).intValue());
                else if (t == long.class && value instanceof Number) f.setLong(obj, ((Number) value).longValue());
                else if (t == boolean.class && value instanceof Boolean) f.setBoolean(obj, (Boolean) value);
                else f.set(obj, value);
                return true;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable e) {
                return false;
            }
        }
        return false;
    }

    static Float asFloat(Object o) {
        if (o instanceof Number) return ((Number) o).floatValue();
        if (o instanceof String) {
            try { return Float.parseFloat(((String) o).replaceAll("[^0-9.\\-]", "")); }
            catch (Throwable ignored) { return null; }
        }
        return null;
    }

    static Integer asInt(Object o) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o instanceof String) {
            try { return Integer.parseInt(((String) o).replaceAll("[^0-9\\-]", "")); }
            catch (Throwable ignored) { return null; }
        }
        return null;
    }

    static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o) {
        return (o instanceof List) ? (List<Object>) o : null;
    }

    static float tempToC(float v, String unit) {
        if (unit != null) {
            String u = unit.toLowerCase(Locale.US);
            if (u.contains("f") || u.contains("fahrenheit") || u.contains("℉")) {
                return (v - 32f) * 5f / 9f;
            }
        }
        return v;
    }

    static float windToKmh(float v, String unit) {
        if (unit == null) return v;
        String u = unit.toLowerCase(Locale.US);
        if (u.contains("mph") || u.contains("mi/h")) return v * 1.60934f;
        if (u.contains("m/s") || u.equals("ms")) return v * 3.6f;
        if (u.contains("kn") || u.contains("knot")) return v * 1.852f;
        return v; // km/h assumed
    }

    static float pressureToHpa(float v, String unit) {
        if (unit == null) return v;
        String u = unit.toLowerCase(Locale.US);
        if (u.contains("inhg") || u.contains("in hg")) return v * 33.8639f;
        if (u.contains("mmhg")) return v * 1.33322f;
        return v; // hPa / mb
    }

    static float visibilityToKm(float v, String unit) {
        if (unit == null) return v;
        String u = unit.toLowerCase(Locale.US);
        if (u.contains("mi") && !u.contains("km")) return v * 1.60934f;
        if (u.equals("m") || u.contains("meter") || u.contains("metre")) return v / 1000f;
        return v;
    }

    /** Dark Sky style ratios are 0..1; normalize to percent. */
    static Float ratioToPercent(Float v) {
        if (v == null) return null;
        return v <= 1.5f ? v * 100f : v;
    }

    static long parseEpochMs(String s) {
        if (s == null) return 0L;
        try {
            double d = Double.parseDouble(s.trim());
            if (d > 1e12) return (long) d;
            if (d > 1e9) return (long) (d * 1000);
            return 0L;
        } catch (Throwable ignored) {}
        try { return java.time.Instant.parse(s.trim()).toEpochMilli(); } catch (Throwable ignored) {}
        try { return java.time.OffsetDateTime.parse(s.trim()).toInstant().toEpochMilli(); } catch (Throwable ignored) {}
        // v7.1.30: Open-Meteo sunrise/sunset are offset-less local
        // times (timezone=Asia/Shanghai in request); parse as such
        // so saved-city day/night injection can use them.
        try {
            return java.time.LocalDateTime.parse(s.trim())
                    .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .toInstant().toEpochMilli();
        } catch (Throwable ignored) {}
        return 0L;
    }
}
