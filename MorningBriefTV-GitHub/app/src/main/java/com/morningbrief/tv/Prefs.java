package com.morningbrief.tv;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Remembers whether today's prompt has already been shown. */
final class Prefs {
    private Prefs() {}

    private static final String FILE = "brief";
    private static final String KEY_LAST_PROMPT = "last_prompt_day";

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    /** True during the morning window if the prompt hasn't been shown yet today. */
    static boolean shouldPromptNow(Context c) {
        if (!sp(c).getBoolean("auto_prompt", true)) return false;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        int start = sp(c).getInt("morning_start", Config.MORNING_START_HOUR);
        int end = sp(c).getInt("morning_end", Config.MORNING_END_HOUR);
        if (hour < start || hour >= end) return false;
        return !today().equals(sp(c).getString(KEY_LAST_PROMPT, ""));
    }

    static void markPrompted(Context c) {
        sp(c).edit().putString(KEY_LAST_PROMPT, today()).apply();
    }

    // ---- home screen and settings changed from the brief page

    static String headline(Context c) { return sp(c).getString("headline", ""); }

    static void setHeadline(Context c, String h) { sp(c).edit().putString("headline", h).apply(); }

    static boolean homeTakeover(Context c) { return sp(c).getBoolean("home_takeover", true); }

    static float speechRate(Context c) { return sp(c).getFloat("speech_rate", Config.SPEECH_RATE); }

    static java.util.List<String> favorites(Context c) {
        String saved = sp(c).getString("favorites", "");
        java.util.List<String> out = new java.util.ArrayList<>();
        if (!saved.isEmpty()) {
            for (String s : saved.split("\n")) if (!s.trim().isEmpty()) out.add(s.trim());
        }
        if (out.isEmpty()) java.util.Collections.addAll(out, Config.FAVORITE_APPS);
        return out;
    }

    /** Saves the apps row after an edit on the TV, and marks it as not yet saved to the brief page. */
    static void setFavoritesFromTv(Context c, java.util.List<String> names) {
        StringBuilder b = new StringBuilder();
        for (String n : names) if (!n.trim().isEmpty()) b.append(n.replace("\n", " ").trim()).append('\n');
        sp(c).edit().putString("favorites", b.toString()).putBoolean("favorites_pending", true).apply();
    }

    /** Where the cloud build publishes the app; set from the brief page (tv/settings updateUrl). */
    static String updateUrl(Context c) { return sp(c).getString("update_url", Config.UPDATE_URL); }

    /** True while an apps-row edit made on the TV hasn't reached the brief page yet. */
    static boolean favoritesPending(Context c) { return sp(c).getBoolean("favorites_pending", false); }

    static void clearFavoritesPending(Context c) { sp(c).edit().putBoolean("favorites_pending", false).apply(); }

    /** Settings Claude saves in the brief page's storage (doc tv/settings). Unknown keys are ignored. */
    static void applyRemoteSettings(Context c, org.json.JSONObject s) {
        SharedPreferences.Editor e = sp(c).edit();
        if (s.has("morningStartHour")) e.putInt("morning_start", clamp(s.optInt("morningStartHour", Config.MORNING_START_HOUR), 0, 23));
        if (s.has("morningEndHour")) e.putInt("morning_end", clamp(s.optInt("morningEndHour", Config.MORNING_END_HOUR), 1, 24));
        if (s.has("autoPrompt")) e.putBoolean("auto_prompt", s.optBoolean("autoPrompt", true));
        if (s.has("homeTakeover")) e.putBoolean("home_takeover", s.optBoolean("homeTakeover", true));
        if (s.has("speechRate")) e.putFloat("speech_rate", (float) Math.max(0.6, Math.min(1.6, s.optDouble("speechRate", Config.SPEECH_RATE))));
        String up = s.optString("updateUrl", "");
        if (up.startsWith("https://github.com/") && up.endsWith("/")) e.putString("update_url", up);
        org.json.JSONArray fav = s.optJSONArray("favorites");
        // An edit made on the TV wins until the page has saved it.
        if (fav != null && !favoritesPending(c)) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < fav.length() && i < 20; i++) {
                String name = fav.optString(i, "").replace("\n", " ").trim();
                if (!name.isEmpty()) b.append(name).append('\n');
            }
            e.putString("favorites", b.toString());
        }
        e.apply();
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
