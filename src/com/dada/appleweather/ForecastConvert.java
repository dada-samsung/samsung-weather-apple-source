package com.dada.appleweather;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * v1.5: shared conversion of Hello Weather files/forecast.json payload to
 * the module snapshot format. Used by HelloHook (foreground capture, v1.4
 * fallback) and SamsungHook (root file bridge: a root service.d script
 * copies forecast.json into daemonapp filesDir, hook parses it on refresh,
 * no su call from the Samsung process, no Hello process needed).
 * Returns null for non-Apple source or missing current temperature.
 */
final class ForecastConvert {
    private ForecastConvert() {}

    static JSONObject convert(String text) throws Exception {
        JSONObject wrapper = new JSONObject(text);
        long fetchedAt = wrapper.optLong("fetchedAt", 0L);
        JSONObject fc = wrapper.optJSONObject("forecast");
        if (fc == null) return null;
        String sourceKey = fc.optString("sourceKey", "");
        String source = fc.optString("source", "");
        if (!"apple_weather".equals(sourceKey)
                && !source.toLowerCase().contains("apple")) {
            Util.log("forecast.json skip non-apple sourceKey=" + sourceKey);
            return null;
        }
        JSONObject units = fc.optJSONObject("units");
        String tempUnit = units == null ? null : units.optString("temperature", null);
        String windUnit = units == null ? null : units.optString("windSpeed", null);
        String pressureUnit = units == null ? null : units.optString("pressure", null);
        String visibilityUnit = units == null ? null : units.optString("visibility", null);
        JSONObject currently = fc.optJSONObject("currently");
        if (currently == null || num(currently, "temperature") == null) return null;

        JSONObject root = new JSONObject();
        root.put("updatedAtMs", fetchedAt > 0 ? fetchedAt : System.currentTimeMillis());
        root.put("sourceKey", sourceKey);
        putS(root, "timezone", fc.optString("timezone", null));
        // v1.6: snapshot coordinates (wrapper.query lat/lon strings) so the
        // Samsung side can refuse injecting this place's temperature into
        // other saved cities (bug: current-location temp shown on saved-city page).
        JSONObject query = wrapper.optJSONObject("query");
        Float qLat = query == null ? null : parseCoord(query.optString("lat", null));
        Float qLon = query == null ? null : parseCoord(query.optString("lon", null));
        if (qLat == null) qLat = num(fc, "latitude");
        if (qLon == null) qLon = num(fc, "longitude");
        putF(root, "lat", qLat);
        putF(root, "lon", qLon);

        JSONObject cur = new JSONObject();
        putF(cur, "tempC", Util.tempToC(num(currently, "temperature"), tempUnit));
        Float feels = num(currently, "apparentTemperature");
        if (feels != null) putF(cur, "feelsC", Util.tempToC(feels, tempUnit));
        Float dew = num(currently, "dewPoint");
        if (dew != null) putF(cur, "dewC", Util.tempToC(dew, tempUnit));
        putS(cur, "icon", currently.optString("icon", null));
        putS(cur, "summary", currently.optString("summary", null));
        putS(cur, "time", currently.optString("time", null));
        putF(cur, "humidity", Util.ratioToPercent(num(currently, "humidity")));
        Float pressure = num(currently, "pressure");
        if (pressure != null) putF(cur, "pressureHpa", Util.pressureToHpa(pressure, pressureUnit));
        putI(cur, "uv", currently.isNull("uvIndex") ? null : currently.optInt("uvIndex"));
        putI(cur, "aqi", currently.isNull("aqi") ? null : currently.optInt("aqi"));
        Float gust = num(currently, "windGust");
        if (gust != null) putF(cur, "windGustKmh", Util.windToKmh(gust, windUnit));
        Float wind = num(currently, "windSpeed");
        if (wind == null) wind = parseRangeMax(currently.optString("windSpeedWithUnits", null));
        if (wind != null) putF(cur, "windKmh", Util.windToKmh(wind, windUnit));
        putF(cur, "cloudCover", num(currently, "cloudCover"));
        putF(cur, "precipIntensity", num(currently, "precipIntensity"));
        putS(cur, "windBearingCode", currently.optString("windBearingCode", null));
        putF(cur, "windBearing", num(currently, "windBearing"));
        Float vis = num(currently, "visibility");
        if (vis == null) vis = parseRangeMax(currently.optString("visibilityWithUnitsLong", null));
        if (vis != null) putF(cur, "visibilityKm", Util.visibilityToKm(vis, visibilityUnit));
        root.put("current", cur);

        JSONArray hourly = new JSONArray();
        JSONObject hourlyObj = fc.optJSONObject("hourly");
        JSONArray hours = hourlyObj == null ? null : hourlyObj.optJSONArray("data");
        if (hours != null) {
            for (int i = 0; i < hours.length() && hourly.length() < 72; i++) {
                JSONObject h = hours.optJSONObject(i);
                if (h == null) continue;
                JSONObject o = new JSONObject();
                putS(o, "time", h.optString("time", null));
                Float t = num(h, "temperature");
                if (t != null) putF(o, "tempC", Util.tempToC(t, tempUnit));
                Float fl = num(h, "apparentTemperature");
                if (fl != null) putF(o, "feelsC", Util.tempToC(fl, tempUnit));
                putS(o, "icon", h.optString("icon", null));
                putF(o, "precipProb", Util.ratioToPercent(num(h, "precipProbability")));
                putF(o, "humidity", Util.ratioToPercent(num(h, "humidity")));
                putF(o, "cloudCover", Util.ratioToPercent(num(h, "cloudCover")));
                Float hd = num(h, "dewPoint");
                if (hd != null) putF(o, "dewC", Util.tempToC(hd, tempUnit));
                Float hp = num(h, "pressure");
                if (hp != null) putF(o, "pressureHpa", Util.pressureToHpa(hp, pressureUnit));
                Float hv = num(h, "visibility");
                if (hv == null) hv = parseRangeMax(h.optString("visibilityWithUnitsLong", null));
                if (hv != null) putF(o, "visibilityKm", Util.visibilityToKm(hv, visibilityUnit));
                Float hg = num(h, "windGust");
                if (hg != null) putF(o, "windGustKmh", Util.windToKmh(hg, windUnit));
                Float w = num(h, "windSpeed");
                if (w == null) w = parseRangeMax(h.optString("windSpeedWithUnits", null));
                if (w != null) putF(o, "windKmh", Util.windToKmh(w, windUnit));
                putS(o, "windBearingCode", h.optString("windBearingCode", null));
                putF(o, "windBearing", num(h, "windBearing"));
                putI(o, "uv", h.isNull("uvIndex") ? null : h.optInt("uvIndex"));
                hourly.put(o);
            }
        }
        root.put("hourly", hourly);

        JSONArray daily = new JSONArray();
        JSONObject dailyObj = fc.optJSONObject("daily");
        JSONArray days = dailyObj == null ? null : dailyObj.optJSONArray("data");
        if (days != null) {
            for (int i = 0; i < days.length() && daily.length() < 16; i++) {
                JSONObject d = days.optJSONObject(i);
                if (d == null) continue;
                JSONObject o = new JSONObject();
                putS(o, "time", d.optString("time", null));
                Float max = num(d, "temperatureMax");
                if (max != null) putF(o, "maxC", Util.tempToC(max, tempUnit));
                Float min = num(d, "temperatureMin");
                if (min != null) putF(o, "minC", Util.tempToC(min, tempUnit));
                putS(o, "icon", d.optString("icon", null));
                putF(o, "precipProb", Util.ratioToPercent(num(d, "precipProbability")));
                putS(o, "sunrise", d.optString("sunriseTime", null));
                putS(o, "sunset", d.optString("sunsetTime", null));
                putI(o, "uv", d.isNull("uvIndex") ? null : d.optInt("uvIndex"));
                putI(o, "aqi", d.isNull("aqi") ? null : d.optInt("aqi"));
                daily.put(o);
            }
        }
        root.put("daily", daily);
        return root;
    }

    private static Float parseCoord(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            double d = Double.parseDouble(s.trim());
            return Double.isNaN(d) ? null : (float) d;
        } catch (Throwable e) { return null; }
    }

    private static Float num(JSONObject o, String k) {
        if (o == null || o.isNull(k)) return null;
        double d = o.optDouble(k, Double.NaN);
        return Double.isNaN(d) ? null : (float) d;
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
}
