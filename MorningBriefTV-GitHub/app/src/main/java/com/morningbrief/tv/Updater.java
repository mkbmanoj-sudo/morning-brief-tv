package com.morningbrief.tv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the app up to date without the laptop: checks the cloud build's version.json, downloads
 * a newer app, and asks Android to install it. The TV shows Android's "Install" screen; press OK.
 */
final class Updater {

    private static final String TAG = "MorningBriefUpdate";
    private static final String ACTION_DONE = "com.morningbrief.tv.INSTALL_DONE";
    private static final long CHECK_EVERY_MS = 60 * 60 * 1000L;

    interface Listener { void onStatus(String message); }

    private static final ExecutorService pool = Executors.newSingleThreadExecutor();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static long lastCheck;
    private static volatile boolean busy;

    private Updater() {}

    /** Checks at most once an hour unless [force] is true. */
    static void check(Activity activity, boolean force, Listener listener) {
        String base = Prefs.updateUrl(activity);
        if (base.isEmpty() || busy) return;
        long now = System.currentTimeMillis();
        if (!force && now - lastCheck < CHECK_EVERY_MS) return;
        lastCheck = now;
        busy = true;
        Context app = activity.getApplicationContext();
        pool.execute(() -> {
            try {
                JSONObject v = new JSONObject(readText(base + "version.json"));
                int latest = v.optInt("code", 0);
                int mine = installedCode(app);
                Log.i(TAG, "Installed " + mine + ", latest " + latest);
                if (latest <= mine) {
                    if (force) post(listener, "This app is up to date.");
                    return;
                }
                post(listener, "Downloading an update for the home screen…");
                File apk = new File(app.getCacheDir(), "update.apk");
                download(base + "app.apk", apk);
                String want = v.optString("sha256", "");
                if (!want.isEmpty() && !want.equalsIgnoreCase(sha256(apk))) {
                    Log.w(TAG, "Downloaded update didn't match its checksum; skipped");
                    post(listener, "The update didn't download correctly. It will try again later.");
                    return;
                }
                main.post(() -> install(activity, apk, listener));
            } catch (Exception e) {
                Log.w(TAG, "Update check failed: " + e);
                if (force) post(listener, "Couldn't check for updates right now.");
            } finally {
                busy = false;
            }
        });
    }

    private static void install(Activity activity, File apk, Listener listener) {
        Context app = activity.getApplicationContext();
        try {
            PackageInstaller pi = app.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(app.getPackageName());
            int id = pi.createSession(params);
            try (PackageInstaller.Session s = pi.openSession(id);
                 InputStream in = new FileInputStream(apk);
                 OutputStream out = s.openWrite("app.apk", 0, apk.length())) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                s.fsync(out);
                out.close();

                BroadcastReceiver r = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent i) {
                        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
                        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                            if (confirm != null) {
                                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                HomeWatcher.bypass(c, 2 * 60 * 1000L);
                                c.startActivity(confirm);
                                post(listener, "Update ready: choose Install and press OK.");
                            }
                        } else if (status != PackageInstaller.STATUS_SUCCESS) {
                            Log.w(TAG, "Install ended with status " + status + ": "
                                    + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
                            post(listener, "The update wasn't installed. It will offer it again later.");
                            try { c.unregisterReceiver(this); } catch (RuntimeException ignored) {}
                        }
                    }
                };
                IntentFilter f = new IntentFilter(ACTION_DONE);
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED);
                else app.registerReceiver(r, f);

                int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent done = PendingIntent.getBroadcast(app, id,
                        new Intent(ACTION_DONE).setPackage(app.getPackageName()), flags);
                s.commit(done.getIntentSender());
            }
        } catch (Exception e) {
            Log.w(TAG, "Couldn't start the install", e);
            post(listener, "Couldn't install the update. Allow this app to install apps in Settings.");
        }
    }

    @SuppressWarnings("deprecation")
    static int installedCode(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return p.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private static void post(Listener l, String msg) {
        if (l != null) main.post(() -> l.onStatus(msg));
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "MorningBriefTV-Updater");
        c.setUseCaches(false);
        // GitHub sends downloads through a redirect to another host; follow it by hand if needed.
        int code = c.getResponseCode();
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            String next = c.getHeaderField("Location");
            c.disconnect();
            if (next == null || !next.startsWith("https://")) throw new Exception("Bad redirect");
            return open(next);
        }
        if (code != 200) throw new Exception("HTTP " + code + " for " + url);
        return c;
    }

    private static String readText(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
            return b.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } finally {
            c.disconnect();
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) d.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : d.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
