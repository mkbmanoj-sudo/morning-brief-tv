package com.morningbrief.tv;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * Shows the Morning Brief home screen whenever Amazon's home screen comes up (Home button,
 * or backing out of an app). Amazon's own screens are still reachable: the home screen's
 * "Inputs & Live TV", "All apps" and "Settings" tiles pause the takeover for a few minutes.
 */
public class HomeWatcher extends AccessibilityService {

    private static final String TAG = "MorningBriefHome";
    private static final String PREFS = "home_watcher";
    private static final String KEY_BYPASS_UNTIL = "bypass_until";

    private long lastLaunch;
    private long lastOtherAmazonScreen;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable showHome = this::showHome;

    /** Wait this long after Amazon's home appears, in case it's only on its way to Settings, Inputs etc. */
    private static final long SETTLE_MS = 900;

    /** Lets Amazon's home screen show for a while (for inputs, Live TV, settings). */
    static void bypass(Context c, long millis) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putLong(KEY_BYPASS_UNTIL, System.currentTimeMillis() + millis).apply();
    }

    /** Ends the pause as soon as you're back on the Morning Brief home screen. */
    static void endBypass(Context c) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_BYPASS_UNTIL).apply();
    }

    private boolean bypassed() {
        return System.currentTimeMillis() < getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_BYPASS_UNTIL, 0);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = event.getPackageName();
        CharSequence cls = event.getClassName();
        if (pkg == null) return;
        Log.i(TAG, "Window: " + pkg + " / " + cls);
        String p = pkg.toString();
        String cn = cls == null ? "" : cls.toString();
        boolean amazonHome = Config.AMAZON_LAUNCHER.equals(p) && cn.contains("HomeActivity");
        if (!amazonHome) {
            // Any other screen (Settings, Inputs, an app, our own) cancels a pending takeover.
            handler.removeCallbacks(showHome);
            if (p.startsWith("com.amazon.")) lastOtherAmazonScreen = System.currentTimeMillis();
            return;
        }
        if (!Prefs.homeTakeover(this)) { Log.i(TAG, "Takeover is turned off in settings"); return; }
        if (bypassed()) { Log.i(TAG, "Takeover paused for Amazon's screens"); return; }
        if (System.currentTimeMillis() - lastOtherAmazonScreen < 1500) {
            // Settings, Inputs and the like pass through Amazon's home on the way: leave them alone.
            Log.i(TAG, "Amazon screen just opened; leaving it alone");
            return;
        }
        handler.removeCallbacks(showHome);
        handler.postDelayed(showHome, SETTLE_MS);
    }

    private void showHome() {
        long now = System.currentTimeMillis();
        if (now - lastLaunch < 1500) return;
        if (now - lastOtherAmazonScreen < SETTLE_MS) {
            Log.i(TAG, "Another Amazon screen opened; leaving it alone");
            return;
        }
        lastLaunch = now;
        Log.i(TAG, "Showing the Morning Brief home screen");
        Intent i = new Intent(this, HomeActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't show the home screen", e);
        }
    }

    @Override
    public void onInterrupt() {}
}
