package com.dada.appleweather;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Samsung daemonapp side: hook Weather constructors, after construction rewrite
 * condition fields from Apple snapshot. Alerts/AQI stay Samsung native
 * (v1.5: QWeather removed, pure Apple source for temp/hourly/daily).
 * Stale snapshot or any exception: leave original object untouched (fallback).
 * v1 logs original iconNum/weatherText/temp samples to verify mappings on device.
 */
final class SamsungHook {
    private static final java.util.Set<Object> DONE =
            Collections.newSetFromMap(new WeakHashMap<Object, Boolean>());
    private static volatile long lastSampleLogMs = 0;
    private static volatile ClassLoader loader;
    private static volatile String pushedPayload;
    private static volatile boolean receiverRegistered;
    private static volatile JSONObject bridgedCache;
    private static volatile android.os.FileObserver bridgeObserver;
    private static volatile boolean legacyCleaned;
    private static volatile String lastCurrentCity;
    // v7.1.32: last page actually viewed (detail state), so saved-city
    // AQI/moon detail pages stop showing current-city clones.
    private static volatile String lastViewedCity;
    // v7.1.34: city actually on screen (DetailRenderer ViewPager2
    // authoritative, touch/resume scan fallback), detail URL carries
    // no coords and same cityId for every city.
    private static volatile String visibleCity;
    private static volatile Boolean visibleIsCurrent;
    private static volatile String visibleCityKey;
    private static final java.util.Map<String, double[]> CITY_COORDS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile String lastAlertsHash = "";
    private static volatile int footerDescResId = 0;
    private static volatile long lastRefreshReqMs = 0;
    private static volatile long lastRemoteArchiveFetchMs = 0;
    // v7.1.35: file-stat memoization to eliminate UI-thread disk I/O
    private static final class CachedJson {
        final long mtime;
        final long len;
        final JSONObject obj;
        CachedJson(long m, long l, JSONObject o) { mtime = m; len = l; obj = o; }
    }
    private static final java.util.Map<String, CachedJson> JSON_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile long cachedSnapMtime = -1;
    private static volatile long cachedSnapLen = -1;
    private static volatile long cachedSnapCheckMs = 0;
    private static volatile long lastSnapLogMs = 0;
    private static final java.util.regex.Pattern PAT_AQI_PAREN =
            java.util.regex.Pattern.compile(
                    "(优|良|轻度污染|中度污染|重度污染|严重污染)[（(](\\d+)[）)]");
    private static final java.util.regex.Pattern PAT_EARLY_MORNING =
            java.util.regex.Pattern.compile("上午([1-5]|12)(时|:)");
    private static final java.util.regex.Pattern PAT_UPDATED_TIME =
            java.util.regex.Pattern.compile(
                    "(已更新\\s*)\\d{1,2}/\\d{1,2}\\s*"
                    + "(上午|下午|凌晨|晚上)?\\s*\\d{1,2}:\\d{2}");
    private static final java.util.regex.Pattern PAT_WIND_GRADE =
            java.util.regex.Pattern.compile("^(无风|微风|\\d+(?:-\\d+)?级)$");
    // v7.1.19 pull-refresh footer fix: manual pull must (a) always wake
    // Hello (no 60s age/throttle gate), (b) advance the 已更新 footer
    // when the fresh snapshot lands, even though Samsung's own refresh
    // already finished and will not rebind. Footer TextViews are
    // captured on setText and rewritten in place on snapshot arrival.
    private static final java.util.Set<android.widget.TextView> FOOTER_VIEWS =
            Collections.newSetFromMap(
                    new WeakHashMap<android.widget.TextView, Boolean>());
    private static volatile long manualPullAtMs = 0;
    private static volatile boolean footerUpdating = false;

    private static void requestRefresh(Context ctx) {
        requestRefresh(ctx, false);
    }

    private static void requestRefresh(Context ctx, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastRefreshReqMs < 60_000L) return;
        lastRefreshReqMs = now;
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(),
                    "refresh_trigger");
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
                o.write(String.valueOf(now).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
            }
            Util.log("samsung refresh trigger written");
        } catch (Throwable t) {
            Util.log("samsung refresh trigger failed: " + t);
        }
    }

    private SamsungHook() {}

    static void install(ClassLoader cl) {
        loader = cl;
        try {
            Class<?> cls = Class.forName(
                    "com.samsung.android.weather.domain.entity.weather.Weather", false, cl);
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try { inject(param.thisObject); }
                    catch (Throwable t) { Util.log("samsung inject failed, fallback: " + t); }
                }
            });
            Util.log("SamsungHook installed");
        } catch (Throwable t) {
            Util.log("SamsungHook install failed: " + t);
        }
        installRegionHook(cl);
        installDetailHook(cl);
        installWebHook();
        installLabelHook();
        installLocationsHook(cl);
        installManualRefreshHook(cl);
        installFooterViewHook();
        installFloatingToolbarHook(cl);
        installVisibilityPhraseHook(cl);
        installWindPhraseHook(cl);
        installBriefWeatherHook(cl);
        installVisibleCityHook(cl);
        // v7.0 (user 2026-12-24): all custom UI removed, Samsung native UI restored.
        // No redirect hook: system weather opens Samsung UI; only Apple-source
        // data injection (Weather/detail/H5) remains.
    }

    // v7.1.28 (user 2026-12-25): location label follows scroll as a
    // floating pill (DetailFloatingToolbarLayout, STYLE_FLOATING=1)
    // overlaying daily rows. Hide the location chip (lyt_toolbar:
    // pin icon + city name) whenever the toolbar switches to floating
    // style; restore it in fixed style at the top. Menu/bottom bar
    // untouched. updateToolbarStyle is the final style applier (the
    // toFloating/toFixed calls post it async), so hook that.
    private static void installFloatingToolbarHook(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.sec.android.daemonapp.feature.detail.view"
                            + ".DetailFloatingToolbarLayout", false, cl);
            java.lang.reflect.Method m = cls.getDeclaredMethod(
                    "updateToolbarStyle", int.class, boolean.class);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        int style = ((Number) p.args[0]).intValue();
                        android.view.View root =
                                (android.view.View) p.thisObject;
                        android.view.View chip = findChip(root);
                        if (chip == null) return;
                        if (style == 1) {
                            chip.setVisibility(android.view.View.GONE);
                            // drop the now-empty pill background
                            try {
                                java.lang.reflect.Method bg =
                                        findMethod(root.getClass(),
                                                "showFloatingItemBackground",
                                                boolean.class, boolean.class);
                                if (bg != null) {
                                    bg.setAccessible(true);
                                    bg.invoke(root, false, false);
                                }
                            } catch (Throwable ignored) {}
                            Util.log("samsung floating location chip hidden");
                        } else {
                            chip.setVisibility(android.view.View.VISIBLE);
                        }
                    } catch (Throwable t) {
                        Util.log("samsung floating chip failed: " + t);
                    }
                }
            });
            Util.log("SamsungHook floating toolbar installed");
        } catch (Throwable t) {
            Util.log("SamsungHook floating toolbar install failed: " + t);
        }
    }

    private static java.lang.reflect.Method findMethod(Class<?> c,
            String name, Class<?>... types) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { return k.getDeclaredMethod(name, types); }
            catch (Throwable ignored) {}
        }
        return null;
    }

    private static android.view.View findChip(android.view.View root) {
        try {
            int id = root.getResources().getIdentifier(
                    "lyt_toolbar", "id",
                    root.getContext().getPackageName());
            if (id != 0) {
                android.view.View v = root.findViewById(id);
                if (v != null) return v;
            }
        } catch (Throwable ignored) {}
        return findChipByName(root);
    }

    private static android.view.View findChipByName(android.view.View v) {
        try {
            if (v.getId() != android.view.View.NO_ID
                    && "lyt_toolbar".equals(v.getResources()
                            .getResourceEntryName(v.getId()))) {
                return v;
            }
        } catch (Throwable ignored) {}
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.view.View r = findChipByName(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    // v1.7 detail page (bug 2026-12-24: main -14 Apple, detail -17 native).
    // Detail top info is built into DetailTopInfoState (classes3.dex,
    // fields currentTemp/currentTempInt/feelsLikeTemp/maxTemp/minTemp,
    // locationInfoState subclass LocationOn = current-location entry),
    // a path that does not reuse the injected Weather object. Rewrite
    // its temp strings format-preserving, current-location only.

    private static double[] lookupCityCoords(String city) {
        if (city == null || city.isEmpty()) return null;
        return CITY_COORDS.get(city);
    }

    // v7.1.35: deterministic on-screen city via DetailRenderer
    // ViewPager2 current item -> DetailViewPagerAdapter.getItemStates()
    // -> DetailItemState (key, isCurrentLocation, cityName). Survives
    // scrolling down to tiles, fast swipes, and fold/unfold switches.
    // Keeps touch/resume view scan as secondary fallback only.
    private static void syncVisibleFromRenderer(Object renderer) {
        if (renderer == null) return;
        try {
            Object binding = Util.get(renderer, "binding");
            if (binding == null) return;
            Object vp = Util.get(binding, "vpContent");
            if (vp == null) return;
            int idx = ((Number) vp.getClass().getMethod("getCurrentItem")
                    .invoke(vp)).intValue();
            Object adapter = vp.getClass().getMethod("getAdapter").invoke(vp);
            if (adapter == null) return;
            List<Object> states = null;
            try {
                states = Util.asList(adapter.getClass()
                        .getMethod("getItemStates").invoke(adapter));
            } catch (Throwable ignored) {}
            if (states == null) states = Util.asList(Util.get(adapter, "pagers"));
            if (states == null || idx < 0 || idx >= states.size()) return;
            Object item = states.get(idx);
            if (item == null) return;
            String key = Util.asString(Util.get(item, "key"));
            boolean isCur = Boolean.TRUE.equals(Util.get(item, "isCurrentLocation"))
                    || (key != null && key.contains("current"));
            Object top = Util.get(item, "topInfoState");
            Object loc = top == null ? null : Util.get(top, "locationInfoState");
            String cname = loc == null ? null : Util.asString(Util.get(loc, "cityName"));
            boolean changed = !java.util.Objects.equals(visibleCity, cname)
                    || !java.util.Objects.equals(visibleIsCurrent, isCur)
                    || !java.util.Objects.equals(visibleCityKey, key);
            if (cname != null && !cname.isEmpty()) visibleCity = cname;
            visibleIsCurrent = isCur;
            if (key != null && !key.isEmpty()) visibleCityKey = key;
            if (isCur && cname != null && !cname.isEmpty()) lastCurrentCity = cname;
            if (changed) {
                Util.log("samsung visiblePager idx=" + idx + " city=" + visibleCity
                        + " isCurrent=" + isCur + " key=" + key);
            }
        } catch (Throwable t) {
            Util.log("samsung visiblePager sync failed: " + t);
        }
    }

    private static void installVisibleCityHook(ClassLoader cl) {
        try {
            Class<?> rendererCls = Class.forName(
                    "com.sec.android.daemonapp.feature.detail.fragment.DetailRenderer",
                    false, cl);
            XC_MethodHook syncHook = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    syncVisibleFromRenderer(p.thisObject);
                }
            };
            int n = 0;
            for (String mn : new String[]{
                    "updatePagerIndicatorSelectedIndex",
                    "updatePagerIndicatorDotViews",
                    "onViewCreated",
                    "scrollVpToLocation"}) {
                try {
                    n += XposedBridge.hookAllMethods(rendererCls, mn, syncHook).size();
                } catch (Throwable ignored) {}
            }
            Util.log("SamsungHook DetailRenderer visible city installed methods=" + n);
        } catch (Throwable t) {
            Util.log("SamsungHook DetailRenderer visible city failed: " + t);
        }
        // Fold / unfold & resume re-sync on DetailFragment
        try {
            Class<?> fragCls = Class.forName(
                    "com.sec.android.daemonapp.feature.detail.fragment.DetailFragment",
                    false, cl);
            XC_MethodHook fragHook = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        final Object frag = p.thisObject;
                        Object view = frag.getClass().getMethod("getView").invoke(frag);
                        Runnable r = () -> {
                            try {
                                Object ren = frag.getClass()
                                        .getDeclaredMethod("getRenderer").invoke(frag);
                                syncVisibleFromRenderer(ren);
                            } catch (Throwable ignored) {}
                        };
                        if (view instanceof android.view.View) {
                            ((android.view.View) view).postDelayed(r, 350);
                        } else {
                            r.run();
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(fragCls, "onConfigurationChanged", fragHook);
            XposedBridge.hookAllMethods(fragCls, "onResume", fragHook);
            Util.log("SamsungHook DetailFragment config/resume sync installed");
        } catch (Throwable t) {
            Util.log("SamsungHook DetailFragment sync failed: " + t);
        }
        try {
            XC_MethodHook touch = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (visibleIsCurrent != null) return;
                        android.view.MotionEvent ev =
                                (android.view.MotionEvent) p.args[0];
                        if (ev.getActionMasked()
                                != android.view.MotionEvent.ACTION_UP) return;
                        final android.app.Activity a =
                                (android.app.Activity) p.thisObject;
                        if (!a.getPackageName().contains("daemonapp")) return;
                        if (a.getClass().getName().contains("WebView")) return;
                        a.getWindow().getDecorView().postDelayed(
                                () -> scanVisibleCity(a), 650);
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(android.app.Activity.class,
                    "dispatchTouchEvent", touch);
            XposedBridge.hookAllMethods(android.app.Activity.class,
                    "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (visibleIsCurrent != null) return;
                        final android.app.Activity a =
                                (android.app.Activity) p.thisObject;
                        if (!a.getPackageName().contains("daemonapp")) return;
                        if (a.getClass().getName().contains("WebView")) return;
                        a.getWindow().getDecorView().postDelayed(
                                () -> scanVisibleCity(a), 900);
                    } catch (Throwable ignored) {}
                }
            });
            Util.log("SamsungHook visible city fallback installed");
        } catch (Throwable t) {
            Util.log("SamsungHook visible city install failed: " + t);
        }
    }

    private static void scanVisibleCity(android.app.Activity a) {
        try {
            android.view.View root = a.getWindow().getDecorView();
            int sw = root.getWidth();
            String[] best = new String[1];
            float[] bestScore = new float[]{-1};
            scanCityViews(root, sw, best, bestScore);
            if (best[0] != null && !best[0].equals(visibleCity)) {
                visibleCity = best[0];
                Util.log("samsung visibleCity=" + visibleCity);
            }
        } catch (Throwable t) {
            Util.log("samsung visibleCity scan failed: " + t);
        }
    }

    private static void scanCityViews(android.view.View v, int sw,
                                      String[] best, float[] bestScore) {
        try {
            if (v instanceof android.widget.TextView && v.isShown()) {
                CharSequence cs = ((android.widget.TextView) v).getText();
                if (cs != null) {
                    String t = cs.toString().trim();
                    java.util.Set<String> known =
                            new java.util.HashSet<>(CITY_COORDS.keySet());
                    if (lastCurrentCity != null) known.add(lastCurrentCity);
                    if (known.contains(t)) {
                        android.graphics.Rect r = new android.graphics.Rect();
                        if (v.getGlobalVisibleRect(r) && r.width() > 40
                                && r.left >= 0 && r.right <= sw + 4
                                && r.top < 700) {
                            float score = ((android.widget.TextView) v)
                                    .getTextSize() * 1000 - r.top;
                            if (score > bestScore[0]) {
                                bestScore[0] = score; best[0] = t;
                            }
                        }
                    }
                }
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++)
                    scanCityViews(g.getChildAt(i), sw, best, bestScore);
            }
        } catch (Throwable ignored) {}
    }

    private static void installDetailHook(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.samsung.android.weather.ui.detail.state.DetailTopInfoState",
                    false, cl);
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try { injectDetail(param.thisObject); }
                    catch (Throwable t) { Util.log("samsung detail inject failed: " + t); }
                }
            });
            Util.log("SamsungHook detail installed");
        } catch (Throwable t) {
            Util.log("SamsungHook detail install failed: " + t);
        }
    }

    // v7.1 (user 2026-12-24): learn OneUI X Weather.kt setProvider():
    // hook WeatherRegion country-code methods and rewrite arg0.
    // OneUI X rewrites to "CN" (China Weather); we rewrite to "HK" so
    // getActiveCp returns TWC (global) instead of BW (BestWeather/
    // zuimeitianqi H5 with news feed). Detail page should become the
    // global native/TWC page with no 大家都在看 feed. Apple-source
    // injection hooks Weather entity constructors, provider-agnostic.
    // Rollback: remove this hook (v7.0.2 backup kept).
    private static void installRegionHook(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName(
                    "com.samsung.android.weather.domain.WeatherRegion", false, cl);
            XC_MethodHook rewrite = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof String) {
                        param.args[0] = "HK";
                    }
                }
            };
            String[][] sigs = {
                {"getActiveCp", "java.lang.String", "int"},
                {"isChina", "java.lang.String"},
                {"isGlobal", "java.lang.String", "int"},
                {"isJapan", "java.lang.String"},
                {"isKorea", "java.lang.String"},
            };
            int n = 0;
            for (String[] s : sigs) {
                try {
                    Class<?>[] types = new Class<?>[s.length - 1];
                    for (int i = 1; i < s.length; i++) {
                        types[i - 1] = "int".equals(s[i]) ? int.class
                                : Class.forName(s[i], false, cl);
                    }
                    XposedBridge.hookMethod(
                            cls.getDeclaredMethod(s[0], types), rewrite);
                    n++;
                } catch (Throwable t) {
                    Util.log("samsung region hook " + s[0] + " failed: " + t);
                }
            }
            // v7.1.14: GetForecastSourceImpl.invoke uses no-arg
            // isChina()/isKorea()/isJapan() — unhooked, footer stayed
            // BW 最美天气. Force global.
            for (String m : new String[]{"isChina", "isKorea", "isJapan"}) {
                try {
                    XposedBridge.hookMethod(cls.getDeclaredMethod(m),
                            new XC_MethodHook() {
                                @Override protected void afterHookedMethod(
                                        MethodHookParam p) { p.setResult(false); }
                            });
                } catch (Throwable ignored) {}
            }
            try {
                XposedBridge.hookMethod(cls.getDeclaredMethod("isGlobal"),
                        new XC_MethodHook() {
                            @Override protected void afterHookedMethod(
                                    MethodHookParam p) { p.setResult(true); }
                        });
            } catch (Throwable ignored) {}
            // ForecastSource icon Image/Remote (BW logo w/ baked text)
            // -> Text(description) so footer renders 三星天气 text.
            try {
                Class<?> fs = Class.forName(
                        "com.samsung.android.weather.domain.entity.forecast.ForecastSource",
                        false, cl);
                final Class<?> textCls = Class.forName(
                        "com.samsung.android.weather.domain.entity.forecast.ForecastSource$Icon$Text",
                        false, cl);
                XposedBridge.hookAllConstructors(fs, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object d = Util.get(p.thisObject, "description");
                            int res = d instanceof Number
                                    ? ((Number) d).intValue() : 0x7f130050;
                            footerDescResId = res;
                            Object icon = textCls.getConstructor(int.class)
                                    .newInstance(res);
                            Util.set(p.thisObject, "icon", icon);
                        } catch (Throwable t) {
                            Util.log("samsung footer icon text failed: " + t);
                        }
                    }
                });
            } catch (Throwable t) {
                Util.log("samsung forecastsource hook failed: " + t);
            }
            Util.log("SamsungHook region HK installed methods=" + n);
        } catch (Throwable t) {
            Util.log("SamsungHook region install failed: " + t);
        }
        // v7.1.1: ForecastProviderManagerImpl.getDeviceCpType() lets
        // remote-config cpType (server-pushed BW for CN) override
        // getActiveCp, so HK rewrite alone still fetched BW/zuimei
        // (verified 18:29 web detail url zuimeitianqi). Force the
        // active provider info to TWC at both entry points.
        try {
            Class<?> mgr = Class.forName(
                    "com.samsung.android.weather.forecast.ForecastProviderManagerImpl",
                    false, cl);
            XC_MethodHook forceTwc = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object twc = param.thisObject.getClass()
                                .getMethod("getInfo", String.class)
                                .invoke(param.thisObject, "TWC");
                        if (twc != null) {
                            param.setResult(twc);
                            Util.log("samsung provider forced TWC via "
                                    + param.method.getName());
                        }
                    } catch (Throwable t) {
                        Util.log("samsung force TWC failed: " + t);
                    }
                }
            };
            XposedBridge.hookMethod(mgr.getDeclaredMethod("getDeviceCpType"), forceTwc);
            XposedBridge.hookMethod(mgr.getDeclaredMethod("getActive"), forceTwc);
            Util.log("SamsungHook provider TWC installed");
            // v7.1.5 (user): footer still showed 最美天气 — that label
            // is BwProviderInfo.displayName, not Weather.providerName.
            // Force every CP display name to 三星天气, logo cleared.
            XC_MethodHook label = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    param.setResult("三星天气");
                }
            };
            XC_MethodHook noLogo = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    param.setResult("");
                }
            };
            for (String cn : new String[]{
                    "com.samsung.android.weather.forecast.profile.BwProviderInfo",
                    "com.samsung.android.weather.forecast.profile.HuaProviderInfo",
                    "com.samsung.android.weather.forecast.profile.TwcProviderInfo"}) {
                try {
                    Class<?> pc = Class.forName(cn, false, cl);
                    try {
                        XposedBridge.hookMethod(
                                pc.getDeclaredMethod("getDisplayName"), label);
                    } catch (Throwable ignored) {}
                    try {
                        XposedBridge.hookMethod(
                                pc.getDeclaredMethod("getLogoUrl"), noLogo);
                    } catch (Throwable ignored) {}
                    // footer label/logo chosen by isBestWeather()
                    try {
                        XposedBridge.hookMethod(
                                pc.getDeclaredMethod("isBestWeather"),
                                new XC_MethodHook() {
                                    @Override protected void afterHookedMethod(
                                            MethodHookParam param) {
                                        param.setResult(false);
                                    }
                                });
                    } catch (Throwable ignored) {}
                } catch (Throwable t) {
                    Util.log("samsung cp label hook " + cn + " failed: " + t);
                }
            }
            // footer label comes from cached RemoteConfig display names
            try {
                Class<?> rc = Class.forName(
                        "com.samsung.android.weather.domain.entity.profile.RemoteConfig", false,
                        cl);
                XC_MethodHook samsung = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(
                            MethodHookParam param) {
                        param.setResult("三星天气");
                    }
                };
                for (String m : new String[]{"getDisplayLocalFullName",
                        "getDisplayLocalShortName",
                        "getDisplayEnglishFullName",
                        "getDisplayEnglishShortName"}) {
                    try {
                        XposedBridge.hookMethod(rc.getDeclaredMethod(m), samsung);
                    } catch (Throwable ignored) {}
                }
                for (String m : new String[]{"getLogoColorsUrl",
                        "getLogoMonoUrl", "getLogoWithTextColorsUrl",
                        "getLogoWithTextMonoUrl"}) {
                    try {
                        XposedBridge.hookMethod(rc.getDeclaredMethod(m), noLogo);
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                Util.log("SamsungHook remoteconfig label failed " + t);
            }
            Util.log("SamsungHook cp label 三星天气 installed");
        } catch (Throwable t) {
            Util.log("SamsungHook provider TWC install failed: " + t);
        }
    }

    // v7.1.7 (user): footer label still 最美天气 despite CP
    // displayName hook (label comes from cached state/resource).
    // Replace at TextView level in daemonapp only.
    private static void installLabelHook() {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length > 0
                                && param.args[0] instanceof CharSequence) {
                            String s = param.args[0].toString();
                            if (s.indexOf('最') < 0 && s.indexOf('微') < 0
                                    && s.indexOf('(') < 0 && s.indexOf('（') < 0) {
                                return;
                            }
                            String out = s;
                            if (out.contains("最美天气")) {
                                out = out.replace("最美天气", "三星天气");
                            }
                            // v7.1.16 AQI tile "(17 微克/立方米)" parens
                            if (out.contains("微克/立方米")) {
                                out = out.replace("(", "").replace(")", "")
                                        .replace("（", "").replace("）", "");
                            }
                            // v7.1.18 AQI tile "优(35)" parens (self-check
                            // 2026-12-24 21:12): drop parens, keep value.
                            if (out.indexOf('(') >= 0 || out.indexOf('（') >= 0) {
                                out = PAT_AQI_PAREN.matcher(out)
                                        .replaceAll("$1 $2");
                            }
                            if (!out.equals(s)) param.args[0] = out;
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(android.widget.TextView.class,
                    "setText", hook);
            // Compose footer reads label from string resources
            XC_MethodHook resHook = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length > 0
                                && param.args[0] instanceof Number
                                && (((Number) param.args[0]).intValue()
                                        == footerDescResId
                                    || ((Number) param.args[0]).intValue()
                                        == 0x7f130050
                                    || ((Number) param.args[0]).intValue()
                                        == 0x7f130360)) {
                            param.setResult("三星天气");
                            return;
                        }
                        Object r = param.getResult();
                        if (r instanceof String
                                && ((String) r).contains("最美天气")) {
                            param.setResult(((String) r)
                                    .replace("最美天气", "三星天气"));
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(android.content.res.Resources.class,
                    "getString", resHook);
            XposedBridge.hookAllMethods(android.content.res.Resources.class,
                    "getText", resHook);
            Util.log("SamsungHook label text installed");
        } catch (Throwable t) {
            Util.log("SamsungHook label text failed: " + t);
        }
    }

    // v7.1.10 (user): footer 已更新 stuck at old BW time and label
    // 最美天气. Footer state is LocationsEntity: locations[].updatedTime
    // (Instant, from DB) + forecastSource.description (string res id).
    // Mutate both: current location updatedTime = Apple snapshot
    // fetchedAt (advances every refresh), description = app label res.
    private static void installLocationsHook(ClassLoader cl) {
        try {
            Class<?> le = Class.forName(
                    "com.samsung.android.weather.domain.entity.locations.LocationsEntity",
                    false, cl);
            XposedBridge.hookAllConstructors(le, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        JSONObject snap = freshSnapshot();
                        long fetchedAt = snap == null ? 0
                                : snap.optLong("updatedAtMs", 0);
                        Object locs = Util.get(param.thisObject, "locations");
                        if (fetchedAt > 0 && locs instanceof List) {
                            for (Object loc : (List<?>) locs) {
                                Object cur = Util.get(loc, "isCurrentLocation");
                                if (Boolean.TRUE.equals(cur)) {
                                    Util.set(loc, "updatedTime",
                                            java.time.Instant.ofEpochMilli(fetchedAt));
                                    Util.log("samsung footer updatedTime synced fetchedAt="
                                            + fetchedAt);
                                }
                            }
                        }
                        Object fs = Util.get(param.thisObject, "forecastSource");
                        if (fs != null) {
                            Object d = Util.get(fs, "description");
                            if (d instanceof Number) {
                                footerDescResId = ((Number) d).intValue();
                            }
                            Object icon = Util.get(fs, "icon");
                            if (icon != null) {
                                Util.set(icon, "url", "");
                                Util.log("samsung footer icon cleared desc="
                                        + footerDescResId + " icon="
                                        + icon.getClass().getSimpleName());
                            }
                        }
                    } catch (Throwable t) {
                        Util.log("samsung locations footer failed: " + t);
                    }
                }
            });
            Util.log("SamsungHook locations footer installed");
        } catch (Throwable t) {
            Util.log("SamsungHook locations footer install failed: " + t);
        }
    }

    private static String fmtLike(String orig, double v) {
        int r = (int) Math.round(v);
        if (orig == null || orig.isEmpty()) return String.valueOf(r);
        return orig.replaceFirst("-?\\d+(\\.\\d+)?", String.valueOf(r));
    }

    private static JSONObject freshSnapshot() {
        Context ctx = Util.currentContext();
        if (ctx == null) return null;
        return usableSnapshot(ctx);
    }

    private static JSONObject cachedSnapshot() {
        Context ctx = Util.currentContext();
        if (ctx == null) return null;
        JSONObject snap = readSnapshot(ctx);
        if (snap == null) return null;
        JSONObject cur = snap.optJSONObject("current");
        return (cur != null && cur.has("tempC")) ? snap : null;
    }

    private static boolean isOffline(Context ctx) {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) ctx.getSystemService(
                            Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            android.net.Network nw = cm.getActiveNetwork();
            if (nw == null) return true;
            android.net.NetworkCapabilities nc = cm.getNetworkCapabilities(nw);
            return nc == null || !nc.hasCapability(
                    android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static JSONObject usableSnapshot(Context ctx) {
        JSONObject snap = readSnapshot(ctx);
        if (snap == null) return null;
        long age = System.currentTimeMillis() - snap.optLong("updatedAtMs", 0);
        long ttl = isOffline(ctx) ? 12L * 3600L * 1000L : Util.SNAPSHOT_TTL_MS;
        if (age < 0 || age > ttl) return null;
        JSONObject cur = snap.optJSONObject("current");
        return (cur != null && cur.has("tempC")) ? snap : null;
    }

    private static int aqiCategory(double aqi) {
        if (aqi <= 50) return 1;
        if (aqi <= 100) return 2;
        if (aqi <= 150) return 3;
        if (aqi <= 200) return 4;
        if (aqi <= 300) return 5;
        return 6;
    }

    private static String aqiLabel(double aqi) {
        if (aqi <= 50) return "优";
        if (aqi <= 100) return "良";
        if (aqi <= 150) return "轻度污染";
        if (aqi <= 200) return "中度污染";
        if (aqi <= 300) return "重度污染";
        return "严重污染";
    }

    private static String uvLabel(double uv) {
        if (uv <= 2) return "最弱";
        if (uv <= 5) return "弱";
        if (uv <= 7) return "中等";
        if (uv <= 10) return "强";
        return "极强";
    }

    private static String windGradeText(double kmh) {
        int lv = windLevel(Math.max(0, kmh));
        return lv <= 2 ? "微风" : lv + "级";
    }

    // v7.1.25: snapshot daily is in location timezone (UTC+6
    // +06); at 01:37 Shanghai daily[0] is still yesterday (+06).
    // Homepage top high/low used daily[0] (-8/-17) while the
    // \u4eca\u5929 row showed daily[1] (-12/-18): same screen, two
    // different days. Pick the entry matching the system date.
    // v7.1.30: one date key for every daily consumer. Snapshot
    // daily times carry +06 (local) offsets, so substring(0,10)
    // can be yesterday in Shanghai; homepage picked Apple today
    // (-13/-18) while 15-day list/detail missed the match and
    // fell back to Open-Meteo (-12/-18). Parse epoch, key by
    // Shanghai date everywhere.
    private static String dailyDateKey(JSONObject d) {
        if (d == null) return "";
        String t = d.optString("time", "");
        long ep = Util.parseEpochMs(t);
        if (ep > 0) {
            return java.time.Instant.ofEpochMilli(ep)
                    .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .toLocalDate().toString();
        }
        return t.length() >= 10 ? t.substring(0, 10) : "";
    }

    private static JSONObject todayDaily(JSONArray daily) {
        if (daily == null || daily.length() == 0) return null;
        String today = java.time.LocalDate.now(
                java.time.ZoneId.of("Asia/Shanghai")).toString();
        for (int i = 0; i < daily.length(); i++) {
            JSONObject d = daily.optJSONObject(i);
            if (d != null && dailyDateKey(d).equals(today)) return d;
        }
        return daily.optJSONObject(0);
    }


    // v7.1.29: Apple icon + sunrise/sunset drive Samsung icon/text/
    // day-night. Native Samsung kept 多云 + night background at noon
    // (server isDayOrNight preset sticks: isDay() only recomputes
    // when ==3), while Apple said clear, sunrise 09:20 sunset 18:13
    // Shanghai. iconNum table from IconProvider decompile:
    // 0 sunny 1 clear 2 partly 3 partly-night 4 cloudy 5 fog 6 rain
    // 9 thunder 13 snow 23 mostly-sunny 24 mostly-clear 25 mostly-cloudy.
    private static long[] sunTimes(JSONArray daily, long epochMs) {
        if (daily == null) return null;
        long[] best = null; long bd = Long.MAX_VALUE;
        for (int i = 0; i < daily.length(); i++) {
            JSONObject d = daily.optJSONObject(i);
            if (d == null) continue;
            long rise = Util.parseEpochMs(d.optString("sunrise", null));
            long set = Util.parseEpochMs(d.optString("sunset", null));
            if (rise <= 0 || set <= rise) continue;
            long mid = (rise + set) / 2;
            long diff = Math.abs(mid - epochMs);
            if (diff < bd) { bd = diff; best = new long[]{rise, set}; }
        }
        return best;
    }

    private static boolean appleIsDay(JSONArray daily, long epochMs,
                                      String icon) {
        long[] st = sunTimes(daily, epochMs);
        if (st != null) return epochMs >= st[0] && epochMs <= st[1];
        if (icon != null && icon.contains("night")) return false;
        int h = java.time.Instant.ofEpochMilli(epochMs)
                .atZone(java.time.ZoneId.of("Asia/Shanghai")).getHour();
        return h >= 7 && h < 19;
    }

    private static int iconNumFor(String icon, double cloud, boolean isDay) {
        String ic = icon == null ? "" : icon.toLowerCase(java.util.Locale.US);
        if (ic.contains("thunder")) return 9;
        if (ic.contains("hail")) return 29;
        if (ic.contains("sleet")) return 28;
        if (ic.contains("snow")) return 13;
        if (ic.contains("rain") || ic.contains("shower")
                || ic.contains("drizzle")) return 6;
        if (ic.contains("fog") || ic.contains("haze")) return 5;
        if (ic.contains("wind")) return 18;
        if (ic.contains("partly")) return isDay ? 2 : 3;
        if (ic.contains("cloud")) {
            if (!Double.isNaN(cloud) && cloud <= 0.5) return isDay ? 25 : 26;
            return 4;
        }
        // clear / sunny / unknown: cloud cover decides
        if (!Double.isNaN(cloud) && cloud > 0.75) return 4;
        if (!Double.isNaN(cloud) && cloud > 0.4) return isDay ? 25 : 26;
        if (!Double.isNaN(cloud) && cloud > 0.15) return isDay ? 23 : 24;
        return isDay ? 0 : 1;
    }

    private static String weatherTextFor(int iconNum) {
        switch (iconNum) {
            case 0: case 1: case 23: case 24: return "晴";
            case 2: case 3: case 25: case 26: return "多云";
            case 4: return "阴";
            case 5: return "雾";
            case 6: case 7: case 8: case 20: return "雨";
            case 9: case 10: case 19: return "雷阵雨";
            case 11: case 12: case 13: case 27: return "雪";
            case 14: case 28: return "雨夹雪";
            case 29: return "冰雹";
            case 18: return "大风";
            case 21: return "沙尘";
            default: return "多云";
        }
    }

    // v7.1.29 feels-like guard: Apple apparentTemperature includes
    // solar gain, so sunny midday -16C air / -10C feels is real.
    // But at night or under heavy cloud wind chill cannot make it
    // warmer than air; clamp those (stale/mismatched icon cases).
    private static double guardedFeels(JSONObject o, JSONArray daily,
                                       long epochMs) {
        double temp = o.optDouble("tempC");
        double feels = o.optDouble("feelsC", temp);
        if (feels <= temp) return feels;
        String icon = o.optString("icon", "");
        double cloud = o.has("cloudCover")
                ? o.optDouble("cloudCover") : Double.NaN;
        if (cloud > 1.5) cloud = cloud / 100.0;
        boolean sunny = appleIsDay(daily, epochMs, icon)
                && (Double.isNaN(cloud) || cloud <= 0.4)
                && !(icon.contains("cloud") && !icon.contains("partly"))
                && !icon.contains("rain")
                && !icon.contains("snow") && !icon.contains("fog");
        return sunny ? feels : temp;
    }

    private static void applyIconDayNight(Object condition, Object timeObj,
                                          JSONObject o, JSONArray daily,
                                          long epochMs) {
        applyIconDayNight(condition, timeObj, o, daily, epochMs, null);
    }

    private static void applyIconDayNight(Object condition, Object timeObj,
                                          JSONObject o, JSONArray daily,
                                          long epochMs, Boolean forceDay) {
        try {
            String icon = o.optString("icon", "");
            double cloud = o.has("cloudCover")
                    ? o.optDouble("cloudCover") : Double.NaN;
            if (cloud > 1.5) cloud = cloud / 100.0;
            boolean isDay = forceDay != null
                    ? forceDay.booleanValue()
                    : appleIsDay(daily, epochMs, icon);
            int iconNum = iconNumFor(icon, cloud, isDay);
            if (condition != null) {
                Util.set(condition, "iconNum", iconNum);
                Util.set(condition, "weatherText", weatherTextFor(iconNum));
            }
            if (timeObj != null) {
                long[] st = sunTimes(daily, epochMs);
                if (st != null) {
                    Util.set(timeObj, "sunRiseTime", st[0]);
                    Util.set(timeObj, "sunSetTime", st[1]);
                }
                Util.set(timeObj, "isDayOrNight", isDay ? 1 : 2);
            }
        } catch (Throwable ignored) {}
    }

    // v7.1.35: enforce Beaufort wind scale ("微风" / "X级") on every
    // Wind object produced by GetWind (tiles + hourly wind bar), so
    // forced TWC/HK global region never leaks "公里/小时" / "km/h" /
    // "m/s" / "mph" or "无信息".
    private static String windGradeFromSpeedUnit(float rawSpeed,
                                                 Object speedUnits) {
        if (Float.isNaN(rawSpeed) || rawSpeed < 0f || rawSpeed >= 998f) {
            return "微风";
        }
        String u = speedUnits == null ? "" : speedUnits.getClass().getSimpleName();
        if ("GRADE".equalsIgnoreCase(u)) {
            int g = Math.round(rawSpeed);
            switch (g) {
                case 0: return "微风";
                case 1: return "3-4级";
                case 2: return "4-5级";
                case 3: return "5-6级";
                case 4: return "6-7级";
                case 5: return "7-8级";
                case 6: return "8-9级";
                case 7: return "9-10级";
                case 8: return "10-11级";
                case 9: return "11-12级";
                default: return windGradeText(rawSpeed);
            }
        }
        double kmh = rawSpeed;
        if ("MS".equalsIgnoreCase(u)) kmh = rawSpeed * 3.6;
        else if ("MPH".equalsIgnoreCase(u)) kmh = rawSpeed * 1.60934;
        return windGradeText(kmh);
    }

    private static void installWindPhraseHook(ClassLoader cl) {
        try {
            Class<?> gw = Class.forName(
                    "com.samsung.android.weather.ui.converter.sub.GetWind",
                    false, cl);
            XposedBridge.hookAllMethods(gw, "invoke", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object res = p.getResult();
                        if (res == null || !res.getClass().getName()
                                .endsWith(".Wind")) return;
                        Object idx = p.args.length > 0 ? p.args[0] : null;
                        Object su = p.args.length > 1 ? p.args[1] : null;
                        String grade = null;
                        if (idx != null) {
                            String desc = Util.asString(Util.get(idx, "description"));
                            if (desc != null && PAT_WIND_GRADE.matcher(desc.trim()).matches()) {
                                grade = desc.trim();
                            }
                        }
                        if (grade == null) {
                            Float spd = Util.asFloat(Util.get(res, "speed"));
                            if (spd == null && idx != null) {
                                spd = Util.asFloat(Util.get(idx, "value"));
                            }
                            grade = spd == null ? "微风"
                                    : windGradeFromSpeedUnit(spd, su);
                        }
                        Util.set(res, "phrase", grade);
                        Util.set(res, "description", grade);
                    } catch (Throwable t) {
                        Util.log("samsung wind phrase hook failed: " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(gw, "toWindSpeedPhrase",
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        if (!(r instanceof String)) return;
                        String s = (String) r;
                        if (PAT_WIND_GRADE.matcher(s.trim()).matches()) return;
                        if (p.args.length >= 3 && p.args[0] instanceof Number) {
                            float f = ((Number) p.args[0]).floatValue();
                            p.setResult(windGradeFromSpeedUnit(f, p.args[2]));
                        }
                    } catch (Throwable ignored) {}
                }
            });
            Util.log("SamsungHook wind grade phrase installed");
        } catch (Throwable t) {
            Util.log("SamsungHook wind grade phrase failed: " + t);
        }
    }

    // v7.1.35: inject BriefWeather (used by city list / map / brief
    // widget paths that bypass full Weather construction).
    private static void installBriefWeatherHook(ClassLoader cl) {
        try {
            Class<?> bw = Class.forName(
                    "com.samsung.android.weather.domain.entity.weather.BriefWeather",
                    false, cl);
            XposedBridge.hookAllConstructors(bw, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { injectBriefWeather(p.thisObject); }
                    catch (Throwable t) {
                        Util.log("samsung brief inject failed: " + t);
                    }
                }
            });
            Util.log("SamsungHook BriefWeather installed");
        } catch (Throwable t) {
            Util.log("SamsungHook BriefWeather install failed: " + t);
        }
    }

    private static void injectBriefWeather(Object brief) {
        if (brief == null) return;
        Context ctx = Util.currentContext();
        if (ctx == null) return;
        Object location = Util.get(brief, "location");
        Object curObs = Util.get(brief, "currentObservation");
        Object cond = curObs == null ? null : Util.get(curObs, "condition");
        if (location == null || cond == null) return;
        String city = Util.asString(Util.get(location, "cityName"));
        String locKey = Util.asString(Util.get(location, "key"));
        String locId = Util.asString(Util.get(location, "id"));
        Float la = Util.asFloat(Util.get(location, "latitude"));
        Float lo = Util.asFloat(Util.get(location, "longitude"));
        double lat = la == null ? Double.NaN : la;
        double lon = lo == null ? Double.NaN : lo;
        boolean isCurrent = (locKey != null && locKey.contains("current"))
                || (locId != null && locId.contains("current"));
        boolean explicitSaved = !isCurrent && (
                (locKey != null && !locKey.isEmpty())
                || (locId != null && !locId.isEmpty()));
        if (!isCurrent && !explicitSaved && city != null
                && city.equals(lastCurrentCity)) {
            isCurrent = true;
        }
        if (isCurrent) {
            JSONObject snap = usableSnapshot(ctx);
            if (snap == null) return;
            JSONObject cur = snap.optJSONObject("current");
            JSONArray daily = snap.optJSONArray("daily");
            if (cur == null || !cur.has("tempC")) return;
            long now = System.currentTimeMillis();
            Util.set(cond, "temp", (float) cur.optDouble("tempC"));
            if (cur.has("feelsC")) {
                Util.set(cond, "feelsLikeTemp",
                        (float) guardedFeels(cur, daily, now));
            }
            applyIconDayNight(cond, Util.get(curObs, "time"), cur, daily, now);
            JSONObject d0 = todayDaily(daily);
            if (d0 != null) {
                if (d0.has("maxC")) Util.set(cond, "maxTemp", (float) d0.optDouble("maxC"));
                if (d0.has("minC")) Util.set(cond, "minTemp", (float) d0.optDouble("minC"));
            }
            long fetchedAt = snap.optLong("updatedAtMs", 0);
            if (fetchedAt > 0) {
                Util.set(location, "updateTime", fetchedAt);
                Object ft = Util.get(curObs, "time");
                if (ft != null) {
                    Util.set(ft, "updateTime", fetchedAt);
                    Util.set(ft, "publishTime", fetchedAt);
                }
            }
            return;
        }
        // saved city BriefWeather -> Open-Meteo
        double[] cc = lookupCityCoords(city);
        if (cc != null) { lat = cc[0]; lon = cc[1]; }
        if (Double.isNaN(lat) || Double.isNaN(lon) || (lat == 0 && lon == 0)) return;
        if (city != null && !city.isEmpty()) CITY_COORDS.put(city, new double[]{lat, lon});
        JSONObject om = readOm(ctx, lat, lon);
        if (om == null) return;
        long now = System.currentTimeMillis();
        JSONObject nearest = null; long bd = Long.MAX_VALUE;
        for (JSONObject o : omHourly(om)) {
            long d = Math.abs(o.optLong("epochMs") - now);
            if (d < bd) { bd = d; nearest = o; }
        }
        if (nearest == null) return;
        String today = java.time.LocalDate.now(
                java.time.ZoneId.of("Asia/Shanghai")).toString();
        JSONObject d0 = omDaily(om, today);
        JSONArray omDailyArr = omDailyAll(om);
        Util.set(cond, "temp", (float) nearest.optDouble("tempC"));
        if (nearest.has("feelsC")) {
            Util.set(cond, "feelsLikeTemp", (float) nearest.optDouble("feelsC"));
        }
        if (d0 != null) {
            if (d0.has("maxC")) Util.set(cond, "maxTemp", (float) d0.optDouble("maxC"));
            if (d0.has("minC")) Util.set(cond, "minTemp", (float) d0.optDouble("minC"));
        }
        applyIconDayNight(cond, Util.get(curObs, "time"),
                iconObjForWcode(nearest.optDouble("wcode", -1)),
                omDailyArr, now);
    }

    // v7.1.31: tile phrase is generated, not stored. Decompiled
    // GetTwcVisibility.getValueUnlimitedPhrase: value >= 16.1 km
    // returns R.string.visibility_unlimited (无限制) regardless of
    // Index.levelText, so setVisibilityTile (v7.1.30) could never
    // work and injecting Apple 40 km guarantees 无限制. Hook the
    // converters and rewrite Visibility.phrase to actual km.
    private static void installVisibilityPhraseHook(ClassLoader cl) {
        XC_MethodHook hook = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object vis = param.getResult();
                    if (vis == null) return;
                    Float v = Util.asFloat(Util.get(vis, "value"));
                    if (v == null || v <= 0) return;
                    String txt = Math.round(v) + " km";
                    Util.set(vis, "phrase", txt);
                    Util.log("samsung visibility phrase -> " + txt);
                } catch (Throwable t) {
                    Util.log("samsung visibility phrase failed: " + t);
                }
            }
        };
        for (String cn : new String[]{
                "com.samsung.android.weather.ui.converter.sub.GetTwcVisibility",
                "com.samsung.android.weather.ui.converter.sub.GetHuaVisibility",
                "com.samsung.android.weather.ui.converter.sub.GetWniVisibility"}) {
            try {
                Class<?> c = Class.forName(cn, false, cl);
                int n = XposedBridge.hookAllMethods(c, "invoke", hook).size();
                Util.log("SamsungHook visibility phrase " + cn + " methods=" + n);
            } catch (Throwable t) {
                Util.log("SamsungHook visibility phrase " + cn + " failed: " + t);
            }
        }
    }

    // v7.1.30: homepage visibility tile still showed 无限制 with
    // value=40 injected (v7.1.29): Samsung renders the tile from
    // levelText (capped text), not value alone, and a second
    // indexList hangs off currentObservation. Write actual km
    // into every text-bearing field of both lists.
    private static void setVisibilityTile(Object condition,
                                          Object currentObs, double km) {
        String txt = Math.round(km) + " km";
        for (Object holder : new Object[]{condition, currentObs}) {
            List<Object> idxs = holder == null ? null
                    : Util.asList(Util.get(holder, "indexList"));
            if (idxs == null) continue;
            for (Object ix : idxs) {
                if (ix == null) continue;
                Object tp = Util.get(ix, "type");
                int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
                if (t != 24) continue;
                Util.set(ix, "value", (float) km);
                Util.set(ix, "extra", (float) km);
                Util.set(ix, "levelText", txt);
                Util.set(ix, "text", txt);
                Util.set(ix, "valueText", txt);
                Util.set(ix, "unit", "km");
                String ds = Util.asString(Util.get(ix, "description"));
                if (ds == null || ds.contains("无限制")) {
                    Util.set(ix, "description", txt);
                }
            }
        }
    }

    private static void injectDetail(Object state) {
        Object loc = Util.get(state, "locationInfoState");
        String locCls = loc == null ? "" : loc.getClass().getName();
        String city = loc == null ? null : Util.asString(Util.get(loc, "cityName"));
        boolean isCurrent = locCls.endsWith("$LocationOn")
                || (city != null && city.equals(lastCurrentCity));
        if (city != null && !city.isEmpty()) lastViewedCity = city;
        if (!isCurrent) {
            // v7.1.34: saved-city top was native clone (saved-city-A -13 night
            // at 14:06 vs OM -7.2). Inject OM nearest + today range.
            try {
                Context ctx = Util.currentContext();
                double[] cc = lookupCityCoords(city);
                JSONObject om = (ctx == null || cc == null) ? null
                        : readOm(ctx, cc[0], cc[1]);
                if (om != null) {
                    long now = System.currentTimeMillis();
                    JSONObject nearest = null; long bd = Long.MAX_VALUE;
                    for (JSONObject o : omHourly(om)) {
                        long d = Math.abs(o.optLong("epochMs") - now);
                        if (d < bd) { bd = d; nearest = o; }
                    }
                    String today = java.time.LocalDate.now(
                            java.time.ZoneId.of("Asia/Shanghai")).toString();
                    JSONObject d0 = omDaily(om, today);
                    if (nearest != null) {
                        double tc = nearest.optDouble("tempC");
                        Util.set(state, "currentTemp", fmtLike(
                                Util.asString(Util.get(state, "currentTemp")), tc));
                        Util.set(state, "currentTempInt", (int) Math.round(tc));
                        if (nearest.has("feelsC")) Util.set(state,
                                "feelsLikeTemp", fmtLike(Util.asString(
                                        Util.get(state, "feelsLikeTemp")),
                                        nearest.optDouble("feelsC")));
                    }
                    if (d0 != null) {
                        Util.set(state, "maxTemp", fmtLike(
                                Util.asString(Util.get(state, "maxTemp")),
                                d0.optDouble("maxC")));
                        Util.set(state, "minTemp", fmtLike(
                                Util.asString(Util.get(state, "minTemp")),
                                d0.optDouble("minC")));
                    }
                    Util.log("samsung detail saved injected city=" + city
                            + " tempC=" + (nearest == null ? -999
                                    : nearest.optDouble("tempC")));
                } else {
                    Util.log("samsung detail saved om pending city=" + city);
                }
            } catch (Throwable t) {
                Util.log("samsung detail saved failed city=" + city + ": " + t);
            }
            return;
        }
        JSONObject snap = freshSnapshot();
        if (snap == null) { Util.log("samsung detail: no fresh snapshot, fallback"); return; }
        JSONObject cur = snap.optJSONObject("current");
        JSONArray daily = snap.optJSONArray("daily");
        double tempC = cur.optDouble("tempC");
        Util.set(state, "currentTemp",
                fmtLike(Util.asString(Util.get(state, "currentTemp")), tempC));
        Util.set(state, "currentTempInt", (int) Math.round(tempC));
        if (cur.has("feelsC")) {
            Util.set(state, "feelsLikeTemp",
                    fmtLike(Util.asString(Util.get(state, "feelsLikeTemp")),
                            guardedFeels(cur, daily,
                                    System.currentTimeMillis())));
        }
        // v2.0 (user): Apple daily high/low here too, align with iPhone
        // (supersedes v1.9 keep-native-range).
        if (daily != null && daily.length() > 0) {
            JSONObject d0 = todayDaily(daily);
            if (d0 != null) {
                if (d0.has("maxC")) {
                    Util.set(state, "maxTemp",
                            fmtLike(Util.asString(Util.get(state, "maxTemp")),
                                    d0.optDouble("maxC")));
                }
                if (d0.has("minC")) {
                    Util.set(state, "minTemp",
                            fmtLike(Util.asString(Util.get(state, "minTemp")),
                                    d0.optDouble("minC")));
                }
            }
        }
        Util.log("samsung detail injected apple tempC=" + tempC + " city=" + city);
    }

    // v1.7 provider H5 detail (CN provider zuimeitianqi page with
    // 实况/逐小时 tabs, server-side native temps, e.g. -17C). Hook
    // WebView.loadUrl in daemonapp; for weather H5 urls inject JS that
    // rewrites main temp / high-low range / feels-like in the DOM.
    // Guard: only when page text contains the current-location city
    // name learned from Weather injection, so saved-city pages stay native.
    private static void installWebHook() {
        try {
            XC_MethodHook hook = new XC_MethodHook() {
                // v7.1.2: system-level kill zuimeitianqi — any H5 load
                // to zuimei domains is rewritten to about:blank so the
                // news-feed detail can never render, even from cache.
                // v7.1.4 (user: 预警打不开了): alert taps load the
                // zuimei warn.html linkURL, so blanket block broke
                // alert detail. Allowing warn.html is wrong too:
                // verified 2026-12-24 both captured alert links
                // (大雾黄/道路结冰黄, cityId Z_EXAMPLE_CITYID)
                // server-render Beijing 大风蓝色预警 (fallback city).
                // So warn.html is replaced with a local native-style
                // page built from captured Samsung official alerts
                // (samsung_alerts.json): full available text, no
                // news feed, no wrong-city content. Other zuimei
                // loads stay blocked.
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String url = param.args.length > 0
                                ? Util.asString(param.args[0]) : null;
                        if (url != null && url.toLowerCase(java.util.Locale.US)
                                .contains("zuimeitianqi")) {
                            if (url.contains("warn.html")) {
                                android.webkit.WebView wv =
                                        (android.webkit.WebView) param.thisObject;
                                param.args[0] = alertDetailDataUrl(
                                        wv.getContext(), url);
                                Util.log("samsung alert detail native page");
                            } else {
                                // v7.1.12 (user: 15日/子模块空白):
                                // submodule taps load zuimei pages
                                // (daily/aqi/index...) which we block.
                                // Render local native-style detail from
                                // Apple snapshot instead of blank.
                                android.webkit.WebView wv2 =
                                        (android.webkit.WebView) param.thisObject;
                                param.args[0] = detailDataUrl(
                                        wv2.getContext(), url);
                                Util.log("samsung detail native page url=" + url);
                            }
                        }
                    } catch (Throwable t) {
                        Util.log("samsung zuimei block failed: " + t);
                    }
                }
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        String url = param.args.length > 0
                                ? Util.asString(param.args[0]) : null;
                        if (url == null) return;
                        String u = url.toLowerCase(java.util.Locale.US);
                        if (!u.contains("zuimeitianqi") && !u.contains("weather")) return;
                        final android.webkit.WebView wv =
                                (android.webkit.WebView) param.thisObject;
                        if (url.startsWith("data:")) {
                            wv.postDelayed(() -> {
                                try { wv.clearHistory(); } catch (Throwable ignored) {}
                            }, 300);
                            return;
                        }
                        Util.log("samsung web detail url=" + url);
                        // v3.1 (2026-12-24 08:36 screenshot): H5 for
                        // current location (il=1, cityId=Z_EXAMPLE_CITYID)
                        // intermittently renders 北京市 -1° (provider
                        // fallback; no Beijing in saved cities, only
                        // cityId:current + saved-city). JS city guard
                        // then returns nocity and temp stays Beijing.
                        // il=1 IS the current-location page by URL, so
                        // trust URL over page city name; saved cities
                        // carry il=0 and stay native.
                        final boolean urlCurrent = url.contains("il=1");
                        for (long delay : new long[]{800, 2000, 4000, 8000, 15000,
                                30000, 60000, 90000, 120000}) {
                            wv.postDelayed(() -> injectWebTemps(wv, urlCurrent), delay);
                        }
                    } catch (Throwable t) { Util.log("samsung web hook failed: " + t); }
                }
            };
            XposedBridge.hookAllMethods(android.webkit.WebView.class, "loadUrl", hook);
            // v7.1.16 back black screen: data: page over about:blank
            // history; clear history so back finishes activity, and
            // intercept goBack on data/blank to finish directly.
            try {
                XposedBridge.hookAllMethods(android.webkit.WebView.class,
                        "goBack", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            android.webkit.WebView wv =
                                    (android.webkit.WebView) p.thisObject;
                            String u = wv.getUrl();
                            if (u == null || u.startsWith("data:")
                                    || u.equals("about:blank")) {
                                android.content.Context c = wv.getContext();
                                while (c instanceof android.content.ContextWrapper
                                        && !(c instanceof android.app.Activity)) {
                                    c = ((android.content.ContextWrapper) c)
                                            .getBaseContext();
                                }
                                if (c instanceof android.app.Activity) {
                                    ((android.app.Activity) c).finish();
                                    p.setResult(null);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            try {
                XposedBridge.hookAllMethods(android.webkit.WebView.class,
                        "goBackOrForward", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length > 0 && p.args[0] instanceof Number
                                    && ((Number) p.args[0]).intValue() < 0) {
                                android.webkit.WebView wv =
                                        (android.webkit.WebView) p.thisObject;
                                String u = wv.getUrl();
                                if (u == null || u.startsWith("data:")
                                        || u.equals("about:blank")) {
                                    android.content.Context c = wv.getContext();
                                    while (c instanceof android.content.ContextWrapper
                                            && !(c instanceof android.app.Activity)) {
                                        c = ((android.content.ContextWrapper) c)
                                                .getBaseContext();
                                    }
                                    if (c instanceof android.app.Activity) {
                                        ((android.app.Activity) c).finish();
                                        p.setResult(null);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            // v7.1.17 double-back black: history is about:blank ->
            // data: page, first back退到空白页黑屏, second finishes.
            // Report canGoBack=false on data/blank/loading page so
            // Samsung back handling finishes WebViewActivity on first back.
            try {
                XposedBridge.hookAllMethods(android.webkit.WebView.class,
                        "canGoBack", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            android.webkit.WebView wv =
                                    (android.webkit.WebView) p.thisObject;
                            String u = wv.getUrl();
                            if (u == null || u.startsWith("data:")
                                    || u.equals("about:blank")) {
                                p.setResult(false);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable ignored) {}
            // v7.1.35: Samsung 1.7.30 WebViewActivity uses OnBackPressedCallback
            // (WebViewActivity$registerOnBackPressedCallback$1.handleOnBackPressed),
            // NOT Activity.onBackPressed(). Hook the real callback so pressing
            // back on any local detail/alert page finishes immediately with no
            // black screen.
            ClassLoader wcl = loader != null ? loader
                    : SamsungHook.class.getClassLoader();
            try {
                Class<?> cb = Class.forName(
                        "com.sec.android.daemonapp.app.webview"
                                + ".WebViewActivity$registerOnBackPressedCallback$1",
                        false, wcl);
                XposedBridge.hookAllMethods(cb, "handleOnBackPressed",
                        new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object act = Util.get(p.thisObject, "this$0");
                            if (act instanceof android.app.Activity) {
                                Object wvObj = Util.get(act, "webView");
                                String u = wvObj instanceof android.webkit.WebView
                                        ? ((android.webkit.WebView) wvObj).getUrl()
                                        : null;
                                if (u == null || u.startsWith("data:")
                                        || u.equals("about:blank")) {
                                    ((android.app.Activity) act).finish();
                                    p.setResult(null);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                Util.log("SamsungHook WebViewActivity back callback installed");
            } catch (Throwable t) {
                Util.log("SamsungHook WebViewActivity back callback failed: " + t);
            }
            for (String cn : new String[]{
                    "com.samsung.android.weather.app.webview.WebViewActivity",
                    "com.sec.android.daemonapp.app.webview.WebViewActivity"}) {
                try {
                    Class<?> wa;
                    try {
                        wa = Class.forName(cn, false, wcl);
                    } catch (Throwable t) { continue; }
                    XposedBridge.hookAllMethods(wa, "onBackPressed",
                            new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(
                                MethodHookParam p) {
                            try {
                                ((android.app.Activity) p.thisObject).finish();
                                p.setResult(null);
                            } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}
            }
            Util.log("SamsungHook web installed");
        } catch (Throwable t) {
            Util.log("SamsungHook web install failed: " + t);
        }
    }

    // v7.1.33: parse coords from zuimei detail URL.
    // l=lon+888,lat+888 (verified in map-tab investigation);
    // also accept plain lat=/lon= params. Returns {lat,lon} or null.
    private static double[] parseUrlCoords(String url) {
        try {
            String dec = java.net.URLDecoder.decode(url, "UTF-8");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("[?&]l=(-?[0-9.]+)[,%2C]+(-?[0-9.]+)")
                    .matcher(dec);
            if (m.find()) {
                double a = Double.parseDouble(m.group(1));
                double b = Double.parseDouble(m.group(2));
                if (a > 180) a -= 888;
                if (b > 180) b -= 888;
                // l=lon,lat
                if (Math.abs(b) <= 90 && Math.abs(a) <= 180)
                    return new double[]{b, a};
            }
            java.util.regex.Matcher la = java.util.regex.Pattern
                    .compile("[?&](?:lat|latitude)=(-?[0-9.]+)").matcher(dec);
            java.util.regex.Matcher lo = java.util.regex.Pattern
                    .compile("[?&](?:lon|lng|longitude)=(-?[0-9.]+)")
                    .matcher(dec);
            if (la.find() && lo.find()) {
                double lat = Double.parseDouble(la.group(1));
                double lon = Double.parseDouble(lo.group(1));
                if (lat > 180) lat -= 888;
                if (lon > 180) lon -= 888;
                if (Math.abs(lat) <= 90 && Math.abs(lon) <= 180)
                    return new double[]{lat, lon};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String nearestCity(double lat, double lon) {
        String best = null; double bestD = 4.0; // ~4 degrees gate
        java.util.Map<String, double[]> known =
                new java.util.HashMap<>(CITY_COORDS);
        for (java.util.Map.Entry<String, double[]> e : known.entrySet()) {
            double dLat = e.getValue()[0] - lat;
            double dLon = e.getValue()[1] - lon;
            double d = dLat * dLat + dLon * dLon;
            if (d < bestD) { bestD = d; best = e.getKey(); }
        }
        return best;
    }

    private static JSONObject readJsonCached(java.io.File f) {
        try {
            if (f == null || !f.exists() || f.length() == 0
                    || f.length() > 4_000_000L) return null;
            String path = f.getAbsolutePath();
            long mt = f.lastModified();
            long len = f.length();
            CachedJson c = JSON_CACHE.get(path);
            if (c != null && c.mtime == mt && c.len == len) return c.obj;
            JSONObject obj = new JSONObject(new String(
                    java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            JSON_CACHE.put(path, new CachedJson(mt, len, obj));
            return obj;
        } catch (Throwable t) {
            return null;
        }
    }

    private static JSONObject readSamsungAqi(Context ctx) {
        if (ctx == null) return null;
        return readJsonCached(new java.io.File(ctx.getFilesDir(), "samsung_aqi.json"));
    }

    private static JSONObject nearestOmHour(List<JSONObject> hours, long nowMs) {
        JSONObject best = null;
        long bd = Long.MAX_VALUE;
        if (hours != null) for (JSONObject o : hours) {
            long d = Math.abs(o.optLong("epochMs") - nowMs);
            if (d < bd) { bd = d; best = o; }
        }
        return best;
    }

    private static String fmtPeriodTime(String iso) {
        if (iso == null || iso.length() < 16) return "";
        try {
            int hh = Integer.parseInt(iso.substring(11, 13));
            String mm = iso.substring(14, 16);
            String period = hh < 6 ? "凌晨" : hh < 12 ? "上午"
                    : hh < 18 ? "下午" : "晚上";
            int h12 = hh % 12 == 0 ? 12 : hh % 12;
            return period + h12 + ":" + mm;
        } catch (Throwable ignored) {
            return timePart(iso);
        }
    }

    // v7.1.35: per-section detail pages for BOTH current city (Apple)
    // and saved cities (Open-Meteo + AQ + moon), plus offline cache
    // fallback and radar/map summary.
    private static String detailDataUrl(Context ctx, String url) {
        String kind = "today";
        String ven = "";
        int vi = url.indexOf("cm_ven=");
        if (vi >= 0) {
            ven = url.substring(vi + 7);
            int amp = ven.indexOf('&');
            if (amp >= 0) ven = ven.substring(0, amp);
        }
        switch (ven) {
            case "hourly_forecast": case "current_observation":
                kind = "hourly"; break;
            case "daily_forecast": kind = "daily"; break;
            case "dew_point": kind = "dew"; break;
            case "radar": case "map": kind = "radar"; break;
            case "aqi": case "uv": case "humidity": case "wind":
            case "pressure": case "visibility": case "sun":
            case "moon": case "precip": kind = ven; break;
            default: {
                String[] kinds = {"daily","aqi","uv","humidity","wind",
                        "pressure","visibility","dew","moon","sun",
                        "precip","hourly","radar","map"};
                for (String k : kinds) if (url.contains(k + ".html")
                        || (k.equals("radar") && url.contains("radar"))
                        || (k.equals("map") && url.contains("/map"))) {
                    kind = k.equals("map") ? "radar" : k; break;
                }
            }
        }
        String title;
        switch (kind) {
            case "daily": title = "15日天气预报"; break;
            case "aqi": title = "空气质量"; break;
            case "uv": title = "紫外线指数"; break;
            case "humidity": title = "湿度"; break;
            case "wind": title = "风"; break;
            case "pressure": title = "气压"; break;
            case "visibility": title = "能见度"; break;
            case "dew": title = "露点"; break;
            case "sun": title = "日出日落"; break;
            case "moon": title = "月相"; break;
            case "precip": title = "降水概率"; break;
            case "hourly": title = "逐小时预报"; break;
            case "radar": title = "雷达与降水"; break;
            default: title = "今日天气";
        }
        String city = lastCurrentCity == null ? "" : lastCurrentCity;
        double[] viewedCoords = null;
        boolean viewedSaved = false;
        // v7.1.35: resolve active city for EVERY detail kind, not just
        // AQI/moon. Prefer DetailRenderer ViewPager2 current item
        // (visibleIsCurrent/visibleCity), fall back to URL/lastViewed.
        {
            double[] urlCoords = parseUrlCoords(url);
            boolean urlCurrentLoc = url.contains("il=1");
            if (visibleIsCurrent != null) {
                if (visibleIsCurrent.booleanValue()) {
                    viewedSaved = false;
                    viewedCoords = null;
                    if (visibleCity != null && !visibleCity.isEmpty()) {
                        city = visibleCity;
                    }
                } else {
                    viewedSaved = true;
                    if (visibleCity != null && !visibleCity.isEmpty()) {
                        city = visibleCity;
                    } else if (lastViewedCity != null) {
                        city = lastViewedCity;
                    }
                    viewedCoords = lookupCityCoords(city);
                    if (viewedCoords == null) viewedCoords = urlCoords;
                }
            } else if (visibleCity != null
                    && !visibleCity.equals(lastCurrentCity)) {
                viewedSaved = true;
                city = visibleCity;
                viewedCoords = lookupCityCoords(visibleCity);
                if (viewedCoords == null) viewedCoords = urlCoords;
            } else if (visibleCity != null
                    && visibleCity.equals(lastCurrentCity)) {
                viewedSaved = false; viewedCoords = null;
                city = lastCurrentCity;
            } else if (urlCoords != null && !urlCurrentLoc) {
                String nearest = nearestCity(urlCoords[0], urlCoords[1]);
                if (nearest != null
                        && !nearest.equals(lastCurrentCity)) {
                    viewedSaved = true;
                    city = nearest;
                    viewedCoords = lookupCityCoords(nearest);
                    if (viewedCoords == null) viewedCoords = urlCoords;
                } else if (nearest == null) {
                    viewedSaved = true;
                    viewedCoords = urlCoords;
                    if (lastViewedCity != null) city = lastViewedCity;
                }
            } else if (!urlCurrentLoc && lastViewedCity != null
                    && !lastViewedCity.equals(lastCurrentCity)) {
                viewedSaved = true;
                city = lastViewedCity;
                viewedCoords = lookupCityCoords(lastViewedCity);
            }
            Util.log("samsung detail kind=" + kind + " city=" + city
                    + " saved=" + viewedSaved + " visCur=" + visibleIsCurrent);
        }
        JSONObject snap = viewedSaved ? null : freshSnapshot();
        boolean usingCache = false;
        if (!viewedSaved && snap == null) {
            snap = cachedSnapshot();
            if (snap != null) usingCache = true;
        }
        JSONObject cur = snap == null ? null : snap.optJSONObject("current");
        JSONArray hourly = snap == null ? null : snap.optJSONArray("hourly");
        JSONArray daily = snap == null ? null : snap.optJSONArray("daily");
        JSONObject aqiCap = viewedSaved ? null : readSamsungAqi(ctx);
        JSONObject savedOm = (viewedSaved && viewedCoords != null)
                ? readOm(ctx, viewedCoords[0], viewedCoords[1]) : null;
        List<JSONObject> savedOmH = savedOm == null
                ? Collections.emptyList() : omHourly(savedOm);
        JSONObject savedNear = viewedSaved
                ? nearestOmHour(savedOmH, System.currentTimeMillis()) : null;

        StringBuilder h = new StringBuilder();
        h.append("<!doctype html><html><head><meta charset='utf-8'>")
         .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
         .append("<style>body{margin:0;padding:28px 22px;background:#101418;")
         .append("color:#f2f5f7;font-family:sans-serif}")
         .append("h1{font-size:26px;margin:0 0 6px}")
         .append(".sub{color:#9fb0bc;font-size:14px;margin-bottom:20px}")
         .append(".big{font-size:56px;font-weight:700;margin:8px 0}")
         .append(".card{background:#1c242c;border-radius:18px;padding:18px 20px;")
         .append("margin-bottom:12px}.row{display:flex;justify-content:space-between;")
         .append("padding:7px 0;font-size:17px}.k{color:#9fb0bc}")
         .append(".bar{height:10px;background:#2a3540;border-radius:5px;margin:6px 0 14px}")
         .append(".fill{height:10px;background:#f5c518;border-radius:5px}")
         .append(".src{color:#8fa3b0;font-size:13px;margin-top:18px}")
         .append("</style></head><body>");
        h.append("<h1>").append(title).append("</h1><div class='sub'>")
         .append(esc(city)).append(" · 三星天气");
        if (usingCache && snap != null) {
            long at = snap.optLong("updatedAtMs", 0);
            if (at > 0) h.append(" · 离线缓存 ").append(esc(stampFor(at)));
        }
        h.append("</div>");
        boolean noCurrentData = !viewedSaved && (snap == null || cur == null);
        boolean noSavedData = viewedSaved && !kind.equals("aqi")
                && !kind.equals("moon") && savedOm == null;
        if (noCurrentData || noSavedData) {
            h.append("<div class='card'>数据刷新中，请稍后重试。</div>");
        } else if (kind.equals("aqi")) {
            int aqi = aqiCap == null ? -1 : aqiCap.optInt("aqi", -1);
            int pm25 = aqiCap == null ? -1 : aqiCap.optInt("pm25", -1);
            int pm10 = aqiCap == null ? -1 : aqiCap.optInt("pm10", -1);
            if (viewedSaved && viewedCoords != null) {
                JSONObject aq = readAq(ctx, viewedCoords[0], viewedCoords[1]);
                if (aq != null) {
                    pm25 = (int) Math.round(aq.optDouble("pm25", -1));
                    pm10 = (int) Math.round(aq.optDouble("pm10", -1));
                    aqi = chinaAqi(aq.optDouble("pm25", -1),
                            aq.optDouble("pm10", -1));
                } else { aqi = -1; pm25 = -1; pm10 = -1; }
            }
            h.append("<div class='card'><div class='k'>空气质量指数 AQI</div>");
            if (aqi >= 0) {
                String aqiColor = aqi <= 50 ? "#2ecc40"
                        : aqi <= 100 ? "#f5c518"
                        : aqi <= 150 ? "#ff851b"
                        : aqi <= 200 ? "#ff4136"
                        : aqi <= 300 ? "#b10dc9" : "#7e0023";
                h.append("<div class='big'>").append(aqi).append("</div>")
                 .append("<div>").append(aqiLabel(aqi)).append("</div>")
                 .append("<div class='bar'><div class='fill' style='width:")
                 .append(Math.min(100, aqi * 100 / 300))
                 .append("%;background:").append(aqiColor)
                 .append("'></div></div>");
            } else h.append("<div class='big'>--</div>");
            if (pm25 >= 0) row(h, "PM2.5", pm25 + " 微克/立方米");
            if (pm10 >= 0) row(h, "PM10", pm10 + " 微克/立方米");
            h.append("</div>");
        } else if (kind.equals("daily")) {
            h.append("<div class='card'>");
            java.time.LocalDate start = java.time.LocalDate.now(
                    java.time.ZoneId.of("Asia/Shanghai"));
            if (viewedSaved) {
                for (int i = 0; i < 15; i++) {
                    String date = start.plusDays(i).toString();
                    JSONObject o = omDaily(savedOm, date);
                    if (o == null) continue;
                    String precip = fmtNum(o, "precipProb", "%");
                    String uv = fmtNum(o, "uv", "");
                    row(h, date.substring(5),
                            fmtNum(o, "maxC", "°") + " / " + fmtNum(o, "minC", "°")
                            + "  降水" + precip + "  紫外线" + uv);
                }
            } else {
                JSONObject om = readOm(ctx, snap.optDouble("lat", Double.NaN),
                        snap.optDouble("lon", Double.NaN));
                JSONObject homePrecip = aqiCap == null ? null
                        : aqiCap.optJSONObject("dailyPrecip");
                java.util.Map<String, JSONObject> appleByDate =
                        new java.util.HashMap<>();
                if (daily != null) for (int i = 0; i < daily.length(); i++) {
                    JSONObject d = daily.optJSONObject(i);
                    if (d == null) continue;
                    String k = dailyDateKey(d);
                    if (!k.isEmpty()) appleByDate.put(k, d);
                }
                for (int i = 0; i < 15; i++) {
                    String date = start.plusDays(i).toString();
                    JSONObject d = i == 0 ? todayDaily(daily)
                            : appleByDate.get(date);
                    JSONObject o = omDaily(om, date);
                    JSONObject use = d != null ? d : o;
                    if (use == null) continue;
                    String precip;
                    if (homePrecip != null && homePrecip.has(date)) {
                        precip = homePrecip.optInt(date) + "%";
                    } else if (o != null && o.has("precipProb")) {
                        precip = fmtNum(o, "precipProb", "%");
                    } else precip = fmtNum(use, "precipProb", "%");
                    String uv = use.has("uv") ? fmtNum(use, "uv", "")
                            : (o == null ? "" : fmtNum(o, "uv", ""));
                    row(h, date.substring(5),
                            fmtNum(use, "maxC", "°") + " / " + fmtNum(use, "minC", "°")
                            + "  降水" + precip + "  紫外线" + uv);
                }
            }
            h.append("</div>");
        } else if (kind.equals("hourly") || kind.equals("precip")) {
            h.append("<div class='card'>");
            long floorHour = System.currentTimeMillis() / 3600000L * 3600000L;
            java.time.ZoneId shZone = java.time.ZoneId.of("Asia/Shanghai");
            if (viewedSaved) {
                int shown = 0;
                for (JSONObject o : savedOmH) {
                    if (shown >= 24) break;
                    long ep = o.optLong("epochMs", 0L);
                    if (ep > 0 && ep < floorHour) continue;
                    shown++;
                    String hh = ep > 0 ? java.time.Instant.ofEpochMilli(ep)
                            .atZone(shZone).toLocalTime().toString().substring(0, 5)
                            : timePart(o.optString("time", ""));
                    int pp = (int) Math.round(o.optDouble("precipProb", 0));
                    if (kind.equals("precip")) {
                        h.append("<div class='row'><span class='k'>").append(hh)
                         .append("</span><span>").append(pp).append("%</span></div>")
                         .append("<div class='bar'><div class='fill' style='width:")
                         .append(pp).append("%'></div></div>");
                    } else {
                        String wg = o.has("windKmh")
                                ? "  " + windGradeText(o.optDouble("windKmh", 0)) : "";
                        row(h, hh, fmtNum(o, "tempC", "°")
                                + "  降水" + pp + "%" + wg);
                    }
                }
            } else {
                JSONObject homeHourlyPrecip = aqiCap == null ? null
                        : aqiCap.optJSONObject("hourlyPrecip");
                JSONObject homeDailyPrecip = aqiCap == null ? null
                        : aqiCap.optJSONObject("dailyPrecip");
                JSONObject omHp = readOm(ctx, snap.optDouble("lat", Double.NaN),
                        snap.optDouble("lon", Double.NaN));
                java.util.Map<Long, Double> omPrecipByHour =
                        new java.util.HashMap<>();
                java.util.Map<String, Double> omPrecipDayMax =
                        new java.util.HashMap<>();
                for (JSONObject oo : omHourly(omHp)) {
                    if (!oo.has("precipProb")) continue;
                    long eh = oo.optLong("epochMs") / 3600000L * 3600000L;
                    double pv = oo.optDouble("precipProb");
                    omPrecipByHour.put(eh, pv);
                    String dd = java.time.Instant.ofEpochMilli(eh)
                            .atZone(shZone).toLocalDate().toString();
                    omPrecipDayMax.merge(dd, pv, Math::max);
                }
                int shown = 0;
                if (hourly != null) for (int i = 0; i < hourly.length() && shown < 24; i++) {
                    JSONObject o = hourly.optJSONObject(i);
                    if (o == null) continue;
                    long ep = Util.parseEpochMs(o.optString("time", null));
                    if (ep > 0 && ep < floorHour) continue;
                    shown++;
                    String hh = ep > 0 ? java.time.Instant.ofEpochMilli(ep)
                            .atZone(shZone).toLocalTime().toString().substring(0, 5)
                            : o.optString("time", "");
                    int pp = hourlyPrecipPct(o, ep, homeHourlyPrecip,
                            homeDailyPrecip, omPrecipByHour, omPrecipDayMax);
                    if (kind.equals("precip")) {
                        h.append("<div class='row'><span class='k'>").append(hh)
                         .append("</span><span>").append(pp).append("%</span></div>")
                         .append("<div class='bar'><div class='fill' style='width:")
                         .append(pp).append("%'></div></div>");
                    } else {
                        String wg = o.has("windKmh")
                                ? "  " + windGradeText(o.optDouble("windKmh", 0)) : "";
                        row(h, hh, fmtNum(o, "tempC", "°")
                                + "  降水" + pp + "%" + wg);
                    }
                }
            }
            h.append("</div>");
        } else if (kind.equals("sun")) {
            h.append("<div class='card'>");
            String rise = "", set = "";
            if (viewedSaved) {
                String today = java.time.LocalDate.now(
                        java.time.ZoneId.of("Asia/Shanghai")).toString();
                JSONObject d0 = omDaily(savedOm, today);
                if (d0 != null) {
                    rise = fmtPeriodTime(d0.optString("sunrise", ""));
                    set = fmtPeriodTime(d0.optString("sunset", ""));
                }
            } else {
                rise = aqiCap == null ? "" : aqiCap.optString("idx_13_text", "");
                set = aqiCap == null ? "" : aqiCap.optString("idx_14_text", "");
                JSONObject d0 = daily != null && daily.length() > 0
                        ? todayDaily(daily) : null;
                if (rise.isEmpty() && d0 != null) rise = localTime(d0.optString("sunrise", ""));
                if (set.isEmpty() && d0 != null) set = localTime(d0.optString("sunset", ""));
            }
            row(h, "日出", rise);
            row(h, "日落", set);
            h.append("</div>");
        } else if (kind.equals("moon")) {
            h.append("<div class='card'>");
            if (viewedSaved && viewedCoords != null) {
                String[] mt = moonTimes(viewedCoords[0], viewedCoords[1]);
                row(h, "月出", mt[0]);
                row(h, "月落", mt[1]);
            } else {
                String mr = aqiCap == null ? "" : aqiCap.optString("moonrise", "");
                String ms = aqiCap == null ? "" : aqiCap.optString("moonset", "");
                if ((mr.isEmpty() || ms.isEmpty()) && snap != null) {
                    double la = snap.optDouble("lat", Double.NaN);
                    double lo = snap.optDouble("lon", Double.NaN);
                    if (!Double.isNaN(la) && !Double.isNaN(lo)) {
                        String[] mt = moonTimes(la, lo);
                        if (mr.isEmpty()) mr = mt[0];
                        if (ms.isEmpty()) ms = mt[1];
                    }
                }
                row(h, "月出", mr);
                row(h, "月落", ms);
            }
            h.append("</div>");
        } else if (kind.equals("radar")) {
            h.append("<div class='card'><div class='k'>当前实况与降水概览</div>");
            if (viewedSaved && savedNear != null) {
                row(h, "温度", fmtNum(savedNear, "tempC", "°"));
                row(h, "天气", weatherTextCn((int) savedNear.optDouble("wcode", -1)));
                if (savedNear.has("windKmh")) {
                    String dir = savedNear.has("windDir")
                            ? windDirCn(windDirCode(savedNear.optDouble("windDir"))) : "";
                    row(h, "风力", (dir.isEmpty() ? "" : dir + " ")
                            + windGradeText(savedNear.optDouble("windKmh", 0)));
                }
                row(h, "能见度", fmtNum(savedNear, "visibilityKm", " km"));
            } else if (cur != null) {
                row(h, "温度", fmtNum(cur, "tempC", "°"));
                if (cur.has("windKmh")) {
                    String dir = windDirCn(cur.optString("windBearingCode", ""));
                    row(h, "风力", (dir.isEmpty() ? "" : dir + " ")
                            + windGradeText(cur.optDouble("windKmh", 0)));
                }
                row(h, "能见度", fmtNum(cur, "visibilityKm", " km"));
            }
            h.append("</div><div class='card'><div class='k'>未来12小时降水概率</div>");
            long floorHour = System.currentTimeMillis() / 3600000L * 3600000L;
            java.time.ZoneId shZone = java.time.ZoneId.of("Asia/Shanghai");
            List<JSONObject> srcH = viewedSaved ? savedOmH : omHourly(
                    readOm(ctx, snap.optDouble("lat", Double.NaN),
                            snap.optDouble("lon", Double.NaN)));
            int shown = 0;
            for (JSONObject o : srcH) {
                if (shown >= 12) break;
                long ep = o.optLong("epochMs", 0L);
                if (ep > 0 && ep < floorHour) continue;
                shown++;
                String hh = java.time.Instant.ofEpochMilli(ep)
                        .atZone(shZone).toLocalTime().toString().substring(0, 5);
                int pp = (int) Math.round(o.optDouble("precipProb", 0));
                h.append("<div class='row'><span class='k'>").append(hh)
                 .append("</span><span>").append(pp).append("%</span></div>")
                 .append("<div class='bar'><div class='fill' style='width:")
                 .append(Math.max(2, pp)).append("%'></div></div>");
            }
            h.append("<div class='src'>已屏蔽第三方天气资讯地图页，以上为本地实况与降水预报。</div></div>");
        } else {
            // uv/humidity/wind/pressure/visibility/dew/today: big value + 24h chart
            String key, unit, label;
            switch (kind) {
                case "uv": key = "uv"; unit = ""; label = "当前紫外线指数"; break;
                case "humidity": key = "humidity"; unit = "%"; label = "当前湿度"; break;
                case "wind": key = "windKmh"; unit = "级"; label = "当前风力"; break;
                case "pressure": key = "pressureHpa"; unit = " hPa"; label = "当前气压"; break;
                case "visibility": key = "visibilityKm"; unit = " km"; label = "当前能见度"; break;
                case "dew": key = "dewC"; unit = "°"; label = "当前露点"; break;
                default: key = "tempC"; unit = "°"; label = "当前温度";
            }
            JSONObject activeCur = viewedSaved ? savedNear : cur;
            JSONObject omCur = viewedSaved ? savedOm : readOm(ctx,
                    snap.optDouble("lat", Double.NaN),
                    snap.optDouble("lon", Double.NaN));
            List<JSONObject> omH = viewedSaved ? savedOmH : omHourly(omCur);
            JSONObject omNear = viewedSaved ? savedNear
                    : nearestOmHour(omH, System.currentTimeMillis());

            int tileType = kind.equals("pressure") ? 58
                    : kind.equals("dew") ? 59
                    : kind.equals("humidity") ? 27
                    : kind.equals("wind") ? 18
                    : kind.equals("visibility") ? 24
                    : kind.equals("uv") ? 1 : -1;
            double tileVal = Double.NaN;
            if (!viewedSaved && aqiCap != null && tileType > 0
                    && aqiCap.has("idx_" + tileType)) {
                tileVal = aqiCap.optDouble("idx_" + tileType, Double.NaN);
            }
            double curWindKmh = 0;
            String curWindDir = "";
            if (kind.equals("wind")) {
                if (activeCur != null && activeCur.has("windKmh")) {
                    curWindKmh = activeCur.optDouble("windKmh", 0);
                } else if (omNear != null && omNear.has("windKmh")) {
                    curWindKmh = omNear.optDouble("windKmh", 0);
                }
                if (activeCur != null) {
                    curWindDir = activeCur.optString("windBearingCode", "");
                    if (curWindDir.isEmpty() && activeCur.has("windBearing")) {
                        curWindDir = windDirCode(activeCur.optDouble("windBearing"));
                    }
                    if (curWindDir.isEmpty() && activeCur.has("windDir")) {
                        curWindDir = windDirCode(activeCur.optDouble("windDir"));
                    }
                }
                if (curWindDir.isEmpty() && omNear != null && omNear.has("windDir")) {
                    curWindDir = windDirCode(omNear.optDouble("windDir"));
                }
                if (curWindDir.isEmpty() && aqiCap != null) {
                    curWindDir = aqiCap.optString("idx_18_text", "");
                }
            }
            String bigVal;
            if (kind.equals("wind")) {
                bigVal = windGradeText(curWindKmh);
            } else if (kind.equals("visibility")) {
                bigVal = fmtNum(activeCur, "visibilityKm", " km");
                if (bigVal.isEmpty() && omNear != null) {
                    bigVal = fmtNum(omNear, "visibilityKm", " km");
                }
            } else if (kind.equals("uv")) {
                double uvv = (activeCur != null && activeCur.has("uv"))
                        ? activeCur.optDouble("uv", 0)
                        : (!Double.isNaN(tileVal) ? tileVal
                                : (omNear != null ? omNear.optDouble("uv", 0) : 0));
                bigVal = String.valueOf(Math.max(0, Math.round(uvv)));
            } else if (!viewedSaved && !Double.isNaN(tileVal)) {
                bigVal = Math.round(tileVal) + unit;
            } else {
                bigVal = fmtNum(activeCur, key, unit);
                if (bigVal.isEmpty() && omNear != null) {
                    bigVal = fmtNum(omNear, key, unit);
                }
            }
            h.append("<div class='card'><div class='k'>").append(label)
             .append("</div><div class='big'>").append(esc(bigVal))
             .append("</div>");
            if (kind.equals("wind")) {
                row(h, "风向", windDirCn(curWindDir));
                int lv = windLevel(Math.max(0, curWindKmh));
                row(h, "风力等级", lv + "级" + (lv <= 2 ? "（微风）" : ""));
            }
            if (kind.equals("uv")) {
                double uvv = (activeCur != null && activeCur.has("uv"))
                        ? activeCur.optDouble("uv", 0)
                        : (!Double.isNaN(tileVal) ? tileVal : 0);
                row(h, "等级", uvLabel(Math.max(0, uvv)));
            }
            if (kind.equals("visibility") && !viewedSaved) {
                try {
                    java.io.File af = new java.io.File(
                            ctx.getFilesDir(), "samsung_alerts.json");
                    if (af.exists()) {
                        String at = new String(java.nio.file.Files
                                .readAllBytes(af.toPath()),
                                java.nio.charset.StandardCharsets.UTF_8);
                        if (at.contains("大雾")) {
                            row(h, "预警", "大雾预警生效中（区域预警）");
                            row(h, "说明", "本地能见度为苹果源实测值");
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (kind.equals("humidity")) {
                double dv = (!viewedSaved && aqiCap != null)
                        ? aqiCap.optDouble("idx_59", Double.NaN) : Double.NaN;
                String dewTxt = !Double.isNaN(dv) ? Math.round(dv) + "°"
                        : fmtNum(activeCur, "dewC", "°");
                if (dewTxt.isEmpty() && omNear != null) {
                    dewTxt = fmtNum(omNear, "dewC", "°");
                }
                row(h, "露点", dewTxt);
            }
            h.append("</div><div class='card'><div class='k'>未来24小时</div>");
            {
                long nowMs = System.currentTimeMillis() / 3600000L * 3600000L;
                List<double[]> pts = new ArrayList<>();
                List<String> labels = new ArrayList<>();
                java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
                boolean windFromApple = false;
                for (int i = 0; i < 24; i += 2) {
                    long target = nowMs + i * 3600_000L;
                    Double v = null;
                    if (!viewedSaved && hourly != null) {
                        long bd = Long.MAX_VALUE;
                        for (int j = 0; j < hourly.length(); j++) {
                            JSONObject o = hourly.optJSONObject(j);
                            if (o == null || !o.has(key)) continue;
                            long t = Util.parseEpochMs(o.optString("time", null));
                            if (t <= 0) continue;
                            long diff = Math.abs(t - target);
                            if (diff < bd) { bd = diff; v = o.optDouble(key); }
                        }
                        if (bd > 90L * 60L * 1000L) v = null;
                        else if (kind.equals("wind") && v != null) windFromApple = true;
                    }
                    if (v == null) {
                        long bd = Long.MAX_VALUE;
                        for (JSONObject o : omH) {
                            if (!o.has(key)) continue;
                            long diff = Math.abs(o.optLong("epochMs") - target);
                            if (diff < bd) { bd = diff; v = o.optDouble(key); }
                        }
                        if (bd > 90L * 60L * 1000L) v = null;
                    }
                    if (v == null) continue;
                    pts.add(new double[]{target, v});
                    labels.add(java.time.Instant.ofEpochMilli(target)
                            .atZone(zone).toLocalTime().toString().substring(0, 5));
                }
                double offset = 0;
                if (!viewedSaved && !pts.isEmpty()) {
                    if (kind.equals("wind") && !windFromApple) {
                        offset = curWindKmh - pts.get(0)[1];
                    } else if (!Double.isNaN(tileVal)
                            && !kind.equals("wind")
                            && !kind.equals("uv")
                            && !kind.equals("visibility")) {
                        offset = tileVal - pts.get(0)[1];
                    }
                }
                double max = -Double.MAX_VALUE, min = Double.MAX_VALUE;
                for (double[] pt : pts) {
                    double v = pt[1] + offset;
                    if (kind.equals("uv") || kind.equals("wind")) v = Math.max(0, v);
                    max = Math.max(max, v); min = Math.min(min, v);
                }
                int maxLv = 0;
                if (kind.equals("wind")) for (double[] pt : pts) {
                    maxLv = Math.max(maxLv, windLevel(Math.max(0, pt[1] + offset)));
                }
                int lvScale = Math.max(6, Math.min(12, maxLv));
                for (int i = 0; i < pts.size(); i++) {
                    double v = pts.get(i)[1] + offset;
                    if (kind.equals("uv") || kind.equals("wind")) v = Math.max(0, v);
                    int w = max <= min ? 100
                            : (int) Math.round((v - min) * 80 / (max - min)) + 20;
                    if (kind.equals("humidity")) {
                        w = (int) Math.round(v);
                    }
                    if (kind.equals("uv")) {
                        w = (int) Math.round(v * 100.0 / 11.0);
                    }
                    if (kind.equals("pressure")) {
                        w = (int) Math.round((v - 980) * 100 / 70);
                    }
                    if (kind.equals("visibility")) {
                        w = (int) Math.round(v * 100 / 40);
                    }
                    if (kind.equals("dew")) {
                        w = (int) Math.round((v + 40) * 100 / 70);
                    }
                    String valText = Math.round(v) + unit;
                    if (kind.equals("wind")) {
                        int lvH = windLevel(v);
                        w = (int) Math.round(lvH * 100.0 / lvScale);
                        valText = lvH <= 2 ? "微风" : lvH + "级";
                    }
                    w = Math.max(2, Math.min(100, w));
                    h.append("<div class='row'><span class='k'>")
                     .append(labels.get(i)).append("</span><span>")
                     .append(valText)
                     .append("</span></div><div class='bar'><div class='fill' style='width:")
                     .append(w).append("%'></div></div>");
                }
                if (pts.isEmpty()) {
                    h.append("<div class='row'><span class='k'>数据刷新中</span></div>");
                }
            }
            h.append("</div>");
        }
        h.append("<div class='src'>数据来源：三星天气</div></body></html>");
        try {
            return "data:text/html;charset=utf-8;base64,"
                    + android.util.Base64.encodeToString(
                            h.toString().getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8),
                            android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "about:blank";
        }
    }

    private static String timePart(String iso) {
        return iso != null && iso.length() >= 16 ? iso.substring(11, 16) : "";
    }

    // ISO with offset -> Asia/Shanghai HH:mm
    private static String localTime(String iso) {
        long ep = Util.parseEpochMs(iso);
        if (ep <= 0) return timePart(iso);
        return java.time.Instant.ofEpochMilli(ep)
                .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                .toLocalTime().toString().substring(0, 5);
    }

    private static String windDirCn(String code) {
        if (code == null) return "";
        switch (code.trim().toUpperCase(java.util.Locale.US)) {
            case "N": return "北风";
            case "NE": return "东北风";
            case "E": return "东风";
            case "SE": return "东南风";
            case "S": return "南风";
            case "SW": return "西南风";
            case "W": return "西风";
            case "NW": return "西北风";
            default: return code;
        }
    }

    private static String windDirCode(double deg) {
        String[] c = {"N","NE","E","SE","S","SW","W","NW"};
        int i = (int) Math.round(((deg % 360) + 360) % 360 / 45.0) % 8;
        return c[i];
    }

    private static double windMid(int lv) {
        double[] mid = {0, 3, 8, 15, 24, 34, 44, 56, 68, 82, 96, 110, 125};
        return mid[Math.max(0, Math.min(12, lv))];
    }

    private static int windLevel(double kmh) {
        double[] lim = {1, 6, 12, 20, 29, 39, 50, 62, 75, 89, 103, 118};
        for (int i = 0; i < lim.length; i++) if (kmh < lim[i]) return i;
        return 12;
    }

    // v7.1.17: homepage native hourly precip first; else OM hourly
    // scaled so day max = homepage daily precip; else Apple value.
    private static int hourlyPrecipPct(JSONObject o, long ep,
            JSONObject homeHourly, JSONObject homeDaily,
            java.util.Map<Long, Double> omByHour,
            java.util.Map<String, Double> omDayMax) {
        try {
            long eh = ep / 3600000L * 3600000L;
            if (homeHourly != null && homeHourly.has(String.valueOf(eh))) {
                return homeHourly.optInt(String.valueOf(eh));
            }
            String date = java.time.Instant.ofEpochMilli(eh)
                    .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .toLocalDate().toString();
            Double omv = omByHour.get(eh);
            if (omv != null) {
                double dayMax = omDayMax.getOrDefault(date, 0.0);
                if (homeDaily != null && homeDaily.has(date)
                        && dayMax > 0) {
                    return (int) Math.round(
                            omv * homeDaily.optInt(date) / dayMax);
                }
                return (int) Math.round(omv);
            }
        } catch (Throwable ignored) {}
        return (int) Math.round(o.optDouble("precipProb", 0));
    }

    private static void row(StringBuilder h, String k, String v) {
        if (v == null || v.isEmpty() || v.contains("NaN")) return;
        h.append("<div class='row'><span class='k'>").append(esc(k))
         .append("</span><span>").append(esc(v)).append("</span></div>");
    }

    private static String fmtNum(JSONObject o, String key, String unit) {
        if (o == null || !o.has(key) || o.isNull(key)) return "";
        double v = o.optDouble(key, Double.NaN);
        if (Double.isNaN(v)) return "";
        return Math.round(v) + unit;
    }

    // v7.1.4: native alert detail page from captured Samsung alerts.
    // Matched alert (URL id == detailKey suffix) first, then others.
    private static String alertDetailDataUrl(Context ctx, String url) {
        String city = lastCurrentCity == null ? "" : lastCurrentCity;
        java.util.List<String[]> items = new java.util.ArrayList<>();
        String wantId = "";
        try {
            int i = url.indexOf("id=");
            if (i >= 0) {
                String rest = url.substring(i + 3);
                int amp = rest.indexOf('&');
                wantId = amp >= 0 ? rest.substring(0, amp) : rest;
            }
        } catch (Throwable ignored) {}
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(),
                    "samsung_alerts.json");
            String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            JSONObject root = new JSONObject(text);
            if (city.isEmpty()) city = root.optString("city", "");
            JSONArray arr = root.optJSONArray("alerts");
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.optJSONObject(i);
                if (a == null) continue;
                String desc = a.optString("eventDescription", "").trim();
                if (desc.isEmpty()) continue;
                String key = a.optString("detailKey", "");
                String link = a.optString("linkURL", "");
                // v7.1.23 (user: 预警为什么没有发布时间): carry
                // publisher + issue time into the detail page
                String pub = a.optString("publisher", "");
                long iss = a.optLong("issueTime", 0L);
                items.add(new String[]{desc, key, link, pub,
                        iss > 0 ? fmtAlertTime(iss) : ""});
            }
        } catch (Throwable t) {
            Util.log("samsung alert detail read failed: " + t);
        }
        // v7.1.21 (user: 两条预警点开同一个内容): show ONLY the
        // clicked alert. Root cause: page rendered every cached
        // full section, and the full-text cache had no 道路结冰
        // section (QWeather county page lacks it), so both taps
        // showed the same 大雾 full text. Now: match clicked alert
        // by URL id == detailKey suffix / linkURL id, render its
        // own full section if cached, else its own official
        // short text — never another alert's content.
        String[] clicked = null;
        if (!wantId.isEmpty()) for (String[] it : items) {
            if (it[1].endsWith(wantId) || it[2].contains("id=" + wantId)) {
                clicked = it; break;
            }
        }
        if (clicked == null && !items.isEmpty()) clicked = items.get(0);
        String kw = "";
        String color = "";
        if (clicked != null) {
            java.util.regex.Matcher km = java.util.regex.Pattern
                    .compile("^(.+?)(黄色|蓝色|橙色|红色)预警")
                    .matcher(clicked[0]);
            if (km.find()) { kw = km.group(1).trim(); color = km.group(2); }
        }
        Util.log("samsung alert detail wantId=" + wantId
                + " clicked=" + (clicked == null ? "none" : clicked[0])
                + " kw=" + kw + " items=" + items.size());
        StringBuilder h = new StringBuilder();
        h.append("<!doctype html><html><head><meta charset='utf-8'>")
         .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
         .append("<style>body{margin:0;padding:28px 22px;background:#101418;")
         .append("color:#f2f5f7;font-family:sans-serif}")
         .append("h1{font-size:26px;margin:0 0 6px}")
         .append(".sub{color:#9fb0bc;font-size:14px;margin-bottom:22px}")
         .append(".card{background:#1c242c;border-radius:18px;padding:20px;")
         .append("margin-bottom:14px;border-left:5px solid #f5c518}")
         .append(".desc{font-size:19px;line-height:1.65}")
         .append(".meta{color:#c7d3dc;font-size:15px;line-height:1.7;")
         .append("margin-top:10px}")
         .append(".src{color:#8fa3b0;font-size:13px;margin-top:18px}")
         .append("</style></head><body>");
        h.append("<h1>天气预警</h1><div class='sub'>")
         .append(esc(city)).append(" · 三星天气官方预警</div>");
        // full official sections cached by fetchAlertFull,
        // filtered to clicked alert type + severity color first
        java.util.List<String[]> full = new java.util.ArrayList<>();
        java.util.List<String[]> fullFallback = new java.util.ArrayList<>();
        try {
            java.io.File ff = new java.io.File(ctx.getFilesDir(),
                    "samsung_alerts_full.json");
            JSONObject fullRoot = readJsonCached(ff);
            JSONArray secs = fullRoot == null ? null : fullRoot.optJSONArray("sections");
            if (secs != null) for (int i = 0; i < secs.length(); i++) {
                JSONObject sec = secs.optJSONObject(i);
                if (sec == null) continue;
                String title = sec.optString("title", "");
                if (!kw.isEmpty() && title.contains(kw)) {
                    String body = sec.optString("body", "");
                    String pub = sec.optString("publisher", "");
                    if (pub.isEmpty()) pub = alertPublisher(title, body);
                    String when = sec.optString("publishTime", "");
                    if (when.isEmpty()) when = alertPublishTime(body);
                    if (pub.isEmpty() || when.isEmpty()) {
                        String[] arc = lookupAlertArchive(ctx, kw, color);
                        if (arc != null) {
                            if (pub.isEmpty()) pub = arc[2];
                            if (when.isEmpty()) when = arc[3];
                        }
                    }
                    body = body.replaceAll(
                            "(?m)^发布日期：[^\\n]*\\n?", "");
                    String[] entry = new String[]{title, body, pub, when};
                    if (color.isEmpty() || title.contains(color)) {
                        full.add(entry);
                    } else {
                        fullFallback.add(entry);
                    }
                }
            }
            if (full.isEmpty() && !fullFallback.isEmpty()) {
                full.addAll(fullFallback);
            }
        } catch (Throwable ignored) {}
        if (clicked == null) {
            h.append("<div class='card'><div class='desc'>")
             .append("暂无预警详情，请下拉刷新后重试。</div></div>");
        } else if (!full.isEmpty()) {
            for (String[] sec : full) {
                h.append("<div class='card'><div class='desc'><b>")
                 .append(esc(sec[0])).append("</b></div>")
                 .append(alertMetaHtml(sec[2], sec[3]))
                 .append("<div style='font-size:16px;line-height:1.7;")
                 .append("margin-top:10px;white-space:pre-wrap'>")
                 .append(esc(sec[1])).append("</div></div>");
            }
        } else {
            fetchAlertFull(ctx, city, false);
            String[] arc = lookupAlertArchive(ctx, kw, color);
            if (arc == null) ensureRemoteAlertArchive(ctx, true);
            String arcBody = arc == null ? "" : arc[1].replaceAll(
                    "(?m)^发布日期：[^\\n]*\\n?", "");
            if (arc != null && !arcBody.trim().isEmpty()) {
                h.append("<div class='card'><div class='desc'><b>")
                 .append(esc(arc[0])).append("</b></div>")
                 .append(alertMetaHtml(arc[2], arc[3]))
                 .append("<div style='font-size:16px;line-height:1.7;")
                 .append("margin-top:10px;white-space:pre-wrap'>")
                 .append(esc(arcBody)).append("</div></div>");
            } else {
                String pub = clicked.length > 3 ? clicked[3] : "";
                String when = clicked.length > 4 ? clicked[4] : "";
                if (arc != null) {
                    if (pub.isEmpty()) pub = arc[2];
                    if (when.isEmpty()) when = arc[3];
                }
                h.append("<div class='card'><div class='desc'>")
                 .append(esc(clicked[0])).append("</div>")
                 .append(alertMetaHtml(pub, when))
                 .append("<div style='font-size:16px;line-height:1.7;")
                 .append("margin-top:10px;white-space:pre-wrap'>")
                 .append(esc(alertGuide(kw, clicked[0])))
                 .append("</div></div>");
            }
        }
        h.append("<div class='src'>数据来源：国家预警信息发布中心 · 三星天气官方预警</div>")
         .append("</body></html>");
        try {
            return "data:text/html;charset=utf-8;base64,"
                    + android.util.Base64.encodeToString(
                            h.toString().getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8),
                            android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "about:blank";
        }
    }


    // v7.1.24: alert archive. Three sources merged into one
    // persistent local file (samsung_alerts_archive.json):
    // (a) every full-text section fetchAlertFull ever sees, so an
    //     alert keeps its publisher/time/body after the source
    //     page withdraws it on expiry;
    // (b) a bundled index asset (alert_archive.json) of verified
    //     expired alerts, for backfill before first fetch;
    // (c) the same index fetched from the open-source repo, so
    //     new backfill entries ship without an APK update.
    // Detail page queries by type keyword + color, latest
    // publishTime not in the future. Data lives in the index
    // files, never hardcoded per-alert in code.
    private static final Object alertArchiveLock = new Object();
    private static final String ALERT_ARCHIVE_URL =
            "https://raw.githubusercontent.com/dada-samsung/"
            + "samsung-weather-apple-source/main/alert-archive.json";

    private static java.util.List<JSONObject> alertArchiveEntries(
            Context ctx) {
        java.util.Map<String, JSONObject> byKey =
                new java.util.LinkedHashMap<>();
        // bundled index
        try {
            Context mod = ctx.createPackageContext(
                    Util.PKG_MODULE, 0);
            try (java.io.InputStream in = mod.getAssets()
                    .open("alert_archive.json")) {
                JSONObject root = new JSONObject(new String(
                        in.readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8));
                JSONArray arr = root.optJSONArray("entries");
                if (arr != null) for (int i = 0; i < arr.length(); i++) {
                    JSONObject e = arr.optJSONObject(i);
                    if (e != null) byKey.put(e.optString("title")
                            + "|" + e.optString("publishTime"), e);
                }
            }
        } catch (Throwable ignored) {}
        // persistent local archive (fetched sections + remote index)
        try {
            java.io.File f = new java.io.File(ctx.getFilesDir(),
                    "samsung_alerts_archive.json");
            JSONObject root = new JSONObject(new String(
                    java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            JSONArray arr = root.optJSONArray("entries");
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                JSONObject e = arr.optJSONObject(i);
                if (e == null) continue;
                String k = e.optString("title") + "|"
                        + e.optString("publishTime");
                JSONObject prev = byKey.get(k);
                // prefer the copy that carries a body
                if (prev == null || prev.optString("body").isEmpty())
                    byKey.put(k, e);
            }
        } catch (Throwable ignored) {}
        return new java.util.ArrayList<>(byKey.values());
    }

    // returns {title, body, publisher, publishTime} or null
    private static String[] lookupAlertArchive(Context ctx,
            String kw, String color) {
        if (kw == null || kw.isEmpty()) return null;
        String[] best = null;
        long now = System.currentTimeMillis();
        for (JSONObject e : alertArchiveEntries(ctx)) {
            String title = e.optString("title", "");
            String body = e.optString("body", "");
            if (!title.contains(kw) && !body.contains(kw)) continue;
            if (color != null && !color.isEmpty()
                    && !title.contains(color)) continue;
            String pub = e.optString("publisher", "");
            if (pub.isEmpty()) pub = alertPublisher(title, body);
            String when = e.optString("publishTime", "");
            if (when.isEmpty()) when = alertPublishTime(body);
            long t = parseAlertTimeMs(when);
            if (t > now + 24L * 3600L * 1000L) continue;
            if (best == null
                    || t > parseAlertTimeMs(best[3])) {
                best = new String[]{title, body, pub, when};
            }
        }
        if (best != null) Util.log("samsung alert archive hit kw="
                + kw + " color=" + color + " pub=" + best[2]
                + " when=" + best[3]);
        return best;
    }

    private static long parseAlertTimeMs(String when) {
        if (when == null || when.trim().isEmpty()) return 0L;
        try {
            return java.time.LocalDateTime.parse(when.trim(),
                    java.time.format.DateTimeFormatter
                            .ofPattern("yyyy-MM-dd HH:mm"))
                    .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .toInstant().toEpochMilli();
        } catch (Throwable t) { return 0L; }
    }

    // merge entries into the persistent archive; prune >60 days
    // old (by publishTime when known), cap 200 newest
    private static void mergeAlertArchive(Context ctx,
            JSONArray incoming) {
        if (incoming == null || incoming.length() == 0) return;
        synchronized (alertArchiveLock) {
            try {
                java.util.Map<String, JSONObject> byKey =
                        new java.util.LinkedHashMap<>();
                for (JSONObject e : alertArchiveEntries(ctx))
                    byKey.put(e.optString("title") + "|"
                            + e.optString("publishTime"), e);
                for (int i = 0; i < incoming.length(); i++) {
                    JSONObject e = incoming.optJSONObject(i);
                    if (e == null
                            || e.optString("title").isEmpty())
                        continue;
                    String k = e.optString("title") + "|"
                            + e.optString("publishTime");
                    JSONObject prev = byKey.get(k);
                    if (prev == null
                            || prev.optString("body").isEmpty())
                        byKey.put(k, e);
                }
                long cutoff = System.currentTimeMillis()
                        - 60L * 24L * 3600L * 1000L;
                java.util.List<JSONObject> list =
                        new java.util.ArrayList<>();
                for (JSONObject e : byKey.values()) {
                    long t = parseAlertTimeMs(
                            e.optString("publishTime", ""));
                    if (t > 0 && t < cutoff) continue;
                    list.add(e);
                }
                list.sort((a, b) -> Long.compare(
                        parseAlertTimeMs(b.optString("publishTime", "")),
                        parseAlertTimeMs(a.optString("publishTime", ""))));
                JSONArray out = new JSONArray();
                for (int i = 0; i < list.size() && i < 200; i++)
                    out.put(list.get(i));
                JSONObject root = new JSONObject();
                root.put("entries", out);
                root.put("updatedAtMs", System.currentTimeMillis());
                java.io.File f = new java.io.File(ctx.getFilesDir(),
                        "samsung_alerts_archive.json");
                java.io.File tmp = new java.io.File(ctx.getFilesDir(),
                        "samsung_alerts_archive.json.tmp");
                try (java.io.FileOutputStream o =
                        new java.io.FileOutputStream(tmp)) {
                    o.write(root.toString().getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
                }
                if (f.exists()) f.delete();
                tmp.renameTo(f);
                Util.log("samsung alert archive merged entries="
                        + out.length());
            } catch (Throwable t) {
                Util.log("samsung alert archive merge failed: " + t);
            }
        }
    }

    // remote backfill index from the open-source repo (decoupled from
    // county-specific fetchAlertFull so every city and OSS builds pull it)
    private static void ensureRemoteAlertArchive(final Context ctx,
                                                 boolean force) {
        if (ctx == null) return;
        long now = System.currentTimeMillis();
        long minInterval = force ? 2L * 60L * 1000L : 6L * 3600L * 1000L;
        if (now - lastRemoteArchiveFetchMs < minInterval) return;
        lastRemoteArchiveFetchMs = now;
        new Thread(() -> fetchRemoteAlertArchive(ctx),
                "appleweather-alert-archive").start();
    }

    private static void fetchRemoteAlertArchive(Context ctx) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(ALERT_ARCHIVE_URL).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            String text = new String(c.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            mergeAlertArchive(ctx,
                    new JSONObject(text).optJSONArray("entries"));
        } catch (Throwable t) {
            Util.log("samsung alert archive remote fetch failed: " + t);
        }
    }

    // v7.1.23: 发布单位 + 发布时间 line. Samsung entity carries
    // issueTime=0 / no publisher (实测 2026-12-25), so the full
    // text cache is the real source: title starts with the
    // issuing 气象台, body first line is 发布日期：ISO. When
    // neither has it (full text expired/withdrawn), say so
    // plainly instead of inventing a time.
    private static String alertMetaHtml(String pub, String when) {
        String p = pub == null || pub.trim().isEmpty()
                ? "源数据未提供" : pub.trim();
        String w = when == null || when.trim().isEmpty()
                ? "源数据未提供" : when.trim();
        return "<div class='meta'>发布单位：" + esc(p)
                + "<br>发布时间：" + esc(w) + "</div>";
    }

    private static String alertPublisher(String title, String body) {
        for (String s : new String[]{title, body}) {
            if (s == null) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("([\\u4e00-\\u9fa5]{2,20}气象台)")
                    .matcher(s);
            if (m.find()) return m.group(1);
        }
        return "";
    }

    private static String alertPublishTime(String body) {
        if (body == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("发布日期：(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2})")
                .matcher(body);
        if (m.find()) return m.group(1) + "-" + m.group(2) + "-"
                + m.group(3) + " " + m.group(4) + ":" + m.group(5);
        m = java.util.regex.Pattern
                .compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})日(\\d{1,2})时(\\d{1,2})分")
                .matcher(body);
        if (m.find()) return String.format(java.util.Locale.US,
                "%s-%02d-%02d %02d:%02d", m.group(1),
                Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)),
                Integer.parseInt(m.group(4)),
                Integer.parseInt(m.group(5)));
        return "";
    }

    private static String fmtAlertTime(long ms) {
        try {
            return java.time.Instant.ofEpochMilli(ms)
                    .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                    .format(java.time.format.DateTimeFormatter
                            .ofPattern("yyyy-MM-dd HH:mm"));
        } catch (Throwable t) { return ""; }
    }

    // standard official 说明/防御指南 by alert type (fallback
    // when the issuing station's full text is not yet cached)
    private static String alertGuide(String kw, String desc) {
        if (kw.contains("道路结冰")) return "说明\n"
            + "当路表温度低于0℃，出现降水，12小时内可能出现对交通有影响的道路结冰。\n"
            + "防御指南\n"
            + "1、交通、公安等部门要按照职责做好道路结冰应对准备工作；\n"
            + "2、驾驶人员应当注意路况，安全行驶；\n"
            + "3、行人外出尽量少骑自行车，注意防滑。";
        if (kw.contains("大雾")) return "说明\n"
            + "12小时内可能出现能见度小于500米的雾，或者已经出现能见度小于500米、大于等于200米的雾并将持续。\n"
            + "防御指南\n"
            + "1、有关部门和单位按照职责做好防雾准备工作；\n"
            + "2、机场、高速公路、轮渡码头等单位加强交通管理，保障安全；\n"
            + "3、驾驶人员注意雾的变化，小心驾驶；\n"
            + "4、户外活动注意安全。";
        if (kw.contains("寒潮")) return "防御指南\n"
            + "1、政府及有关部门按照职责做好防寒潮工作；\n"
            + "2、注意添衣保暖，照顾好老、弱、病人；\n"
            + "3、对牲畜、家禽和热带、亚热带水果及有关水产品、农作物等采取防寒措施；\n"
            + "4、做好防风工作。";
        if (kw.contains("大风")) return "防御指南\n"
            + "1、政府及相关部门按照职责做好防大风工作；\n"
            + "2、关好门窗，加固围板、棚架、广告牌等易被风吹动的搭建物；\n"
            + "3、行人注意尽量少骑自行车，刮风时不要在广告牌、临时搭建物等下面逗留；\n"
            + "4、有关部门和单位注意森林、草原等防火。";
        if (kw.contains("暴雪")) return "防御指南\n"
            + "1、政府及有关部门按照职责做好防雪灾和防冻害准备工作；\n"
            + "2、交通、铁路、电力、通信等部门应当进行道路、铁路、线路巡查维护，做好道路清扫和积雪融化准备工作；\n"
            + "3、行人注意防寒防滑，驾驶人员应当采取防滑措施，听从指挥，慢速行驶；\n"
            + "4、农牧区和种养殖业要备足饲料，做好防雪灾和防冻害准备。";
        if (kw.contains("暴雨")) return "防御指南\n"
            + "1、政府及相关部门按照职责做好防暴雨准备工作；\n"
            + "2、学校、幼儿园采取适当措施，保证学生和幼儿安全；\n"
            + "3、驾驶人员应当注意道路积水和交通阻塞，确保安全；\n"
            + "4、检查城市、农田、鱼塘排水系统，做好排涝准备。";
        return "请关注当地气象台发布的最新预警信息，做好防范。";
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void injectWebTemps(android.webkit.WebView wv,
                                       boolean urlCurrent) {
        try {
            // v7.0.1: ad-hide runs on every detail page even without a
            // fresh Apple snapshot; temp rewrite stays current-city only
            // (temp=9999 sentinel = skip).
            JSONObject snap = freshSnapshot();
            JSONObject cur = snap == null ? null : snap.optJSONObject("current");
            JSONArray daily = snap == null ? null : snap.optJSONArray("daily");
            int temp = cur == null ? 9999 : (int) Math.round(cur.optDouble("tempC"));
            int feels = cur != null && cur.has("feelsC")
                    ? (int) Math.round(guardedFeels(cur, daily,
                            System.currentTimeMillis())) : temp;
            int max = temp, min = temp;
            if (daily != null && daily.length() > 0) {
                JSONObject d0 = todayDaily(daily);
                if (d0 != null) {
                    if (d0.has("maxC")) max = (int) Math.round(d0.optDouble("maxC"));
                    if (d0.has("minC")) min = (int) Math.round(d0.optDouble("minC"));
                }
            }
            String city = lastCurrentCity == null ? "" : lastCurrentCity.replace("'", "");
            double snapLat = snap == null ? Double.NaN : snap.optDouble("lat", Double.NaN);
            double snapLon = snap == null ? Double.NaN : snap.optDouble("lon", Double.NaN);
            // v1.8: H5 uses ℃ (U+2103) single glyph, not °C; v1.7 regex
            // never matched (log 2026-12-24: js injected x4, DOM unchanged).
            // Rewrite: main temp = largest-font pure-number/℃ element,
            // range = a℃/b℃, feels = ℃ node near 体感温度 label.
            // MutationObserver + interval re-apply vs Vue re-render.
            // Return hit count string for log verification.
            // v1.9 (bug 2026-12-24 08:17 screenshot): v1.8 JS DID hit
            // main:-23->-14@56.16 at 08:14, but screenshot later showed
            // -23 again: H5 SPA tab switch / late Vue re-render restored
            // native temp, 8s log already "nocity" (tab without city
            // header), observer on body missed body replacement.
            // Fixes: city confirmed once per document stays confirmed
            // (SPA tabs), observer on documentElement, 1.5s interval,
            // Java re-injects up to 120s. ONLY main temp rewritten:
            // range stays native -15/-31 = 15-day page (user: accurate),
            // shadow feels-like -29 untouched, range/feels never hit
            // in v1.8 anyway (separate DOM nodes).
            String js = "(function(){try{"
                    + "if(!document.body)return 'nobody';"
                    + (urlCurrent ? "window.__appleCityOk=1;" : "")
                    + "if('" + city + "'&&document.body.innerText.indexOf('" + city + "')>=0)"
                    + "window.__appleCityOk=1;"
                    + "window.__appleVals={t:" + temp + "};"
                    + "function hideAds(){var n=0;try{var KW=['大家都在看','广告','推广','推荐阅读','热门推荐','猜你喜欢','相关推荐','精选推荐','资讯','新闻','下载APP','下载App','打开APP','打开App','关注我们','版权所有','备案号','信息流','热搜','排行榜','视频推荐','直播'];var WK=['实况','逐小时','15日','生活指数','日出日落','天气地图','体感温度','空气质量','降水','湿度','气压','紫外线','能见度','风向','风力'];function hasW(t){for(var i=0;i<WK.length;i++)if(t.indexOf(WK[i])>=0)return true;return false;}function hide(e){if(e&&e.style&&e.style.display!=='none'){e.style.setProperty('display','none','important');n++;}}var fr=document.querySelectorAll('iframe');for(var i=0;i<fr.length;i++)hide(fr[i]);var all=document.body.querySelectorAll('*');for(var i=0;i<all.length;i++){var e=all[i];var ci=((e.className&&e.className.toString)?e.className.toString():'')+' '+(e.id||'');if(/(^|[-_ ])(ad|ads|advert|banner|promo|promotion|recommend|news|feed|popup|modal|download|float|hongbao|redpacket)([-_ ]|$)/i.test(ci)){var t=e.innerText||'';if(!hasW(t)||t.length<80)hide(e);}}for(var i=0;i<all.length;i++){var e=all[i];if(e.children.length>0)continue;var tx=(e.textContent||'').trim();if(!tx||tx.length>40)continue;var hit=false;for(var k=0;k<KW.length;k++)if(tx.indexOf(KW[k])>=0){hit=true;break;}if(!hit)continue;var cur=e;for(var d=0;d<7&&cur&&cur.parentElement&&cur.parentElement!==document.body;d++){var par=cur.parentElement;var pt=par.innerText||'';if(hasW(pt)&&pt.length>120)break;cur=par;}hide(cur);}for(var i=0;i<all.length;i++){var e=all[i];try{var st=getComputedStyle(e);if(st.position==='fixed'||st.position==='sticky'){var t=e.innerText||'';if(/下载|打开|广告|推广|关注|红包|领取/.test(t)&&!hasW(t))hide(e);}}catch(_){}}}catch(_){}return n;}"

                    // v7.1 (2026-12-24 user screenshot): weather-map tab
                    // still Beijing. Root cause: H5 URL cityId=
                    // Z_EXAMPLE_CITYID is provider fallback code that
                    // renders Beijing server-side (verified: unknown
                    // cityId -> Beijing page); l=lon+888,lat+888 in URL
                    // is correct but map tab centres by cityId.
                    // Fix in-page: rename every Beijing text node,
                    // record API requests, find map object and
                    // re-centre on snapshot coords, diag in log.
                    + "window.__appleLat=" + snapLat + ";window.__appleLon=" + snapLon + ";"
                    + "function hookNet(){if(window.__appleNet)return;window.__appleNet=1;window.__appleReq=[];"
                    + "function rec(u){try{u=String(u);if(window.__appleReq.length<40&&window.__appleReq.indexOf(u)<0)window.__appleReq.push(u);}catch(_){}}"
                    + "try{var of=window.fetch;if(of)window.fetch=function(u,o){rec(u&&u.url?u.url:u);return of.apply(this,arguments);};}catch(_){}"
                    + "try{var oo=XMLHttpRequest.prototype.open;XMLHttpRequest.prototype.open=function(m,u){rec(u);return oo.apply(this,arguments);};}catch(_){}}"
                    + "function fixCity(){var n=0;try{if(document.title.indexOf('北京')>=0)document.title=document.title.split('北京市').join('" + city + "').split('北京').join('" + city + "');"
                    + "var w=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);var node;"
                    + "while(node=w.nextNode()){var t=node.nodeValue;if(t&&t.indexOf('北京')>=0){node.nodeValue=t.split('北京市').join('" + city + "').split('北京').join('" + city + "');n++;}}}catch(_){}return n;}"
                    + "function recenter(){var done=[];try{var la=window.__appleLat,lo=window.__appleLon;"
                    + "function tryMap(m,name){if(!m||typeof m!=='object')return;"
                    + "try{if(typeof m.setCenter==='function'){m.setCenter([lo,la]);done.push(name+':setCenter');}}catch(_){}"
                    + "try{if(typeof m.setView==='function'){var z=9;try{z=m.getZoom?m.getZoom():9;}catch(_){}m.setView([la,lo],z);done.push(name+':setView');}}catch(_){}"
                    + "try{if(typeof m.panTo==='function'&&typeof m.setCenter!=='function'&&typeof m.setView!=='function'){m.panTo([lo,la]);done.push(name+':panTo');}}catch(_){}}"
                    + "var keys=Object.keys(window);for(var i=0;i<keys.length;i++){var k=keys[i];"
                    + "if(!/map|amap|leaflet/i.test(k))continue;try{tryMap(window[k],k);}catch(_){}}"
                    + "var els=document.querySelectorAll('[class*=map],[id*=map],[class*=Map],[id*=Map]');"
                    + "for(var j=0;j<els.length;j++){var e=els[j];"
                    + "for(var key in e){try{var val=e[key];if(val&&typeof val==='object'&&(typeof val.setCenter==='function'||typeof val.setView==='function'))tryMap(val,'el.'+key);}catch(_){}}"
                    + "try{var vue=e.__vue__||e.__vue_app__;if(vue)tryMap(vue,'vue');}catch(_){}}"
                    + "}catch(_){}return done.join(',');}"
                    + "function diag(){try{var res=performance.getEntriesByType('resource').map(function(r){return r.name;})"
                    + ".filter(function(u){return /zuimei|api|map|radar|rain|snow/i.test(u);}).slice(-12).join(' | ');"
                    + "var g=Object.keys(window).filter(function(k){return /map|amap|leaflet|vue/i.test(k);}).slice(0,20).join(',');"
                    + "return ' href='+location.href+' globals='+g+' req='+(window.__appleReq||[]).join(' | ')+' res='+res;}catch(e){return ' diagerr='+e.message;}}"
                    + "function apply(){var v=window.__appleVals;hookNet();"
                    + "if(!document.body)return 'nobody';"
                    + (urlCurrent ? "window.__appleCityOk=1;" : "")
                    + "if('" + city + "'&&document.body.innerText.indexOf('" + city + "')>=0)"
                    + "window.__appleCityOk=1;"
                    + "var ads=hideAds();"
                    + "if(!window.__appleCityOk||v.t>9000)return 'nocity ads='+ads;"
                    // v3.1: provider fallback header 北京市 on the
                    // il=1 current page -> rename to current city.
                    + (urlCurrent
                        ? "var fixed=fixCity();var rc=recenter();"
                        : "var fixed=0;var rc='';")
                    + "var els=document.body.querySelectorAll('*');"
                    + "var best=null,bestSize=0;"
                    + "for(var i=0;i<els.length;i++){var e=els[i];"
                    + "if(e.children.length>0)continue;"
                    + "var tx=(e.textContent||'').trim();"
                    + "if(!/^-?\\d+(℃|°C?)?$/.test(tx))continue;"
                    + "var fs=parseFloat(getComputedStyle(e).fontSize)||0;"
                    + "if(fs>bestSize){best=e;bestSize=fs;}}"
                    + "if(!best)return 'nomain fixed='+fixed+' rc='+rc+diag();"
                    + "var bt=best.textContent.trim();"
                    + "if(parseInt(bt,10)!==v.t)"
                    + "best.textContent=bt.replace(/-?\\d+/,String(v.t));"
                    + "var it=document.body.innerText||'';"
                    + "return 'main:'+bt+'->'+best.textContent.trim()+'@'+bestSize"
                    + "+' ads='+ads+' beijing='+(it.indexOf('北京市')>=0)"
                    + "+' adtext='+(it.indexOf('大家都在看')>=0)"
                    + "+' city='+(it.indexOf('" + city + "')>=0)"
                    + "+' fixed='+fixed+' rc='+rc+diag();}"
                    + "var r=apply();"
                    + "if(!window.__appleObs19){window.__appleObs19=1;"
                    + "new MutationObserver(function(){"
                    + "clearTimeout(window.__appleT);"
                    + "window.__appleT=setTimeout(apply,200);})"
                    + ".observe(document.documentElement,"
                    + "{childList:true,subtree:true,characterData:true});"
                    + "setInterval(apply,1500);}"
                    + "return 'hits='+r;"
                    + "}catch(e){return 'err:'+e.message;}})()";
            wv.evaluateJavascript(js, value ->
                    Util.log("samsung web detail js result=" + value));
            Util.log("samsung web detail js injected temp=" + temp
                    + " feels=" + feels + " max=" + max + " min=" + min
                    + " city=" + city);
        } catch (Throwable t) { Util.log("samsung web inject failed: " + t); }
    }

    // v1.3: snapshot arrives by push broadcast (provider may be
    // visibility-filtered). Cache in memory + daemonapp filesDir.
    private static void ensurePushReceiver(Context ctx) {
        if (receiverRegistered) return;
        receiverRegistered = true;
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try {
                        String payload = i.getStringExtra("payload");
                        if (payload == null || payload.isEmpty()) return;
                        pushedPayload = payload;
                        java.io.File f = new java.io.File(c.getFilesDir(), "apple_snapshot.json");
                        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                            out.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                        Util.log("samsung push snapshot received len=" + payload.length());
                    } catch (Throwable e) { Util.log("samsung push receive failed: " + e); }
                }
            };
            IntentFilter filter = new IntentFilter(Util.ACTION_PUSH);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(r, filter);
            }
            Util.log("samsung push receiver registered");
        } catch (Throwable e) {
            receiverRegistered = false;
            Util.log("samsung push receiver register failed: " + e);
        }
    }

    // v1.5: FileObserver on the bridged file (CLOSE_WRITE/MOVED_TO from
    // the root bridge script) preloads the parsed snapshot into memory so
    // the next Weather construction injects without file I/O delay.
    private static void ensureBridgeObserver(final Context ctx) {
        if (bridgeObserver != null) return;
        try {
            final String dir = ctx.getFilesDir().getAbsolutePath();
            android.os.FileObserver fo = new android.os.FileObserver(dir,
                    android.os.FileObserver.CLOSE_WRITE
                            | android.os.FileObserver.MOVED_TO) {
                @Override public void onEvent(int event, String path) {
                    if (!"apple_forecast.json".equals(path)) return;
                    try {
                        java.io.File f = new java.io.File(dir, "apple_forecast.json");
                        if (!f.exists() || f.length() == 0 || f.length() > 4_000_000L) return;
                        String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                                java.nio.charset.StandardCharsets.UTF_8);
                        JSONObject snap = ForecastConvert.convert(text);
                        if (snap != null) {
                            bridgedCache = snap;
                            cachedSnapMtime = f.lastModified();
                            cachedSnapLen = f.length();
                            cachedSnapCheckMs = System.currentTimeMillis();
                            updateFooterViews(
                                    snap.optLong("updatedAtMs", 0));
                            Util.log("samsung bridge observer updated cache ageMin="
                                    + ((System.currentTimeMillis()
                                            - snap.optLong("updatedAtMs", 0)) / 60000));
                        }
                    } catch (Throwable e) {
                        Util.log("samsung bridge observer failed: " + e);
                    }
                }
            };
            fo.startWatching();
            bridgeObserver = fo;
            Util.log("samsung bridge observer watching " + dir);
        } catch (Throwable e) {
            Util.log("samsung bridge observer start failed: " + e);
        }
    }

    // v7.1.35: memoized snapshot reader. Checks file stat (mtime/len)
    // and reuses bridgedCache without disk I/O or JSON re-parsing on
    // every TextView.setText / getter call.
    private static JSONObject readSnapshot(Context ctx) {
        ensurePushReceiver(ctx);
        ensureBridgeObserver(ctx);
        long now = System.currentTimeMillis();
        JSONObject best = bridgedCache;
        java.io.File primary = new java.io.File(ctx.getFilesDir(), "apple_forecast.json");
        if (best != null && now - cachedSnapCheckMs < 2_000L) {
            return best;
        }
        cachedSnapCheckMs = now;
        if (best != null && primary.exists()
                && primary.lastModified() == cachedSnapMtime
                && primary.length() == cachedSnapLen) {
            return best;
        }
        long prevUpdated = best == null ? 0L : best.optLong("updatedAtMs", 0L);
        String bestSrc = best == null ? null : "root-bridge cache";
        String[] forecastPaths = {
                primary.getAbsolutePath(),
                "/data/local/tmp/apple_forecast.json",
                "/data/data/" + Util.PKG_HELLO + "/files/forecast.json",
        };
        for (String path : forecastPaths) {
            try {
                java.io.File f = new java.io.File(path);
                if (!f.exists() || f.length() == 0 || f.length() > 4_000_000L) continue;
                String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                JSONObject snap = ForecastConvert.convert(text);
                if (snap != null && (best == null
                        || snap.optLong("updatedAtMs", 0) >= best.optLong("updatedAtMs", 0))) {
                    best = snap;
                    bestSrc = "root-bridge " + path;
                    if (path.equals(primary.getAbsolutePath())) {
                        cachedSnapMtime = f.lastModified();
                        cachedSnapLen = f.length();
                    }
                    break;
                }
            } catch (Throwable ignored) {}
        }
        // 2) v1.4 fallback: push broadcast cache / local snapshot / provider
        try {
            String payload = pushedPayload;
            if (payload == null) {
                java.io.File f = new java.io.File(ctx.getFilesDir(), "apple_snapshot.json");
                if (f.exists() && f.length() > 0 && f.length() < 4_000_000L) {
                    payload = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8);
                }
            }
            if (payload != null) {
                JSONObject snap = new JSONObject(payload);
                if (best == null
                        || snap.optLong("updatedAtMs", 0) > best.optLong("updatedAtMs", 0)) {
                    best = snap;
                    bestSrc = "push/file";
                }
            }
        } catch (Throwable ignored) {}
        if (best == null) {
            try (Cursor c = ctx.getContentResolver().query(BridgeProvider.URI_SNAPSHOT, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String payload = c.getString(0);
                    if (payload != null) { best = new JSONObject(payload); bestSrc = "provider"; }
                }
            } catch (Throwable ignored) {}
        }
        if (best != null) {
            bridgedCache = best;
            long curUpdated = best.optLong("updatedAtMs", 0L);
            if (curUpdated > prevUpdated && prevUpdated > 0) {
                updateFooterViews(curUpdated);
            }
            if (curUpdated != prevUpdated || now - lastSnapLogMs > 60_000L) {
                lastSnapLogMs = now;
                long ageMin = (now - curUpdated) / 60000;
                Util.log("samsung snapshot src=" + bestSrc + " ageMin=" + ageMin);
            }
        }
        return best;
    }

    private static void inject(Object weather) throws Exception {
        if (weather == null) return;
        synchronized (DONE) {
            if (DONE.contains(weather)) return;
            DONE.add(weather);
        }
        Context ctx = Util.currentContext();
        if (ctx == null) return;
        if (!legacyCleaned) {
            legacyCleaned = true;
            try {
                java.io.File[] fs = ctx.getFilesDir().listFiles();
                if (fs != null) for (java.io.File f : fs) {
                    if (f.getName().toLowerCase().contains("qweather")) f.delete();
                }
            } catch (Throwable ignored) {}
        }

        Object location = Util.get(weather, "location");
        double lat = Double.NaN, lon = Double.NaN;
        String city = null;
        String locKey = null, locId = null, state = null;
        Object priority = null;
        if (location != null) {
            Float la = Util.asFloat(Util.get(location, "latitude"));
            Float lo = Util.asFloat(Util.get(location, "longitude"));
            if (la != null) lat = la;
            if (lo != null) lon = lo;
            city = Util.asString(Util.get(location, "cityName"));
            locKey = Util.asString(Util.get(location, "key"));
            locId = Util.asString(Util.get(location, "id"));
            state = Util.asString(Util.get(location, "stateName"));
            priority = Util.get(location, "priority");
        }
        // v3.9: capture Samsung official alerts for Apple UI (user:
        // 预警调用三星自己的). Current-location entry only; runs even
        // if Apple snapshot is stale so alerts never depend on Apple src.
        if ((locKey != null && locKey.contains("current"))
                || (locId != null && locId.contains("current"))) {
            captureAlerts(ctx, weather, city);
        }
        // v7.1.2 (user: system-level kill zuimeitianqi): strip BW H5
        // entry points from every Weather object so detail taps stay
        // native; runs regardless of Apple snapshot freshness.
        stripZuimei(weather);
        JSONObject snap = readSnapshot(ctx);
        // v7.1.35: city guard BEFORE snapshot freshness check so saved
        // cities still receive cached OM data even if Apple snapshot
        // is temporarily stale or offline.
        boolean isCurrent = (locKey != null && locKey.contains("current"))
                || (locId != null && locId.contains("current"));
        boolean explicitSaved = !isCurrent && (
                (locKey != null && !locKey.isEmpty())
                || (locId != null && !locId.isEmpty()));
        if (explicitSaved) {
            injectSavedCity(ctx, weather, city, lat, lon);
            return;
        }
        if (snap == null) { Util.log("samsung: no apple snapshot yet, fallback"); return; }
        long age = System.currentTimeMillis() - snap.optLong("updatedAtMs", 0);
        if (age > 60_000L) requestRefresh(ctx);
        long ttl = isOffline(ctx) ? 12L * 3600L * 1000L : Util.SNAPSHOT_TTL_MS;
        if (age < 0 || age > ttl) {
            Util.log("samsung: snapshot stale ageMin=" + (age / 60000) + ", fallback");
            return;
        }
        JSONObject cur = snap.optJSONObject("current");
        if (cur == null || !cur.has("tempC")) return;
        JSONArray daily = snap.optJSONArray("daily");

        // v7.1.35: tighten fallback nearSnapshot (25km, only when both
        // locKey and locId are empty). Previously 100km allowed nearby
        // saved cities (~95km away) to receive current-city Apple temp!
        double snapLat = snap.optDouble("lat", Double.NaN);
        double snapLon = snap.optDouble("lon", Double.NaN);
        boolean nearSnapshot = false;
        double distKm = -1;
        if (!isCurrent && !Double.isNaN(lat) && !Double.isNaN(lon)
                && !Double.isNaN(snapLat) && !Double.isNaN(snapLon)
                && (lat != 0 || lon != 0)) {
            distKm = haversineKm(lat, lon, snapLat, snapLon);
            nearSnapshot = distKm <= 25.0;
        }
        if (!isCurrent && !nearSnapshot) {
            injectSavedCity(ctx, weather, city, lat, lon);
            return;
        }
        // v7.1.15: yesterday + OM supplement for current city
        ensureOm(ctx, snapLat, snapLon);

        Object currentObs = Util.get(weather, "currentObservation");
        Object condition = currentObs == null ? null : Util.get(currentObs, "condition");

        long now = System.currentTimeMillis();
        if (now - lastSampleLogMs > 5 * 60 * 1000L) {
            lastSampleLogMs = now;
            logSample(weather, condition, city, lat, lon, cur, age);
        }

        // v2.0 (user 2026-12-24): restore Apple hourly + daily injection
        // (v1.5 minimal only-current made later days fall back to Samsung
        // native, user不满). Current-location city only (guard above).
        // Icon/text/indexes/alerts/AQI stay Samsung native.
        if (condition != null) {
            Util.set(condition, "temp", (float) cur.optDouble("tempC"));
            if (cur.has("feelsC")) {
                Util.set(condition, "feelsLikeTemp", (float) guardedFeels(
                        cur, daily, System.currentTimeMillis()));
            }
            // v7.1.29: icon/text/day-night from Apple (was native
            // 多云 + night background at noon, Apple clear)
            applyIconDayNight(condition,
                    currentObs == null ? null : Util.get(currentObs, "time"),
                    cur, daily, System.currentTimeMillis());
            try {
                String nar0 = Util.asString(Util.get(condition, "narrative"));
                String wt = weatherTextFor(iconNumFor(
                        cur.optString("icon", ""),
                        cur.has("cloudCover")
                                ? (cur.optDouble("cloudCover") > 1.5
                                        ? cur.optDouble("cloudCover") / 100.0
                                        : cur.optDouble("cloudCover"))
                                : Double.NaN,
                        appleIsDay(daily, System.currentTimeMillis(),
                                cur.optString("icon", ""))));
                if (nar0 != null && !wt.isEmpty()) {
                    String nar1 = nar0.replaceFirst(
                            "当前(晴|多云|阴|雾|雨|雪|雷阵雨)",
                            "当前" + wt);
                    if (wt.equals("晴")) {
                        nar1 = nar1.replace("一直多云", "一直晴")
                                .replace("以多云为主", "以晴为主");
                    }
                    Util.set(condition, "narrative", nar1);
                }
            } catch (Throwable ignored) {}
            // visibility tile = Apple actual km (v7.1.30 both lists
            // + levelText, was still 无限制 with value only)
            try {
                if (cur.has("visibilityKm")) {
                    setVisibilityTile(condition, currentObs,
                            cur.optDouble("visibilityKm"));
                }
            } catch (Throwable ignored) {}
            if (daily != null && daily.length() > 0) {
                JSONObject d0 = todayDaily(daily);
                if (d0 != null) {
                    if (d0.has("maxC")) Util.set(condition, "maxTemp", (float) d0.optDouble("maxC"));
                    if (d0.has("minC")) Util.set(condition, "minTemp", (float) d0.optDouble("minC"));
                    // v7.1.18 narrative temp-diff must match Apple
                    // high/low above (self-check 2026-12-24 21:12:
                    // narrative said 10C, high -8 / low -15 = 7C).
                    // Rewrite only the diff number, keep the rest.
                    if (d0.has("maxC") && d0.has("minC")) {
                        String nar = Util.asString(
                                Util.get(condition, "narrative"));
                        if (nar != null && nar.contains("昼夜温差")) {
                            int diff = (int) Math.round(d0.optDouble("maxC"))
                                    - (int) Math.round(d0.optDouble("minC"));
                            Util.set(condition, "narrative", nar.replaceAll(
                                    "昼夜温差\\s*-?\\d+(\\.\\d+)?",
                                    "昼夜温差" + diff));
                        }
                    }
                }
            }
        }

        // v7.1.5 (user): 已更新时间跟刷新一起变 — sync update/publish
        // times to Apple snapshot fetchedAt so footer time advances
        // every refresh instead of staying at old BW cache time.
        try {
            long fetchedAt = snap.optLong("updatedAtMs", 0);
            if (fetchedAt > 0) {
                if (location != null) Util.set(location, "updateTime", fetchedAt);
                Object ft = currentObs == null ? null : Util.get(currentObs, "time");
                if (ft != null) {
                    Util.set(ft, "updateTime", fetchedAt);
                    Util.set(ft, "publishTime", fetchedAt);
                    Util.set(ft, "expireTime", fetchedAt + 30L * 60L * 1000L);
                }
                Util.log("samsung updatedTime synced fetchedAt=" + fetchedAt);
            }
        } catch (Throwable t) {
            Util.log("samsung updatedTime sync failed: " + t);
        }

        JSONObject omCur = null;
        try {
            omCur = readOm(ctx, snapLat, snapLon);
            JSONObject y = omDaily(omCur, java.time.LocalDate.now(
                    java.time.ZoneId.of("Asia/Shanghai")).minusDays(1).toString());
            if (y != null && condition != null) {
                Util.set(condition, "yesterdayMaxTemp", (float) y.optDouble("maxC"));
                Util.set(condition, "yesterdayMinTemp", (float) y.optDouble("minC"));
                Util.log("samsung yesterday fixed max=" + y.optDouble("maxC")
                        + " min=" + y.optDouble("minC"));
            }
        } catch (Throwable t) { Util.log("samsung yesterday fix failed: " + t); }
        // v7.1.35: inject Apple UV tile both day and night (both
        // condition and currentObs indexLists) so tile == detail.
        try {
            if (cur.has("uv")) {
                double uvv = Math.max(0, cur.optDouble("uv", 0));
                int uvi = (int) Math.round(uvv);
                String uvl = uvLabel(uvv);
                for (Object holder : new Object[]{condition, currentObs}) {
                    List<Object> idxs = holder == null ? null
                            : Util.asList(Util.get(holder, "indexList"));
                    if (idxs != null) for (Object ix : idxs) {
                        if (ix == null) continue;
                        Object tp = Util.get(ix, "type");
                        int t = tp instanceof Number
                                ? ((Number) tp).intValue() : -1;
                        if (t == 1) {
                            Util.set(ix, "value", (float) uvv);
                            Util.set(ix, "level", uvi);
                            Util.set(ix, "levelText", uvl);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        // v7.1.35: align current-city wind tile + hourly wind bar with
        // Apple primary (OM fallback only for missing speed/direction),
        // matching Wind Detail page and strictly Beaufort grade.
        List<JSONObject> omH2 = omCur == null
                ? Collections.emptyList() : omHourly(omCur);
        try {
            JSONObject near2 = nearestOmHour(omH2, System.currentTimeMillis());
            double wKmh = cur.has("windKmh") ? cur.optDouble("windKmh", 0)
                    : (near2 != null ? near2.optDouble("windKmh", Double.NaN) : Double.NaN);
            String wDir = cur.optString("windBearingCode", "");
            if (wDir.isEmpty() && cur.has("windBearing")) {
                wDir = windDirCode(cur.optDouble("windBearing"));
            }
            if (wDir.isEmpty() && near2 != null && near2.has("windDir")) {
                wDir = windDirCode(near2.optDouble("windDir"));
            }
            if (!Double.isNaN(wKmh)) {
                setWindIndexValues(condition, currentObs, wKmh, wDir);
            }
        } catch (Throwable ignored) {}
        injectHourlyDaily(weather, snap, omCur, omH2);

        if (isCurrent && city != null) lastCurrentCity = city;
        // alerts: keep Samsung native, never overwrite
        Util.log("samsung injected apple tempC=" + cur.optDouble("tempC")
                + " city=" + city + " key=" + locKey
                + " isCurrent=" + isCurrent + " distKm=" + distKm
                + " ageMin=" + (age / 60000));
    }

    private static void stripZuimei(Object weather) {
        try {
            // v7.1.5 (user): footer provider label must read 三星天气,
            // never 最美天气 (old BW cache) — set on every Weather.
            Util.set(weather, "providerName", "三星天气");
            int n = 0;
            for (String f : new String[]{"webMenus", "videos", "todayStories",
                    "lifeStyleContent"}) {
                Object v = Util.get(weather, f);
                if (v instanceof List && !((List<?>) v).isEmpty()) {
                    Util.set(weather, f, new ArrayList<>());
                    n++;
                }
            }
            Object links = Util.get(weather, "links");
            if (links instanceof java.util.Map
                    && !((java.util.Map<?, ?>) links).isEmpty()) {
                Util.set(weather, "links", new java.util.HashMap<>());
                n++;
            }
            Object cur = Util.get(weather, "currentObservation");
            if (cur != null && Util.get(cur, "webUrl") != null) {
                Util.set(cur, "webUrl", "https://samsung-h5.zuimeitianqi.com/page/zh/today.html"); n++;
            }
            for (String f : new String[]{"hourlyObservations", "dailyObservations"}) {
                List<Object> obs = Util.asList(Util.get(weather, f));
                String page = f.startsWith("hourly") ? "hourly.html" : "daily.html";
                if (obs != null) for (Object o : obs) {
                    if (o != null) {
                        Util.set(o, "webUrl",
                                "https://samsung-h5.zuimeitianqi.com/page/zh/" + page);
                        n++;
                    }
                }
            }
            // v7.1.14: per-section detail urls (all were today.html,
            // every submodule opened same page)
            if (cur != null) {
                List<Object> idxs = Util.asList(Util.get(cur, "indexList"));
                if (idxs != null) for (Object ix : idxs) {
                    if (ix == null) continue;
                    Object tp = Util.get(ix, "type");
                    int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
                    String page;
                    switch (t) {
                        case 1: page = "uv.html"; break;
                        case 27: page = "humidity.html"; break;
                        case 18: page = "wind.html"; break;
                        case 58: page = "pressure.html"; break;
                        case 59: page = "dew.html"; break;
                        case 24: page = "visibility.html"; break;
                        case 16: case 17: case 26: page = "aqi.html"; break;
                        case 13: case 14: page = "sun.html"; break;
                        case 55: case 56: case 57: page = "moon.html"; break;
                        case 46: case 47: case 48: page = "precip.html"; break;
                        default: page = "today.html";
                    }
                    Util.set(ix, "webUrl",
                            "https://samsung-h5.zuimeitianqi.com/page/zh/" + page);
                    n++;
                }
            }
            // v7.1.35: drop expired alerts cleanly (mutable copy so
            // Kotlin EmptyList never throws UnsupportedOperationException)
            try {
                List<Object> alerts = Util.asList(Util.get(weather, "alerts"));
                if (alerts != null && !alerts.isEmpty()) {
                    long nowMs = System.currentTimeMillis();
                    List<Object> kept = new ArrayList<>(alerts.size());
                    for (Object a : alerts) {
                        if (a == null) continue;
                        if (isAlertExpired(a, nowMs)) continue;
                        kept.add(a);
                    }
                    if (kept.size() != alerts.size()) {
                        Util.set(weather, "alerts", kept);
                        Util.log("samsung expired alerts dropped "
                                + alerts.size() + "->" + kept.size());
                    }
                }
            } catch (Throwable t) {
                Util.log("samsung alert expire filter failed: " + t);
            }
            // v7.1.16 hourly from current hour: drop past obs (mutable copy)
            try {
                List<Object> hObs = Util.asList(Util.get(weather, "hourlyObservations"));
                long floor = System.currentTimeMillis() / 3600000L * 3600000L;
                if (hObs != null && !hObs.isEmpty()) {
                    List<Object> kept = new ArrayList<>(hObs.size());
                    for (Object o : hObs) {
                        if (o != null && obsEpochMs(o) > 0
                                && obsEpochMs(o) < floor) continue;
                        kept.add(o);
                    }
                    if (kept.size() != hObs.size()) {
                        Util.set(weather, "hourlyObservations", kept);
                        Util.log("samsung hourly trimmed past "
                                + hObs.size() + "->" + kept.size());
                    }
                }
            } catch (Throwable t) {
                Util.log("samsung hourly trim failed: " + t);
            }
            // v7.1.25: drop daily obs before system today (mutable copy)
            try {
                List<Object> dObs = Util.asList(
                        Util.get(weather, "dailyObservations"));
                java.time.ZoneId zone = java.time.ZoneId.systemDefault();
                String today = java.time.LocalDate.now(zone).toString();
                if (dObs != null && !dObs.isEmpty()) {
                    List<Object> kept = new ArrayList<>(dObs.size());
                    for (Object o : dObs) {
                        if (o != null) {
                            long ep = obsEpochMs(o);
                            if (ep > 0) {
                                String date = java.time.Instant.ofEpochMilli(ep)
                                        .atZone(zone).toLocalDate().toString();
                                if (date.compareTo(today) < 0) continue;
                            }
                        }
                        kept.add(o);
                    }
                    if (kept.size() != dObs.size()) {
                        Util.set(weather, "dailyObservations", kept);
                        Util.log("samsung daily trimmed past "
                                + dObs.size() + "->" + kept.size());
                    }
                }
            } catch (Throwable t) {
                Util.log("samsung daily trim failed: " + t);
            }
            // v7.1.17 AQI tile progress overflow: level was 131 and
            // v7.1.16 normalized cur.indexList (wrong list, bar stayed
            // full yellow). Real list is cur.condition.indexList.
            try {
                if (cur != null) {
                    Object cond2 = Util.get(cur, "condition");
                    List<Object> idxs2 = cond2 == null ? null
                            : Util.asList(Util.get(cond2, "indexList"));
                    if (idxs2 == null) idxs2 =
                            Util.asList(Util.get(cur, "indexList"));
                    if (idxs2 != null) for (Object ix : idxs2) {
                        if (ix == null) continue;
                        Object tp = Util.get(ix, "type");
                        int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
                        if (t == 26 || t == 16 || t == 17) {
                            Object v = Util.get(ix, "value");
                            double val = v instanceof Number
                                    ? ((Number) v).doubleValue() : 0;
                            int cat = aqiCategory(val);
                            Util.set(ix, "level", cat);
                            Util.set(ix, "category", cat);
                            if (t == 26) Util.set(ix, "levelText",
                                    aqiLabel(val));
                            String ds = Util.asString(Util.get(ix, "description"));
                            if (ds != null && (ds.contains("微克")
                                    || ds.matches(".*[（(]\\d+[）)].*"))) {
                                Util.set(ix, "description", ds
                                        .replace("(", " ").replace(")", "")
                                        .replace("（", " ").replace("）", ""));
                            }
                            // v7.1.18: levelText may carry "(35)" too
                            String lt2 = Util.asString(Util.get(ix, "levelText"));
                            if (lt2 != null && lt2.matches(".*[（(]\\d+[）)].*")) {
                                Util.set(ix, "levelText", lt2
                                        .replace("(", " ").replace(")", "")
                                        .replace("（", " ").replace("）", ""));
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (n > 0) Util.log("samsung zuimei stripped fields=" + n);
        } catch (Throwable t) {
            Util.log("samsung zuimei strip failed: " + t);
        }
    }

    // v2.0: Apple hourly/daily into Samsung hourlyObservations /
    // dailyObservations, matched by observation epochTime (ForecastTime
    // .epochTime, sec or ms) against snapshot ISO times. Hourly: nearest
    // Apple hour within 45min sets condition.temp/feelsLikeTemp. Daily:
    // same calendar date (Asia/Shanghai) sets dayCondition max/temp and
    // nightCondition min/temp from Apple maxC/minC.
    private static void injectHourlyDaily(Object weather, JSONObject snap,
                                          JSONObject omCached,
                                          List<JSONObject> omHours) {
        try {
            int hHit = 0, dHit = 0;
            String hFirst = "", dFirst = "";
            JSONArray hourly = snap.optJSONArray("hourly");
            List<Object> hObs = Util.asList(Util.get(weather, "hourlyObservations"));
            if (hourly != null && hObs != null) {
                for (Object obs : hObs) {
                    if (obs == null) continue;
                    long epoch = obsEpochMs(obs);
                    if (epoch <= 0) continue;
                    JSONObject best = null;
                    long bestDiff = Long.MAX_VALUE;
                    for (int i = 0; i < hourly.length(); i++) {
                        JSONObject h = hourly.optJSONObject(i);
                        if (h == null || !h.has("tempC")) continue;
                        long t = Util.parseEpochMs(h.optString("time", null));
                        if (t <= 0) continue;
                        long diff = Math.abs(t - epoch);
                        if (diff < bestDiff) { bestDiff = diff; best = h; }
                    }
                    Object cond = Util.get(obs, "condition");
                    if (cond == null) continue;
                    // Hourly wind bar: Apple hourly wind primary, OM fallback
                    JSONObject omNear = null;
                    if (omHours != null && !omHours.isEmpty()) {
                        long bd = Long.MAX_VALUE;
                        for (JSONObject o : omHours) {
                            long d = Math.abs(o.optLong("epochMs") - epoch);
                            if (d < bd) { bd = d; omNear = o; }
                        }
                        if (bd > 45L * 60L * 1000L) omNear = null;
                    }
                    if (best != null && bestDiff <= 45L * 60L * 1000L) {
                        Util.set(cond, "temp", (float) best.optDouble("tempC"));
                        if (best.has("feelsC")) {
                            Util.set(cond, "feelsLikeTemp", (float) guardedFeels(
                                    best, snap.optJSONArray("daily"), epoch));
                        }
                        applyIconDayNight(cond, Util.get(obs, "time"), best,
                                snap.optJSONArray("daily"), epoch);
                        double wKmh = best.has("windKmh")
                                ? best.optDouble("windKmh", Double.NaN)
                                : (omNear != null ? omNear.optDouble("windKmh", Double.NaN)
                                        : Double.NaN);
                        String wDir = best.optString("windBearingCode", "");
                        if (wDir.isEmpty() && best.has("windBearing")) {
                            wDir = windDirCode(best.optDouble("windBearing"));
                        }
                        if (wDir.isEmpty() && omNear != null && omNear.has("windDir")) {
                            wDir = windDirCode(omNear.optDouble("windDir"));
                        }
                        if (!Double.isNaN(wKmh)) {
                            setWindIndexValues(cond, null, wKmh, wDir);
                        }
                        if (hHit == 0) hFirst = "epoch=" + epoch + " tempC=" + best.optDouble("tempC");
                        hHit++;
                    } else if (omNear != null) {
                        setWindIndex(cond, omNear);
                    }
                }
            }
            JSONArray daily = snap.optJSONArray("daily");
            List<Object> dObs = Util.asList(Util.get(weather, "dailyObservations"));
            if (daily != null && dObs != null) {
                java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
                for (Object obs : dObs) {
                    if (obs == null) continue;
                    long epoch = obsEpochMs(obs);
                    if (epoch <= 0) continue;
                    String date = java.time.Instant.ofEpochMilli(epoch)
                            .atZone(zone).toLocalDate().toString();
                    JSONObject match = null;
                    String todayStr = java.time.LocalDate.now(zone).toString();
                    if (date.equals(todayStr)) match = todayDaily(daily);
                    if (match == null) for (int i = 0; i < daily.length(); i++) {
                        JSONObject d = daily.optJSONObject(i);
                        if (d != null && dailyDateKey(d).equals(date)) {
                            match = d; break;
                        }
                    }
                    if (match == null) {
                        match = omDaily(omCached, date);
                        if (match == null) continue;
                    }
                    Object day = Util.get(obs, "dayCondition");
                    Object night = Util.get(obs, "nightCondition");
                    if (match.has("maxC")) {
                        float max = (float) match.optDouble("maxC");
                        if (day != null) {
                            Util.set(day, "maxTemp", max);
                            Util.set(day, "temp", max);
                        }
                        if (night != null) Util.set(night, "maxTemp", max);
                    }
                    if (match.has("minC")) {
                        float min = (float) match.optDouble("minC");
                        if (night != null) {
                            Util.set(night, "minTemp", min);
                            Util.set(night, "temp", min);
                        }
                        if (day != null) Util.set(day, "minTemp", min);
                    }
                    // v7.1.35: explicit day/night flags prevent epoch+12h/+23h
                    // from inverting day/night icons across UTC/local offsets.
                    applyIconDayNight(day, null, match, daily, epoch, Boolean.TRUE);
                    applyIconDayNight(night, null, match, daily, epoch, Boolean.FALSE);
                    if (dHit == 0) dFirst = "date=" + date
                            + " maxC=" + match.optDouble("maxC", Double.NaN)
                            + " minC=" + match.optDouble("minC", Double.NaN);
                    dHit++;
                }
            }
            Util.log("samsung hourly/daily injected hourlyHit=" + hHit
                    + "/" + (hObs == null ? -1 : hObs.size()) + " " + hFirst
                    + " dailyHit=" + dHit
                    + "/" + (dObs == null ? -1 : dObs.size()) + " " + dFirst);
        } catch (Throwable t) {
            Util.log("samsung hourly/daily inject failed: " + t);
        }
    }

    private static long obsEpochMs(Object obs) {
        Object time = Util.get(obs, "time");
        if (time == null) return 0L;
        Object epoch = Util.get(time, "epochTime");
        if (!(epoch instanceof Number)) return 0L;
        long v = ((Number) epoch).longValue();
        if (v > 1_000_000_000_000L) return v;
        if (v > 1_000_000_000L) return v * 1000L;
        return 0L;
    }

    private static double haversineKm(double lat1, double lon1,
                                      double lat2, double lon2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    private static boolean isAlertExpired(Object alert, long nowMs) {
        try {
            Object exp = Util.get(alert, "expireTime");
            long expMs = 0L;
            if (exp instanceof Number) expMs = ((Number) exp).longValue();
            else if (exp != null) {
                try { expMs = Long.parseLong(String.valueOf(exp).trim()); }
                catch (Throwable ignored) { expMs = Util.parseEpochMs(String.valueOf(exp)); }
            }
            if (expMs > 1_000_000_000L && expMs < 1_000_000_000_000L) expMs *= 1000L;
            return expMs > 0L && expMs < nowMs;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void captureAlerts(Context ctx, Object weather, String city) {
        try {
            List<Object> alerts = Util.asList(Util.get(weather, "alerts"));
            JSONArray arr = new JSONArray();
            long nowMs = System.currentTimeMillis();
            if (alerts != null) for (Object a : alerts) {
                if (a == null || isAlertExpired(a, nowMs)) continue;
                JSONObject o = new JSONObject();
                o.put("eventDescription", Util.asString(Util.get(a, "eventDescription")));
                o.put("phenomena", Util.asString(Util.get(a, "phenomena")));
                o.put("significance", Util.asString(Util.get(a, "significance")));
                o.put("category", Util.asString(Util.get(a, "category")));
                o.put("detailKey", Util.asString(Util.get(a, "detailKey")));
                o.put("linkURL", Util.asString(Util.get(a, "linkURL")));
                Object sev = Util.get(a, "severityCode");
                o.put("severityCode", sev instanceof Number ? ((Number) sev).intValue() : 0);
                Object exp = Util.get(a, "expireTime");
                o.put("expireTime", exp instanceof Number ? ((Number) exp).longValue() : 0L);
                Object iss = Util.get(a, "issueTime");
                long issMs = 0L;
                if (iss instanceof Number) issMs = ((Number) iss).longValue();
                else if (iss != null) {
                    try { issMs = Long.parseLong(String.valueOf(iss).trim()); }
                    catch (Throwable ignored) { issMs = Util.parseEpochMs(String.valueOf(iss)); }
                }
                if (issMs > 1_000_000_000L && issMs < 1_000_000_000_000L) issMs *= 1000L;
                o.put("issueTime", issMs);
                // v7.1.23: publisher under whatever name the
                // entity uses (none seen yet; full-text cache
                // is the fallback source)
                for (String pf : new String[]{"publisher",
                        "senderName", "sourceName",
                        "issuingAuthority", "authorityName",
                        "officeName", "issuer"}) {
                    String pv = Util.asString(Util.get(a, pf));
                    if (pv != null && !pv.trim().isEmpty()
                            && !"null".equals(pv.trim())) {
                        o.put("publisher", pv.trim());
                        break;
                    }
                }
                arr.put(o);
            }
            // v7.1.14 capture Samsung native AQI/PM/moon for detail pages
            try {
                Object co = Util.get(weather, "currentObservation");
                Object cond = co == null ? null : Util.get(co, "condition");
                List<Object> idxs = cond == null ? null
                        : Util.asList(Util.get(cond, "indexList"));
                JSONObject aq = new JSONObject();
                if (idxs != null) for (Object ix : idxs) {
                    if (ix == null) continue;
                    Object tp = Util.get(ix, "type");
                    int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
                    Object v = Util.get(ix, "value");
                    int val = v instanceof Number ? Math.round(((Number) v).floatValue()) : -1;
                    String lt = Util.asString(Util.get(ix, "levelText"));
                    if (t == 26 && val >= 0) aq.put("aqi", val);
                    else if (t == 17 && val >= 0) aq.put("pm25", val);
                    else if (t == 16 && val >= 0) aq.put("pm10", val);
                    else if (t == 55 && lt != null) aq.put("moonrise", lt);
                    else if (t == 56 && lt != null) aq.put("moonset", lt);
                    // v7.1.15: capture every tile value so detail pages
                    // show exactly the tile numbers (pressure/dew/
                    // humidity/wind differed Apple vs Samsung tile)
                    if (v instanceof Number) aq.put("idx_" + t,
                            ((Number) v).doubleValue());
                    if (lt != null) aq.put("idx_" + t + "_text", lt);
                    String un = Util.asString(Util.get(ix, "unit"));
                    if (un != null) aq.put("idx_" + t + "_unit", un);
                    Object ex = Util.get(ix, "extra");
                    if (ex instanceof Number) aq.put("idx_" + t + "_extra",
                            ((Number) ex).doubleValue());
                    Object lv = Util.get(ix, "level");
                    if (lv instanceof Number) aq.put("idx_" + t + "_level",
                            ((Number) lv).doubleValue());
                    String ds = Util.asString(Util.get(ix, "description"));
                    if (ds != null && !ds.isEmpty()) {
                        aq.put("idx_" + t + "_desc", ds);
                    }
                }
                // homepage daily precip per date (detail 15d aligns)
                try {
                    JSONObject dp = new JSONObject();
                    List<Object> dObs = Util.asList(
                            Util.get(weather, "dailyObservations"));
                    java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
                    if (dObs != null) for (Object obs : dObs) {
                        if (obs == null) continue;
                        long epoch = obsEpochMs(obs);
                        if (epoch <= 0) continue;
                        String date = java.time.Instant.ofEpochMilli(epoch)
                                .atZone(zone).toLocalDate().toString();
                        for (String cf : new String[]{"dayCondition", "nightCondition"}) {
                            Object dc = Util.get(obs, cf);
                            List<Object> di = dc == null ? null
                                    : Util.asList(Util.get(dc, "indexList"));
                            if (di != null) for (Object ix : di) {
                                if (ix == null) continue;
                                Object tp2 = Util.get(ix, "type");
                                int t2 = tp2 instanceof Number
                                        ? ((Number) tp2).intValue() : -1;
                                Object v2 = Util.get(ix, "value");
                                if ((t2 == 0 || t2 == 46)
                                        && v2 instanceof Number && !dp.has(date)) {
                                    dp.put(date, Math.round(
                                            ((Number) v2).floatValue()));
                                }
                            }
                        }
                    }
                    if (dp.length() > 0) aq.put("dailyPrecip", dp);
                    // v7.1.17 capture homepage hourly precip per hour
                    JSONObject hp = new JSONObject();
                    List<Object> hObsC = Util.asList(
                            Util.get(weather, "hourlyObservations"));
                    if (hObsC != null) for (Object obs : hObsC) {
                        if (obs == null) continue;
                        long epoch = obsEpochMs(obs);
                        if (epoch <= 0) continue;
                        Object hc = Util.get(obs, "condition");
                        List<Object> hi = hc == null ? null
                                : Util.asList(Util.get(hc, "indexList"));
                        if (hi == null) continue;
                        for (Object ix : hi) {
                            if (ix == null) continue;
                            Object tp3 = Util.get(ix, "type");
                            int t3 = tp3 instanceof Number
                                    ? ((Number) tp3).intValue() : -1;
                            Object v3 = Util.get(ix, "value");
                            if ((t3 == 0 || t3 == 46)
                                    && v3 instanceof Number) {
                                hp.put(String.valueOf(
                                        epoch / 3600000L * 3600000L),
                                        Math.round(((Number) v3)
                                                .floatValue()));
                                break;
                            }
                        }
                    }
                    if (hp.length() > 0) aq.put("hourlyPrecip", hp);
                    Util.log("samsung tiles captured " + aq.toString());
                } catch (Throwable ignored) {}
                if (aq.length() > 0) {
                    java.io.File af = new java.io.File(ctx.getFilesDir(),
                            "samsung_aqi.json");
                    try (java.io.FileOutputStream o =
                            new java.io.FileOutputStream(af)) {
                        o.write(aq.toString().getBytes(
                                java.nio.charset.StandardCharsets.UTF_8));
                    }
                }
            } catch (Throwable ignored) {}
            JSONObject root = new JSONObject();
            root.put("capturedAtMs", System.currentTimeMillis());
            root.put("city", city == null ? "" : city);
            root.put("provider", Util.asString(Util.get(weather, "providerName")));
            root.put("alerts", arr);
            String payload = root.toString();
            String hash = arr.toString();
            if (hash.equals(lastAlertsHash)) return;
            lastAlertsHash = hash;
            java.io.File f = new java.io.File(ctx.getFilesDir(), "samsung_alerts.json");
            java.io.File tmp = new java.io.File(ctx.getFilesDir(), "samsung_alerts.json.tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            out.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.close();
            if (f.exists()) f.delete();
            tmp.renameTo(f);
            Intent push = new Intent("com.dada.appleweather.SAMSUNG_ALERTS");
            push.setComponent(new android.content.ComponentName(
                    Util.PKG_MODULE, Util.PKG_MODULE + ".SnapshotReceiver"));
            push.putExtra("payload", payload);
            push.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            ctx.sendBroadcast(push);
            Util.log("samsung alerts captured count=" + arr.length() + " city=" + city
                    + (arr.length() > 0 ? " first=" + arr.optJSONObject(0).optString("eventDescription") : ""));
            if (arr.length() > 0) {
                ensureRemoteAlertArchive(ctx, false);
            }
            fetchAlertFull(ctx, city, true);
        } catch (Throwable t) {
            Util.log("samsung alerts capture failed: " + t);
        }
    }

    // v7.1.7 (user): alert detail must show full official data
    // (title/publisher/time/full text/defense guide), not just the
    // short eventDescription Samsung entity carries. Full text is
    // fetched from QWeather severe-weather page (source: 国家预警
    // 信息发布中心) for the current county and cached locally.
    private static volatile long lastAlertFullFetchMs = 0;

    private static void fetchAlertFull(final Context ctx, final String city) {
        fetchAlertFull(ctx, city, false);
    }

    private static void fetchAlertFull(final Context ctx, final String city,
                                       boolean force) {
        long now = System.currentTimeMillis();
        long minInterval = force ? 30L * 1000L : 10L * 60L * 1000L;
        if (now - lastAlertFullFetchMs < minInterval) return;
        lastAlertFullFetchMs = now;
        // Configure local severe-weather page URLs here if desired.
        // Remote alert archive sync still runs independently via ensureRemoteAlertArchive().
        final String[] urls = new String[0];
        if (urls.length == 0) {
            ensureRemoteAlertArchive(ctx, false);
            return;
        }
        new Thread(() -> {
            try {
              JSONArray sections = new JSONArray();
              java.util.Set<String> seenSec = new java.util.HashSet<>();
              int okCount = 0;
              for (String url : urls) {
                try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                String html = new String(c.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                okCount++;
                // html -> text lines
                String text = html.replaceAll("(?is)<script.*?</script>", " ")
                        .replaceAll("(?is)<style.*?</style>", " ")
                        .replaceAll("(?i)</(h3|h4|p|li|div)>", "\n")
                        .replaceAll("<[^>]+>", " ")
                        .replace("&nbsp;", " ").replace("&amp;", "&");
                String[] lines = text.split("\n");
                JSONObject curSec = null;
                StringBuilder body = new StringBuilder();
                for (String raw : lines) {
                    String line = raw.replaceAll("\\s+", " ").trim();
                    if (line.isEmpty()) continue;
                    boolean isTitle = line.contains("气象台")
                            && line.contains("预警")
                            && !line.contains("发布信号")
                            && line.length() < 60
                            && (line.contains("发布") || line.contains("更新")
                                    || line.contains("继续"));
                    if (isTitle) {
                        if (curSec != null) {
                            curSec.put("body", body.toString().trim());
                            curSec.put("publisher", alertPublisher(
                                    curSec.optString("title"),
                                    body.toString()));
                            curSec.put("publishTime",
                                    alertPublishTime(body.toString()));
                            if (seenSec.add(curSec.optString("title")
                                    + body.toString().trim()))
                                sections.put(curSec);
                        }
                        curSec = new JSONObject();
                        curSec.put("title", line);
                        body = new StringBuilder();
                    } else if (curSec != null) {
                        if (line.startsWith("附近预警")
                                || line.startsWith("查看完整")) break;
                        body.append(line).append("\n");
                    }
                }
                if (curSec != null) {
                    curSec.put("body", body.toString().trim());
                    curSec.put("publisher", alertPublisher(
                            curSec.optString("title"), body.toString()));
                    curSec.put("publishTime",
                            alertPublishTime(body.toString()));
                    if (seenSec.add(curSec.optString("title")
                            + body.toString().trim()))
                        sections.put(curSec);
                }
                } catch (Throwable perUrl) {
                    Util.log("samsung alert url failed " + url + ": " + perUrl);
                }
              }
                // v7.1.24: archive everything seen + remote backfill
                mergeAlertArchive(ctx, sections);
                ensureRemoteAlertArchive(ctx, false);
                if (okCount == 0) {
                    Util.log("samsung alert full fetch all urls failed, keep cache");
                    return;
                }
                // v7.1.35: write even when sections.length()==0 (after
                // successful HTTP fetch) so withdrawn old alerts are
                // cleared and never shadow new alerts of the same type.
                JSONObject root = new JSONObject();
                root.put("fetchedAtMs", System.currentTimeMillis());
                root.put("city", city);
                root.put("source", "国家预警信息发布中心");
                root.put("sections", sections);
                java.io.File f = new java.io.File(ctx.getFilesDir(),
                        "samsung_alerts_full.json");
                java.io.File tmp = new java.io.File(ctx.getFilesDir(),
                        "samsung_alerts_full.json.tmp");
                try (java.io.FileOutputStream out =
                        new java.io.FileOutputStream(tmp)) {
                    out.write(root.toString().getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
                }
                if (f.exists()) f.delete();
                tmp.renameTo(f);
                Util.log("samsung alert full fetched sections="
                        + sections.length());
            } catch (Throwable t) {
                Util.log("samsung alert full fetch failed: " + t);
            }
        }).start();
    }

    // v7.1.15 Open-Meteo supplement (free, no key): Apple daily is
    // only 8 days, hourly lacks pressure/dew/visibility, saved cities
    // were clones, yesterday was -13/-31 native garbage. OM fills:
    // 16d daily, hourly pressure/dew/visibility, yesterday, saved
    // cities. Cached 1h per rounded coords in daemonapp filesDir.
    private static final java.util.Map<String, Long> omFetchAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String omKey(double lat, double lon) {
        return String.format(java.util.Locale.US, "om_%.2f_%.2f.json", lat, lon);
    }

    private static JSONObject readOm(Context ctx, double lat, double lon) {
        if (ctx == null || Double.isNaN(lat) || Double.isNaN(lon)) return null;
        ensureOm(ctx, lat, lon);
        return readJsonCached(new java.io.File(ctx.getFilesDir(), omKey(lat, lon)));
    }

    private static void ensureOm(final Context ctx, final double lat,
                                 final double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon) || (lat == 0 && lon == 0)) return;
        final String key = omKey(lat, lon);
        java.io.File f = new java.io.File(ctx.getFilesDir(), key);
        long now = System.currentTimeMillis();
        if (f.exists() && now - f.lastModified() < 60L * 60L * 1000L) return;
        Long last = omFetchAt.get(key);
        if (last != null && now - last < 10L * 60L * 1000L) return;
        omFetchAt.put(key, now);
        new Thread(() -> {
            try {
                String url = "https://api.open-meteo.com/v1/forecast?latitude="
                        + lat + "&longitude=" + lon
                        + "&hourly=temperature_2m,apparent_temperature,"
                        + "relative_humidity_2m,dew_point_2m,"
                        + "precipitation_probability,pressure_msl,visibility,"
                        + "wind_speed_10m,wind_gusts_10m,uv_index,"
                        + "wind_direction_10m,weather_code"
                        + "&daily=temperature_2m_max,temperature_2m_min,"
                        + "precipitation_probability_max,uv_index_max,sunrise,sunset,weather_code"
                        + "&past_days=1&forecast_days=16&timezone=Asia%2FShanghai";
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                String text = new String(c.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                new JSONObject(text); // validate
                java.io.File tmp = new java.io.File(ctx.getFilesDir(), key + ".tmp");
                try (java.io.FileOutputStream o = new java.io.FileOutputStream(tmp)) {
                    o.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                java.io.File dst = new java.io.File(ctx.getFilesDir(), key);
                if (dst.exists()) dst.delete();
                tmp.renameTo(dst);
                Util.log("samsung om fetched " + key + " bytes=" + text.length());
            } catch (Throwable t) {
                Util.log("samsung om fetch failed " + key + ": " + t);
            }
        }).start();
    }

    // v7.1.32 Open-Meteo air-quality (free, no key), cached 1h per
    // rounded coords like OM weather. Returns {pm25,pm10} or null.
    private static final java.util.Map<String, Long> aqFetchAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String aqKey(double lat, double lon) {
        return String.format(java.util.Locale.US, "aq_%.2f_%.2f.json",
                lat, lon);
    }

    private static JSONObject readAq(Context ctx, double lat, double lon) {
        if (ctx == null || Double.isNaN(lat) || Double.isNaN(lon)) return null;
        ensureAq(ctx, lat, lon);
        try {
            JSONObject root = readJsonCached(
                    new java.io.File(ctx.getFilesDir(), aqKey(lat, lon)));
            JSONObject cur = root == null ? null : root.optJSONObject("current");
            if (cur == null) return null;
            JSONObject o = new JSONObject();
            if (!cur.isNull("pm2_5")) o.put("pm25", cur.optDouble("pm2_5"));
            if (!cur.isNull("pm10")) o.put("pm10", cur.optDouble("pm10"));
            return o.length() > 0 ? o : null;
        } catch (Throwable t) { return null; }
    }

    private static void ensureAq(final Context ctx, final double lat,
                                 final double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon)
                || (lat == 0 && lon == 0)) return;
        final String key = aqKey(lat, lon);
        java.io.File f = new java.io.File(ctx.getFilesDir(), key);
        long now = System.currentTimeMillis();
        if (f.exists() && now - f.lastModified() < 60L * 60L * 1000L) return;
        Long last = aqFetchAt.get(key);
        if (last != null && now - last < 10L * 60L * 1000L) return;
        aqFetchAt.put(key, now);
        new Thread(() -> {
            try {
                String url = "https://air-quality-api.open-meteo.com"
                        + "/v1/air-quality?latitude=" + lat
                        + "&longitude=" + lon
                        + "&current=pm10,pm2_5&timezone=Asia%2FShanghai";
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                        new java.net.URL(url).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                String text = new String(c.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                new JSONObject(text);
                java.io.File tmp = new java.io.File(ctx.getFilesDir(),
                        key + ".tmp");
                try (java.io.FileOutputStream o =
                        new java.io.FileOutputStream(tmp)) {
                    o.write(text.getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
                }
                java.io.File dst = new java.io.File(ctx.getFilesDir(), key);
                if (dst.exists()) dst.delete();
                tmp.renameTo(dst);
                Util.log("samsung aq fetched " + key);
            } catch (Throwable t) {
                Util.log("samsung aq fetch failed " + key + ": " + t);
            }
        }).start();
    }

    // China AQI from PM2.5/PM10 (HJ 633 breakpoints), max of sub-indexes
    private static int chinaAqi(double pm25, double pm10) {
        int a = iaqi(pm25, new double[]{0, 35, 75, 115, 150, 250, 350, 500});
        int b = iaqi(pm10, new double[]{0, 50, 150, 250, 350, 420, 500, 600});
        return Math.max(a, b);
    }

    private static int iaqi(double c, double[] bp) {
        if (c < 0 || Double.isNaN(c)) return -1;
        int[] idx = {0, 50, 100, 150, 200, 300, 400, 500};
        for (int i = 1; i < bp.length; i++) {
            if (c <= bp[i]) {
                double v = (idx[i] - idx[i - 1]) / (bp[i] - bp[i - 1])
                        * (c - bp[i - 1]) + idx[i - 1];
                return (int) Math.round(v);
            }
        }
        return 500;
    }

    // v7.1.32 moonrise/moonset for lat/lon today (Asia/Shanghai),
    // SunCalc low-precision moon position, altitude crossing +0.125
    // deg (upper limb), 10-min scan + interpolation. Returns
    // {"上午/下午 h:mm" rise, set}, empty when none that day.
    private static String[] moonTimes(double lat, double lon) {
        String rise = "", set = "";
        try {
            java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
            java.time.LocalDate today = java.time.LocalDate.now(zone);
            long startMs = today.atStartOfDay(zone).toInstant()
                    .toEpochMilli();
            double prevAlt = Double.NaN;
            long prevMs = 0;
            for (int i = 0; i <= 144; i++) {
                long ms = startMs + i * 600_000L;
                double alt = moonAltDeg(ms, lat, lon) - 0.125;
                if (!Double.isNaN(prevAlt) && prevAlt * alt < 0) {
                    double frac = Math.abs(prevAlt)
                            / (Math.abs(prevAlt) + Math.abs(alt));
                    long tc = prevMs + (long) (600_000L * frac);
                    java.time.LocalTime lt = java.time.Instant
                            .ofEpochMilli(tc).atZone(zone).toLocalTime();
                    int hh = lt.getHour();
                    String period = hh < 6 ? "凌晨" : hh < 12 ? "上午"
                            : hh < 18 ? "下午" : "晚上";
                    int h12 = hh % 12 == 0 ? 12 : hh % 12;
                    String txt = period + h12 + ":"
                            + String.format(java.util.Locale.US, "%02d",
                                    lt.getMinute());
                    if (alt > prevAlt) rise = txt; else set = txt;
                }
                prevAlt = alt; prevMs = ms;
            }
        } catch (Throwable ignored) {}
        return new String[]{rise, set};
    }

    private static double moonAltDeg(long epochMs, double lat, double lon) {
        double rad = Math.PI / 180.0;
        double d = epochMs / 86400000.0 - 0.5 + 2440588 - 2451545;
        double L = rad * (218.316 + 13.176396 * d);
        double M = rad * (134.963 + 13.064993 * d);
        double F = rad * (93.272 + 13.229350 * d);
        double l = L + rad * 6.289 * Math.sin(M);
        double b = rad * 5.128 * Math.sin(F);
        double e = rad * 23.4397;
        double ra = Math.atan2(Math.sin(l) * Math.cos(e)
                - Math.tan(b) * Math.sin(e), Math.cos(l));
        double dec = Math.asin(Math.sin(b) * Math.cos(e)
                + Math.cos(b) * Math.sin(e) * Math.sin(l));
        double sid = rad * (280.16 + 360.9856235 * d) - rad * -lon;
        double H = sid - ra;
        double phi = rad * lat;
        double alt = Math.asin(Math.sin(phi) * Math.sin(dec)
                + Math.cos(phi) * Math.cos(dec) * Math.cos(H));
        return alt / rad;
    }

    // OM daily entry for date -> {maxC,minC,precipProb,uv} or null
    private static JSONObject omDaily(JSONObject om, String date) {
        try {
            JSONObject d = om == null ? null : om.optJSONObject("daily");
            JSONArray times = d == null ? null : d.optJSONArray("time");
            if (times == null) return null;
            for (int i = 0; i < times.length(); i++) {
                if (!date.equals(times.optString(i))) continue;
                JSONObject o = new JSONObject();
                o.put("time", date);
                o.put("maxC", d.optJSONArray("temperature_2m_max").optDouble(i));
                o.put("minC", d.optJSONArray("temperature_2m_min").optDouble(i));
                JSONArray pp = d.optJSONArray("precipitation_probability_max");
                if (pp != null && !pp.isNull(i)) o.put("precipProb", pp.optDouble(i));
                JSONArray uv = d.optJSONArray("uv_index_max");
                if (uv != null && !uv.isNull(i)) o.put("uv", uv.optDouble(i));
                JSONArray sr = d.optJSONArray("sunrise");
                if (sr != null && !sr.isNull(i)) o.put("sunrise", sr.optString(i));
                JSONArray ss = d.optJSONArray("sunset");
                if (ss != null && !ss.isNull(i)) o.put("sunset", ss.optString(i));
                JSONArray wc = d.optJSONArray("weather_code");
                if (wc != null && !wc.isNull(i)) o.put("wcode", wc.optDouble(i));
                return o;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // OM hourly arrays -> list of {epochMs, tempC, feelsC, humidity,
    // dewC, precipProb, pressureHpa, visibilityKm, windKmh, gustKmh, uv}
    private static List<JSONObject> omHourly(JSONObject om) {
        List<JSONObject> out = new ArrayList<>();
        try {
            JSONObject h = om == null ? null : om.optJSONObject("hourly");
            JSONArray times = h == null ? null : h.optJSONArray("time");
            if (times == null) return out;
            String[][] map = {
                {"temperature_2m", "tempC"}, {"apparent_temperature", "feelsC"},
                {"relative_humidity_2m", "humidity"}, {"dew_point_2m", "dewC"},
                {"precipitation_probability", "precipProb"},
                {"pressure_msl", "pressureHpa"}, {"wind_speed_10m", "windKmh"},
                {"wind_gusts_10m", "windGustKmh"}, {"uv_index", "uv"},
                {"wind_direction_10m", "windDir"}, {"weather_code", "wcode"}};
            for (int i = 0; i < times.length(); i++) {
                JSONObject o = new JSONObject();
                String t = times.optString(i); // yyyy-MM-ddTHH:mm Shanghai
                o.put("time", t);
                long epoch = java.time.LocalDateTime.parse(t)
                        .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                        .toInstant().toEpochMilli();
                o.put("epochMs", epoch);
                for (String[] m : map) {
                    JSONArray a = h.optJSONArray(m[0]);
                    if (a != null && !a.isNull(i)) o.put(m[1], a.optDouble(i));
                }
                JSONArray vis = h.optJSONArray("visibility");
                if (vis != null && !vis.isNull(i)) {
                    o.put("visibilityKm", vis.optDouble(i) / 1000.0);
                }
                out.add(o);
            }
        } catch (Throwable t) { Util.log("samsung om hourly parse failed: " + t); }
        return out;
    }

    private static void setPrecipIndex(Object condition, double prob) {
        List<Object> idxs = condition == null ? null
                : Util.asList(Util.get(condition, "indexList"));
        if (idxs == null) return;
        for (Object ix : idxs) {
            if (ix == null) continue;
            Object tp = Util.get(ix, "type");
            int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
            if (t == 0 || t == 46) {
                Util.set(ix, "value", (float) Math.round(prob));
            }
        }
    }

    private static void setWindIndexValues(Object condition, Object currentObs,
                                           double kmh, String dirCode) {
        if (Double.isNaN(kmh)) return;
        int lv = windLevel(Math.max(0, kmh));
        String grade = windGradeText(kmh);
        for (Object holder : new Object[]{condition, currentObs}) {
            List<Object> idxs = holder == null ? null
                    : Util.asList(Util.get(holder, "indexList"));
            if (idxs == null) continue;
            for (Object ix : idxs) {
                if (ix == null) continue;
                Object tp = Util.get(ix, "type");
                int t = tp instanceof Number ? ((Number) tp).intValue() : -1;
                if (t == 18) {
                    if (dirCode != null && !dirCode.isEmpty()) {
                        Util.set(ix, "levelText", dirCode);
                    }
                    Util.set(ix, "level", lv);
                    Util.set(ix, "value", (float) kmh);
                    Util.set(ix, "description", grade);
                }
            }
        }
    }

    private static void setWindIndex(Object condition, JSONObject o) {
        if (condition == null || o == null || !o.has("windDir")) return;
        setWindIndexValues(condition, null, o.optDouble("windKmh", 0),
                windDirCode(o.optDouble("windDir")));
    }

    private static String weatherTextCn(int code) {
        if (code < 0) return "";
        if (code == 0) return "晴";
        if (code <= 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 67) return "雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code >= 85 && code <= 86) return "阵雪";
        if (code >= 95) return "雷阵雨";
        return "多云";
    }

    // v7.1.30: saved-city day/night. OM daily as JSONArray for
    // sunTimes/appleIsDay (sunrise/sunset offset-less Shanghai,
    // Util.parseEpochMs now handles), wcode -> Apple-style icon
    // name for iconNumFor.
    private static JSONArray omDailyAll(JSONObject om) {
        JSONArray out = new JSONArray();
        try {
            JSONObject d = om == null ? null : om.optJSONObject("daily");
            JSONArray times = d == null ? null : d.optJSONArray("time");
            if (times != null) for (int i = 0; i < times.length(); i++) {
                JSONObject o = omDaily(om, times.optString(i));
                if (o != null) out.put(o);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static JSONObject iconObjForWcode(double code) {
        JSONObject o = new JSONObject();
        try {
            int c = (int) Math.round(code);
            String icon = c == 0 ? "clear"
                    : c <= 2 ? "partly-cloudy"
                    : c == 3 ? "cloudy"
                    : (c == 45 || c == 48) ? "fog"
                    : (c >= 71 && c <= 77) || c == 85 || c == 86 ? "snow"
                    : c >= 95 ? "thunderstorm" : "rain";
            o.put("icon", icon);
        } catch (Throwable ignored) {}
        return o;
    }

    // v7.1.15 saved city: real OM data, not cloned current-city rows
    private static void injectSavedCity(Context ctx, Object weather,
                                        String city, double lat, double lon) {
        try {
            // Use each saved city's own location coordinates
            if (Double.isNaN(lat) || Double.isNaN(lon) || (lat == 0 && lon == 0)) {
                Util.log("samsung saved city no coords city=" + city);
                return;
            }
            if (city != null && !city.isEmpty()) {
                CITY_COORDS.put(city, new double[]{lat, lon});
            }
            JSONObject savedAq = readAq(ctx, lat, lon);
            String[] savedMoon = moonTimes(lat, lon);
            JSONObject om = readOm(ctx, lat, lon);
            if (om == null) {
                Util.log("samsung saved city om pending city=" + city);
                return;
            }
            java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
            String today = java.time.LocalDate.now(zone).toString();
            String yday = java.time.LocalDate.now(zone).minusDays(1).toString();
            List<JSONObject> hours = omHourly(om);
            long now = System.currentTimeMillis();
            JSONObject nearest = null; long bestDiff = Long.MAX_VALUE;
            for (JSONObject o : hours) {
                long diff = Math.abs(o.optLong("epochMs") - now);
                if (diff < bestDiff) { bestDiff = diff; nearest = o; }
            }
            Object curObs = Util.get(weather, "currentObservation");
            Object cond = curObs == null ? null : Util.get(curObs, "condition");
            JSONObject d0 = omDaily(om, today);
            JSONObject dy = omDaily(om, yday);
            JSONArray omDailyArr = omDailyAll(om);
            // v7.1.30: saved cities kept noon night background
            // (day/night injection only covered current city).
            if (cond != null && nearest != null) {
                applyIconDayNight(cond,
                        curObs == null ? null : Util.get(curObs, "time"),
                        iconObjForWcode(nearest.optDouble("wcode", -1)),
                        omDailyArr, now);
                if (nearest.has("visibilityKm")) {
                    setVisibilityTile(cond, curObs,
                            nearest.optDouble("visibilityKm"));
                }
            }
            if (cond != null && nearest != null) {
                Util.set(cond, "temp", (float) nearest.optDouble("tempC"));
                if (nearest.has("feelsC")) {
                    Util.set(cond, "feelsLikeTemp", (float) nearest.optDouble("feelsC"));
                }
                if (d0 != null) {
                    Util.set(cond, "maxTemp", (float) d0.optDouble("maxC"));
                    Util.set(cond, "minTemp", (float) d0.optDouble("minC"));
                }
                if (dy != null) {
                    Util.set(cond, "yesterdayMaxTemp", (float) dy.optDouble("maxC"));
                    Util.set(cond, "yesterdayMinTemp", (float) dy.optDouble("minC"));
                }
            }
            int hHit = 0;
            List<Object> hObs = Util.asList(Util.get(weather, "hourlyObservations"));
            if (hObs != null) for (Object obs : hObs) {
                if (obs == null) continue;
                long epoch = obsEpochMs(obs);
                if (epoch <= 0) continue;
                JSONObject best = null; long bd = Long.MAX_VALUE;
                for (JSONObject o : hours) {
                    long diff = Math.abs(o.optLong("epochMs") - epoch);
                    if (diff < bd) { bd = diff; best = o; }
                }
                if (best == null || bd > 45L * 60L * 1000L) continue;
                Object c = Util.get(obs, "condition");
                if (c == null) continue;
                Util.set(c, "temp", (float) best.optDouble("tempC"));
                if (best.has("feelsC")) {
                    Util.set(c, "feelsLikeTemp", (float) best.optDouble("feelsC"));
                }
                if (best.has("precipProb")) setPrecipIndex(c, best.optDouble("precipProb"));
                setWindIndex(c, best);
                applyIconDayNight(c, Util.get(obs, "time"),
                        iconObjForWcode(best.optDouble("wcode", -1)),
                        omDailyArr, epoch);
                hHit++;
            }
            // v7.1.16 per-city narrative + wind + precip align:
            // cloned narrative said 温差10 for every city; saved-city-B
            // daily precip 87% vs hourly max much lower.
            try {
                int remainPrecip = 0;
                for (JSONObject o : hours) {
                    if (o.optLong("epochMs") >= now - 3600000L
                            && o.optLong("epochMs") < now + 18L * 3600000L) {
                        remainPrecip = Math.max(remainPrecip,
                                (int) Math.round(o.optDouble("precipProb", 0)));
                    }
                }
                if (cond != null && d0 != null) {
                    int hi = (int) Math.round(d0.optDouble("maxC"));
                    int lo = (int) Math.round(d0.optDouble("minC"));
                    String txt = weatherTextCn(nearest == null ? -1
                            : (int) nearest.optDouble("wcode", -1));
                    if (!txt.isEmpty()) Util.set(cond, "weatherText", txt);
                    Util.set(cond, "narrative",
                            "当前" + (txt.isEmpty() ? "多云" : txt)
                            + "，今天最高" + hi + "°、最低" + lo
                            + "°，昼夜温差" + (hi - lo)
                            + "℃，未来18小时降水概率最高" + remainPrecip + "%。");
                    if (nearest != null && nearest.has("windDir")) {
                        setWindIndexValues(cond, curObs,
                                nearest.optDouble("windKmh", 0),
                                windDirCode(nearest.optDouble("windDir")));
                    }
                    // v7.1.26: saved-city tiles were cloned from
                    // current city (saved-city-B showed dew -28/43%/1026).
                    // Inject OM tile indexes for this city.
                    if (cond != null && nearest != null) {
                      for (Object holder : new Object[]{cond, curObs}) {
                        List<Object> idxs = holder == null ? null
                                : Util.asList(Util.get(holder, "indexList"));
                        if (idxs != null) for (Object ix : idxs) {
                            if (ix == null) continue;
                            Object tp = Util.get(ix, "type");
                            int t = tp instanceof Number
                                    ? ((Number) tp).intValue() : -1;
                            String k = t == 27 ? "humidity"
                                    : t == 59 ? "dewC"
                                    : t == 58 ? "pressureHpa"
                                    : t == 24 ? "visibilityKm"
                                    : t == 1 ? "uv" : null;
                            if ((t == 13 || t == 14) && d0 != null) {
                                String iso = d0.optString(
                                        t == 13 ? "sunrise" : "sunset", "");
                                if (iso.length() >= 16) {
                                    String sunTxt = fmtPeriodTime(iso);
                                    Util.set(ix, "text", sunTxt);
                                    Util.set(ix, "levelText", sunTxt);
                                    long ep = java.time.LocalDateTime
                                            .parse(iso)
                                            .atZone(java.time.ZoneId.of(
                                                    "Asia/Shanghai"))
                                            .toInstant().toEpochMilli();
                                    Util.set(ix, "value", (float) ep);
                                }
                            }
                            if ((t == 16 || t == 17 || t == 26)
                                    && savedAq != null) {
                                double pm25 = savedAq.optDouble("pm25", -1);
                                double pm10 = savedAq.optDouble("pm10", -1);
                                int aqi = chinaAqi(pm25, pm10);
                                if (t == 17 && pm25 >= 0)
                                    Util.set(ix, "value", (float) pm25);
                                if (t == 16 && pm10 >= 0)
                                    Util.set(ix, "value", (float) pm10);
                                if (t == 26 && aqi >= 0) {
                                    int cat = aqiCategory(aqi);
                                    String lbl = aqiLabel(aqi);
                                    Util.set(ix, "value", (float) aqi);
                                    Util.set(ix, "level", cat);
                                    Util.set(ix, "category", cat);
                                    Util.set(ix, "levelText", lbl);
                                    Util.set(ix, "description", lbl + " " + aqi);
                                }
                            }
                            if (t == 55 || t == 56) {
                                String moonTxt = t == 55 ? savedMoon[0] : savedMoon[1];
                                if (!moonTxt.isEmpty()) {
                                    Util.set(ix, "text", moonTxt);
                                    Util.set(ix, "levelText", moonTxt);
                                }
                            }
                            if (k != null && nearest.has(k)) {
                                double vv = nearest.optDouble(k);
                                Util.set(ix, "value", (float) vv);
                                if (t == 1) {
                                    Util.set(ix, "level",
                                            (int) Math.round(vv));
                                    Util.set(ix, "levelText", uvLabel(vv));
                                }
                            }
                        }
                      }
                    }
                }
                // daily today precip = remaining hourly max
                List<Object> dObs0 = Util.asList(Util.get(weather, "dailyObservations"));
                if (dObs0 != null) for (Object obs : dObs0) {
                    if (obs == null) continue;
                    long epoch = obsEpochMs(obs);
                    String date = java.time.Instant.ofEpochMilli(epoch)
                            .atZone(zone).toLocalDate().toString();
                    if (!date.equals(today)) continue;
                    Object day = Util.get(obs, "dayCondition");
                    Object night = Util.get(obs, "nightCondition");
                    if (day != null) setPrecipIndex(day, remainPrecip);
                    if (night != null) setPrecipIndex(night, remainPrecip);
                }
                Util.log("samsung saved city narrative city=" + city
                        + " remainPrecip=" + remainPrecip);
            } catch (Throwable t) {
                Util.log("samsung saved narrative failed: " + t);
            }
            int dHit = 0;
            List<Object> dObs = Util.asList(Util.get(weather, "dailyObservations"));
            if (dObs != null) for (Object obs : dObs) {
                if (obs == null) continue;
                long epoch = obsEpochMs(obs);
                if (epoch <= 0) continue;
                String date = java.time.Instant.ofEpochMilli(epoch)
                        .atZone(zone).toLocalDate().toString();
                JSONObject m = omDaily(om, date);
                if (m == null) continue;
                Object day = Util.get(obs, "dayCondition");
                Object night = Util.get(obs, "nightCondition");
                float max = (float) m.optDouble("maxC");
                float min = (float) m.optDouble("minC");
                boolean isToday = date.equals(today);
                if (day != null) {
                    Util.set(day, "maxTemp", max); Util.set(day, "temp", max);
                    Util.set(day, "minTemp", min);
                    if (!isToday && m.has("precipProb")) setPrecipIndex(day, m.optDouble("precipProb"));
                }
                if (night != null) {
                    Util.set(night, "minTemp", min); Util.set(night, "temp", min);
                    Util.set(night, "maxTemp", max);
                    if (!isToday && m.has("precipProb")) setPrecipIndex(night, m.optDouble("precipProb"));
                }
                applyIconDayNight(day, null,
                        iconObjForWcode(m.optDouble("wcode", -1)),
                        omDailyArr, epoch, Boolean.TRUE);
                applyIconDayNight(night, null,
                        iconObjForWcode(m.optDouble("wcode", -1)),
                        omDailyArr, epoch, Boolean.FALSE);
                dHit++;
            }
            try {
                List<Object> hh = Util.asList(
                        Util.get(weather, "hourlyObservations"));
                if (hh != null && !hh.isEmpty()) {
                    Util.log("samsung saved hourly city=" + city
                            + " n=" + hh.size()
                            + " firstEpoch=" + obsEpochMs(hh.get(0))
                            + " now=" + now);
                }
            } catch (Throwable ignored) {}
            Util.log("samsung saved city om injected city=" + city
                    + " lat=" + lat + " lon=" + lon
                    + " tempC=" + (nearest == null ? -999 : nearest.optDouble("tempC"))
                    + " hourlyHit=" + hHit + " dailyHit=" + dHit);
        } catch (Throwable t) {
            Util.log("samsung saved city inject failed city=" + city + ": " + t);
        }
    }

    private static void logSample(Object weather, Object condition, String city,
                                  double lat, double lon, JSONObject cur, long age) {
        StringBuilder sb = new StringBuilder("samsung sample city=").append(city)
                .append(" lat=").append(lat).append(" lon=").append(lon)
                .append(" provider=").append(Util.asString(Util.get(weather, "providerName")));
        if (condition != null) {
            sb.append(" origTemp=").append(Util.get(condition, "temp"))
              .append(" origFeels=").append(Util.get(condition, "feelsLikeTemp"))
              .append(" origMax=").append(Util.get(condition, "maxTemp"))
              .append(" origMin=").append(Util.get(condition, "minTemp"))
              .append(" origIconNum=").append(Util.get(condition, "iconNum"))
              .append(" origExternalCode=").append(Util.get(condition, "externalCode"))
              .append(" origInternalCode=").append(Util.get(condition, "internalCode"))
              .append(" origWeatherText=").append(Util.asString(Util.get(condition, "weatherText")));
            List<Object> indexes = Util.asList(Util.get(condition, "indexList"));
            if (indexes != null) {
                sb.append(" indexes=[");
                for (Object idx : indexes) {
                    if (idx == null) continue;
                    sb.append(Util.get(idx, "type")).append(':')
                      .append(Util.get(idx, "value")).append('/')
                      .append(Util.asString(Util.get(idx, "levelText"))).append(' ');
                }
                sb.append(']');
            }
        }
        List<Object> alerts = Util.asList(Util.get(weather, "alerts"));
        sb.append(" origAlerts=").append(alerts == null ? -1 : alerts.size());
        if (alerts != null && !alerts.isEmpty() && alerts.get(0) != null) {
            Object a = alerts.get(0);
            sb.append(" alert0 severityCode=").append(Util.get(a, "severityCode"))
              .append(" expireTime=").append(Util.get(a, "expireTime"))
              .append(" event=").append(Util.asString(Util.get(a, "eventDescription")));
        }
        sb.append(" appleTempC=").append(cur.optDouble("tempC"))
          .append(" appleIcon=").append(cur.optString("icon"))
          .append(" snapshotAgeMin=").append(age / 60000);
        Util.log(sb.toString());
    }


    // v7.1.19: manual pull entry points. LocationsStartRefreshImpl is
    // the locations-page pull; StartManualRefreshImpl is the domain
    // manual refresh (main page pull). Either one = user pulled:
    // force-wake Hello immediately, bypassing age/throttle gates.
    private static void onManualPull(String why) {
        long now = System.currentTimeMillis();
        if (now - manualPullAtMs < 3_000L) return;
        manualPullAtMs = now;
        Context ctx = Util.currentContext();
        Util.log("samsung manual pull why=" + why + " force refresh");
        if (ctx != null) {
            requestRefresh(ctx, true);
            // Poll for the fresh snapshot landing (bridge observer
            // MOVED_TO proved unreliable on device), then rewrite the
            // footer in place. 40s cap, 2s interval, one thread/pull.
            final Context fctx = ctx;
            JSONObject base = readSnapshot(ctx);
            final long baseAt = base == null ? 0
                    : base.optLong("updatedAtMs", 0);
            new Thread(() -> {
                for (int i = 0; i < 20; i++) {
                    try { Thread.sleep(2000); }
                    catch (InterruptedException e) { return; }
                    JSONObject snap = readSnapshot(fctx);
                    long at = snap == null ? 0
                            : snap.optLong("updatedAtMs", 0);
                    if (at > baseAt) {
                        Util.log("samsung pull snapshot landed fetchedAt="
                                + at);
                        updateFooterViews(at);
                        return;
                    }
                }
                Util.log("samsung pull snapshot poll timeout baseAt="
                        + baseAt);
            }, "appleweather-pull-poll").start();
        }
    }

    private static void installManualRefreshHook(ClassLoader cl) {
        String[][] targets = {
            {"com.sec.android.daemonapp.feature.location.viewmodel.intent"
                    + ".LocationsStartRefreshImpl", "startRefresh"},
            {"com.samsung.android.weather.sync.usecase"
                    + ".StartManualRefreshImpl", "invoke"},
        };
        for (String[] t : targets) {
            try {
                Class<?> c = Class.forName(t[0], false, cl);
                final String why = t[0].substring(t[0].lastIndexOf('.') + 1);
                XposedBridge.hookAllMethods(c, t[1], new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(
                            MethodHookParam param) {
                        try { onManualPull(why); }
                        catch (Throwable ignored) {}
                    }
                });
                Util.log("SamsungHook manual refresh hook " + why);
            } catch (Throwable e) {
                Util.log("SamsungHook manual refresh hook failed "
                        + t[0] + ": " + e);
            }
        }
        // Dynamic footer time: any rebind reads the freshest snapshot
        // fetchedAt for the current location, not the DB-cached time
        // captured when LocationsEntity was constructed.
        try {
            Class<?> le = Class.forName(
                    "com.samsung.android.weather.domain.entity.locations"
                            + ".LocationsLocationEntity", false, cl);
            XposedBridge.hookAllMethods(le, "getUpdatedTime",
                    new XC_MethodHook() {
                @Override protected void afterHookedMethod(
                        MethodHookParam param) {
                    try {
                        if (!Boolean.TRUE.equals(
                                Util.get(param.thisObject,
                                        "isCurrentLocation"))) return;
                        JSONObject snap = freshSnapshot();
                        if (snap == null) return;
                        long fetchedAt = snap.optLong("updatedAtMs", 0);
                        Object r = param.getResult();
                        long orig = r instanceof java.time.Instant
                                ? ((java.time.Instant) r).toEpochMilli() : 0;
                        if (fetchedAt > orig) {
                            param.setResult(java.time.Instant
                                    .ofEpochMilli(fetchedAt));
                        }
                    } catch (Throwable ignored) {}
                }
            });
            Util.log("SamsungHook dynamic updatedTime installed");
        } catch (Throwable e) {
            Util.log("SamsungHook dynamic updatedTime failed: " + e);
        }
        // Footer state string is cached in LocationsIndicatorUpdateState
        // and bindUpdatedTime skips rebind when state equals prev, so a
        // fresh snapshot alone never repaints 已更新. Rewrite the
        // getter dynamically + force rebind + capture the TextView.
        try {
            Class<?> us = Class.forName(
                    "com.sec.android.daemonapp.feature.location.state"
                            + ".LocationsIndicatorUpdateState", false, cl);
            XC_MethodHook rewrite = new XC_MethodHook() {
                @Override protected void afterHookedMethod(
                        MethodHookParam param) {
                    try {
                        Object r = param.getResult();
                        if (r instanceof String) {
                            param.setResult(
                                    rewriteUpdatedText((String) r));
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedBridge.hookAllMethods(us, "getUpdateText", rewrite);
            XposedBridge.hookAllMethods(us,
                    "getUpdateTextDescription", rewrite);
            Class<?> vh = Class.forName(
                    "com.sec.android.daemonapp.feature.location.view.list"
                            + ".indicator.LocationsIndicatorViewHolder",
                    false, cl);
            XposedBridge.hookAllMethods(vh, "bindUpdatedTime",
                    new XC_MethodHook() {
                @Override protected void beforeHookedMethod(
                        MethodHookParam param) {
                    try {
                        Util.set(param.thisObject, "prevUpdateState",
                                null);
                        Object binding = Util.get(param.thisObject,
                                "binding");
                        Object tv = binding == null ? null
                                : Util.get(binding, "updateTime");
                        if (tv instanceof android.widget.TextView) {
                            synchronized (FOOTER_VIEWS) {
                                FOOTER_VIEWS.add(
                                        (android.widget.TextView) tv);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            Util.log("SamsungHook indicator footer hooks installed");
        } catch (Throwable e) {
            Util.log("SamsungHook indicator footer hooks failed: " + e);
        }
    }

    private static void installFooterViewHook() {
        try {
            XposedBridge.hookAllMethods(android.widget.TextView.class,
                    "setText", new XC_MethodHook() {
                @Override protected void afterHookedMethod(
                        MethodHookParam param) {
                    try {
                        if (footerUpdating) return;
                        if (param.args.length == 0
                                || !(param.args[0] instanceof CharSequence)) {
                            return;
                        }
                        String text = param.args[0].toString();
                        boolean hasMorning = text.indexOf("上午") >= 0;
                        boolean hasUpdated = text.indexOf("已更新") >= 0;
                        if (!hasMorning && !hasUpdated) return;
                        // v7.1.35: native labels 00-05 (上午12 / 上午1-5)
                        // as 上午; system period is 凌晨.
                        if (hasMorning && !hasUpdated) {
                            String fixed = PAT_EARLY_MORNING.matcher(text)
                                    .replaceAll("凌晨$1$2");
                            if (!fixed.equals(text)) {
                                footerUpdating = true;
                                try {
                                    ((android.widget.TextView)
                                            param.thisObject)
                                            .setText(fixed);
                                } finally { footerUpdating = false; }
                            }
                            return;
                        }
                        if (!hasUpdated) return;
                        synchronized (FOOTER_VIEWS) {
                            FOOTER_VIEWS.add(
                                    (android.widget.TextView)
                                            param.thisObject);
                        }
                        // v7.1.25: native bind can land after our
                        // snapshot rewrite and repaint 上午1:45.
                        // Rewrite any native footer text in place
                        // the moment it is set.
                        String fixed = rewriteUpdatedText(text);
                        if (!fixed.equals(text)) {
                            footerUpdating = true;
                            try {
                                ((android.widget.TextView)
                                        param.thisObject).setText(fixed);
                            } finally { footerUpdating = false; }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            Util.log("SamsungHook footer view capture installed");
        } catch (Throwable e) {
            Util.log("SamsungHook footer view capture failed: " + e);
        }
    }

    private static String stampFor(long fetchedAt) {
        // v7.1.25 (user): footer must match system clock; 01:37
        // is 凌晨 not 上午. System zone, not hardcoded Shanghai.
        java.time.ZonedDateTime z = java.time.Instant
                .ofEpochMilli(fetchedAt)
                .atZone(java.time.ZoneId.systemDefault());
        int h12 = z.getHour() % 12;
        if (h12 == 0) h12 = 12;
        int hh = z.getHour();
        String period = hh < 6 ? "凌晨" : hh < 12 ? "上午"
                : hh < 18 ? "下午" : "晚上";
        return z.getMonthValue() + "/" + z.getDayOfMonth()
                + " " + period
                + h12 + ":" + String.format("%02d", z.getMinute());
    }

    private static String rewriteUpdatedText(String text) {
        if (text == null || !text.contains("已更新")) return text;
        JSONObject snap = freshSnapshot();
        if (snap == null) return text;
        long at = snap.optLong("updatedAtMs", 0);
        if (at <= 0) return text;
        return PAT_UPDATED_TIME.matcher(text)
                .replaceAll("$1" + stampFor(at));
    }

    // Rewrite captured 已更新 footer(s) in place when a fresh snapshot
    // arrives. Format mirrors Samsung zh: 已更新 M/d 上午h:mm.
    private static void updateFooterViews(final long fetchedAt) {
        if (fetchedAt <= 0) return;
        final java.util.List<android.widget.TextView> views;
        synchronized (FOOTER_VIEWS) {
            views = new ArrayList<>(FOOTER_VIEWS);
        }
        if (views.isEmpty()) return;
        final String stamp = stampFor(fetchedAt);
        for (final android.widget.TextView v : views) {
            try {
                v.post(() -> {
                    try {
                        CharSequence cur = v.getText();
                        if (cur == null
                                || !cur.toString().contains("已更新")) {
                            return;
                        }
                        String next = PAT_UPDATED_TIME.matcher(cur.toString())
                                .replaceAll("$1" + stamp);
                        if (!next.equals(cur.toString())) {
                            footerUpdating = true;
                            try { v.setText(next); }
                            finally { footerUpdating = false; }
                            Util.log("samsung footer text advanced to "
                                    + stamp);
                        }
                    } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {}
        }
    }
}
