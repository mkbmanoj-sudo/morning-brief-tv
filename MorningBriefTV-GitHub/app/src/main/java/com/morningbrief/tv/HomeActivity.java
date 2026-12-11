package com.morningbrief.tv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The custom home screen (v2): a large preview of whatever is focused, a slim morning-brief bar,
 * and picture rows (YouTube, your apps, news, Watch Later, rows from the morning task).
 * A hidden page link picks up settings and commands that Claude leaves in the brief page's storage.
 */
public class HomeActivity extends Activity {

    private static final String TAG = "MorningBriefHome";
    private static final long PAGE_REFRESH_MS = 15 * 60 * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView clock, date, headline, status;
    private TextView heroEyebrow, heroTitle, heroMeta, heroHint;
    private ImageView backdrop;
    private LinearLayout appsRow, rowsBox;
    private ScrollView scroll;
    private Button btnRead;

    private WebView pageLink;
    private MediaRows mediaRows;
    private long lastPageLoad;

    private JavaScriptReplyProxy pageReply;
    private Ui.Hero shownHero;
    private View pendingFocus;
    private int backdropToken;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateClock();
            handler.postDelayed(this, 30_000);
        }
    };

    private final Runnable refreshPage = new Runnable() {
        @Override
        public void run() {
            loadPageLink();
            mediaRows.refreshNews();
            handler.postDelayed(this, PAGE_REFRESH_MS);
        }
    };

    private final Runnable heroUpdate = () -> showHero(heroFor(pendingFocus));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        clock = findViewById(R.id.home_clock);
        date = findViewById(R.id.home_date);
        headline = findViewById(R.id.home_headline);
        status = findViewById(R.id.home_status);
        heroEyebrow = findViewById(R.id.home_hero_eyebrow);
        heroTitle = findViewById(R.id.home_hero_title);
        heroMeta = findViewById(R.id.home_hero_meta);
        heroHint = findViewById(R.id.home_hero_hint);
        backdrop = findViewById(R.id.home_backdrop);
        appsRow = findViewById(R.id.home_apps);
        rowsBox = findViewById(R.id.home_rows);
        scroll = findViewById(R.id.home_scroll);
        btnRead = findViewById(R.id.home_read);
        Button btnShow = findViewById(R.id.home_show);
        Button btnTopics = findViewById(R.id.home_topics);
        Button btnInputs = findViewById(R.id.home_inputs);
        Button btnSettings = findViewById(R.id.home_settings);

        btnRead.setOnClickListener(v -> openBrief("read"));
        btnShow.setOnClickListener(v -> openBrief("show"));
        btnTopics.setOnClickListener(v -> openBrief("topics"));
        btnInputs.setOnClickListener(v -> {
            openAmazonHome();
            setStatus("Choose Inputs in Amazon's menu on the left.");
        });
        btnSettings.setOnClickListener(v -> openSettings());
        for (View b : new View[] {btnRead, btnShow, btnTopics, btnInputs, btnSettings}) Ui.focusGrow(b, 1.06f);

        Ui.setHero(btnInputs, new Ui.Hero("Amazon home screen", "Inputs & Live TV",
                "Opens Amazon's home screen, where Inputs and Live TV are", "Press OK to open"));
        Ui.setHero(btnSettings, new Ui.Hero("Settings", "TV settings",
                "Network, display, sound, apps and more", "Press OK to open"));

        String saved = Prefs.headline(this);
        if (!saved.isEmpty()) headline.setText(saved);

        setUpFades();
        mediaRows = new MediaRows(this, findViewById(R.id.home_media_top), findViewById(R.id.home_media));
        setUpPageLink();
        buildRows();

        getWindow().getDecorView().getViewTreeObserver().addOnGlobalFocusChangeListener((oldF, newF) -> {
            pendingFocus = newF;
            handler.removeCallbacks(heroUpdate);
            handler.postDelayed(heroUpdate, 160);
        });
        showHero(briefHero());
        handleTestIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleTestIntent(intent);
    }

    /** Lets the laptop's test script open the Add app list or an app's menu directly. */
    private void handleTestIntent(Intent i) {
        String t = i == null ? null : i.getStringExtra("test");
        if (t == null) return;
        handler.postDelayed(() -> {
            if ("add".equals(t)) {
                showAddDialog();
            } else if ("menu".equals(t)) {
                for (int k = 0; k < appsRow.getChildCount(); k++) {
                    View c = appsRow.getChildAt(k);
                    if (c.getTag(R.id.fav_name) != null) { c.requestFocus(); showTileMenu(c); break; }
                }
            }
        }, 1500);
    }

    @Override
    protected void onResume() {
        super.onResume();
        HomeWatcher.endBypass(this);
        WakeService.start(this);
        updateClock();
        handler.removeCallbacks(tick);
        handler.post(tick);
        if (System.currentTimeMillis() - lastPageLoad > 10 * 60 * 1000L) loadPageLink();
        mediaRows.refreshNews();
        Updater.check(this, false, this::setStatus);
        handler.removeCallbacks(refreshPage);
        handler.postDelayed(refreshPage, PAGE_REFRESH_MS);
        buildRows();
        if (getCurrentFocus() == null) btnRead.requestFocus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
        handler.removeCallbacks(refreshPage);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (pageLink != null) pageLink.destroy();
        if (mediaRows != null) mediaRows.shutdown();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // This is the home screen: Back returns to the top.
        scroll.smoothScrollTo(0, 0);
        btnRead.requestFocus();
    }

    // ---------------------------------------------------------------- top area

    private void updateClock() {
        Date now = new Date();
        clock.setText(new SimpleDateFormat("h:mm", Locale.US).format(now));
        date.setText(new SimpleDateFormat("EEEE, MMMM d", Locale.US).format(now));
    }

    private void openBrief(String action) {
        Intent i = new Intent(this, BriefActivity.class);
        i.putExtra(BriefActivity.EXTRA_ACTION, action);
        startActivity(i);
    }

    /** Darkens the backdrop towards the left and the bottom so text stays readable over it. */
    private void setUpFades() {
        int bg = Ui.BG & 0x00FFFFFF;
        GradientDrawable h = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, new int[] {
                0xFF000000 | bg, 0xEB000000 | bg, 0x73000000 | bg, 0x26000000 | bg});
        GradientDrawable v = new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] {
                0xFF000000 | bg, 0x99000000 | bg, 0x00000000 | bg, 0x00000000 | bg});
        findViewById(R.id.home_fade_h).setBackground(h);
        findViewById(R.id.home_fade_v).setBackground(v);
    }

    // ---------------------------------------------------------------- the big preview

    private Ui.Hero briefHero() {
        return new Ui.Hero("Your morning brief  ·  " + new SimpleDateFormat("EEEE", Locale.US).format(new Date()),
                headline.getText().toString(), "From your email, markets, listings and topics",
                "Read it aloud, show it on screen, or change your topics");
    }

    private Ui.Hero heroFor(View focused) {
        Ui.Hero h = focused == null ? null : Ui.heroOf(focused);
        return h != null ? h : briefHero();
    }

    private void showHero(Ui.Hero h) {
        if (h == null) return;
        heroEyebrow.setText(h.eyebrow);
        heroTitle.setText(h.title);
        heroMeta.setText(h.meta);
        heroHint.setText(h.hint);
        heroHint.setVisibility(h.hint.isEmpty() ? View.GONE : View.VISIBLE);
        boolean samePicture = shownHero != null && shownHero.backdrops != null && h.backdrops != null
                && shownHero.backdrops[0].equals(h.backdrops[0]);
        shownHero = h;
        if (samePicture) return;
        final int token = ++backdropToken;
        if (h.backdrops == null) {
            backdrop.animate().cancel();
            backdrop.animate().alpha(0f).setDuration(200).start();
            return;
        }
        mediaRows.loadBackdrop(h.backdrops, b -> {
            if (token != backdropToken) return;
            backdrop.animate().cancel();
            if (b == null) {
                backdrop.animate().alpha(0f).setDuration(200).start();
            } else if (backdrop.getAlpha() > 0.05f) {
                backdrop.animate().alpha(0f).setDuration(110).withEndAction(() -> {
                    if (token != backdropToken) return;
                    backdrop.setImageBitmap(b);
                    backdrop.animate().alpha(1f).setDuration(220).start();
                }).start();
            } else {
                backdrop.setImageBitmap(b);
                backdrop.animate().alpha(1f).setDuration(260).start();
            }
        });
    }

    // ---------------------------------------------------------------- apps row

    private void buildRows() {
        View focused = getCurrentFocus();
        boolean appsHadFocus = focused != null && isInside(focused, appsRow);
        int focusIndex = appsHadFocus ? appsRow.indexOfChild(focused) : -1;

        appsRow.removeAllViews();
        PackageManager pm = getPackageManager();
        List<ResolveInfo> tvApps = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0);
        List<String> used = new ArrayList<>();
        for (String wanted : Prefs.favorites(this)) {
            ResolveInfo match = findApp(tvApps, wanted, used);
            if (match == null) continue;
            used.add(match.activityInfo.packageName);
            View tile = appTile(match, pm);
            tile.setTag(R.id.fav_name, wanted);
            tile.setOnLongClickListener(v -> { showTileMenu(v); return true; });
            appsRow.addView(tile);
        }
        View add = textTile("+  Add app", v -> showAddDialog());
        Ui.setHero(add, new Ui.Hero("Your apps", "Add an app",
                "Pick any app on this TV to put it in this row",
                "Hold OK, or press \u2630, on an app to move or remove it"));
        appsRow.addView(add);
        View all = textTile("All apps", v -> {
            openAmazonHome();
            setStatus("Your apps are in Amazon's menu on the left.");
        });
        Ui.setHero(all, new Ui.Hero("Your apps", "All apps", "Every app on this TV, in Amazon's app list", "Press OK to open"));
        appsRow.addView(all);

        if (focusIndex >= 0) {
            appsRow.getChildAt(Math.min(focusIndex, appsRow.getChildCount() - 1)).requestFocus();
        }
    }

    // ---------------------------------------------------------------- editing the apps row on the TV

    /** The row's app names in screen order, then any saved names not on this TV (kept for later). */
    private List<String> currentFavorites() {
        List<String> shown = new ArrayList<>();
        for (int i = 0; i < appsRow.getChildCount(); i++) {
            Object n = appsRow.getChildAt(i).getTag(R.id.fav_name);
            if (n instanceof String) shown.add((String) n);
        }
        List<String> out = new ArrayList<>(shown);
        for (String f : Prefs.favorites(this)) if (!out.contains(f)) out.add(f);
        return out;
    }

    private void showAddDialog() {
        PackageManager pm = getPackageManager();
        List<String> inRow = new ArrayList<>();
        for (int i = 0; i < appsRow.getChildCount(); i++) {
            Object n = appsRow.getChildAt(i).getContentDescription();
            if (n != null) inRow.add(n.toString().toLowerCase(Locale.US));
        }
        List<String> labels = new ArrayList<>();
        for (ResolveInfo r : pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
            if (r.activityInfo.packageName.equals(getPackageName())) continue;
            String label = String.valueOf(r.loadLabel(pm)).trim();
            if (label.isEmpty() || inRow.contains(label.toLowerCase(Locale.US)) || labels.contains(label)) continue;
            labels.add(label);
        }
        if (labels.isEmpty()) {
            setStatus("Every app on this TV is already in your row.");
            return;
        }
        Collections.sort(labels, String.CASE_INSENSITIVE_ORDER);
        String[] items = labels.toArray(new String[0]);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Add an app to your row")
                .setItems(items, (d, which) -> {
                    List<String> fav = currentFavorites();
                    // New apps go just before any saved names that aren't on this TV.
                    int at = 0;
                    for (int i = 0; i < appsRow.getChildCount(); i++) {
                        if (appsRow.getChildAt(i).getTag(R.id.fav_name) != null) at++;
                    }
                    fav.add(Math.min(at, fav.size()), items[which]);
                    saveFavorites(fav, items[which], "Added " + items[which] + ".");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showTileMenu(View tile) {
        Object n = tile.getTag(R.id.fav_name);
        if (!(n instanceof String)) return;
        String name = (String) n;
        String label = tile.getContentDescription() == null ? name : tile.getContentDescription().toString();
        String[] items = {"Move left", "Move right", "Remove from this row"};
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(label)
                .setItems(items, (d, which) -> {
                    List<String> fav = currentFavorites();
                    int i = fav.indexOf(name);
                    if (i < 0) return;
                    if (which == 0 && i > 0) {
                        Collections.swap(fav, i, i - 1);
                        saveFavorites(fav, name, "");
                    } else if (which == 1 && i < fav.size() - 1 && i + 1 < shownCount()) {
                        Collections.swap(fav, i, i + 1);
                        saveFavorites(fav, name, "");
                    } else if (which == 2) {
                        fav.remove(i);
                        saveFavorites(fav, null, "Removed " + label + ". Use + Add app to put it back.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private int shownCount() {
        int c = 0;
        for (int i = 0; i < appsRow.getChildCount(); i++) if (appsRow.getChildAt(i).getTag(R.id.fav_name) != null) c++;
        return c;
    }

    private void saveFavorites(List<String> fav, String focusName, String message) {
        Prefs.setFavoritesFromTv(this, fav);
        buildRows();
        View target = null;
        for (int i = 0; i < appsRow.getChildCount(); i++) {
            View c = appsRow.getChildAt(i);
            if (focusName != null && focusName.equals(c.getTag(R.id.fav_name))) target = c;
        }
        if (target == null && appsRow.getChildCount() > 0) target = appsRow.getChildAt(0);
        if (target != null) target.requestFocus();
        if (!message.isEmpty()) setStatus(message);
        pushFavorites();
    }

    /** Sends the TV's apps row to the brief page, which saves it in tv/settings. */
    private void pushFavorites() {
        if (pageReply == null) { loadPageLink(); return; } // sent once the page is back
        try {
            pageReply.postMessage("favorites:" + new JSONArray(Prefs.favorites(this)));
            Log.i(TAG, "Sent apps row to the brief page");
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't send apps row yet", e);
        }
    }

    /** Matches by the app's name on the TV, e.g. "Hulu" or "Prime Video". */
    private ResolveInfo findApp(List<ResolveInfo> apps, String wanted, List<String> used) {
        String w = wanted.toLowerCase(Locale.US);
        ResolveInfo partial = null;
        for (ResolveInfo r : apps) {
            String pkg = r.activityInfo.packageName;
            if (used.contains(pkg) || pkg.equals(getPackageName())) continue;
            if (pkg.equalsIgnoreCase(wanted)) return r;
            String label = String.valueOf(r.loadLabel(getPackageManager())).toLowerCase(Locale.US);
            if (label.equals(w)) return r;
            // Whole words only, so "Max" finds "HBO Max" but not "Newsmax".
            if (partial == null && (label.startsWith(w + " ") || label.endsWith(" " + w)
                    || label.contains(" " + w + " "))) partial = r;
        }
        return partial;
    }

    private View appTile(ResolveInfo r, PackageManager pm) {
        String pkg = r.activityInfo.packageName;
        String label = String.valueOf(r.loadLabel(pm));
        FrameLayout tile = baseTile();
        Drawable banner = r.activityInfo.loadBanner(pm);
        if (banner == null) banner = r.activityInfo.applicationInfo.loadBanner(pm);
        if (banner != null) {
            ImageView img = new ImageView(this);
            img.setImageDrawable(banner);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            tile.addView(img, 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            tile.addView(tileLabel(label));
        }
        tile.setContentDescription(label);
        Ui.setHero(tile, new Ui.Hero("Your apps", label, "", "Press OK to open " + label));
        tile.setOnClickListener(v -> {
            Intent launch = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (launch == null) launch = new Intent(Intent.ACTION_MAIN).setComponent(
                    new ComponentName(pkg, r.activityInfo.name));
            startSafely(launch);
        });
        return tile;
    }

    private View textTile(String text, View.OnClickListener onClick) {
        FrameLayout tile = baseTile();
        tile.addView(tileLabel(text));
        tile.setContentDescription(text);
        if (onClick != null) tile.setOnClickListener(onClick);
        return tile;
    }

    private FrameLayout baseTile() {
        FrameLayout tile = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(116), dp(65));
        lp.setMarginEnd(dp(11));
        tile.setLayoutParams(lp);
        tile.setFocusable(true);
        tile.setClickable(true);
        tile.setBackground(Ui.rounded(this, Ui.CARD, 7));
        tile.setClipToOutline(true);
        tile.setForeground(Ui.ring(this, 7));
        Ui.focusGrow(tile, 1.08f);
        return tile;
    }

    private TextView tileLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFFE2E8F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(8), 0, dp(8), 0);
        t.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return t;
    }

    private void openSettings() {
        HomeWatcher.bypass(this, 3 * 60 * 1000L);
        startSafely(new Intent(Settings.ACTION_SETTINGS));
    }

    // ---------------------------------------------------------------- remote Up/Down

    /** The rows, top to bottom. Up and Down move between them; Left and Right stay inside one. */
    private List<ViewGroup> navRows() {
        List<ViewGroup> rows = new ArrayList<>();
        rows.add(findViewById(R.id.home_topbar));
        rows.add(findViewById(R.id.home_hero_buttons));
        collectTaggedRows(rowsBox, rows);
        List<ViewGroup> nonEmpty = new ArrayList<>();
        for (ViewGroup r : rows) if (r != null && r.getChildCount() > 0) nonEmpty.add(r);
        return nonEmpty;
    }

    private void collectTaggedRows(View v, List<ViewGroup> out) {
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        if (MediaRows.ROW_TAG.equals(g.getTag())) { out.add(g); return; }
        for (int i = 0; i < g.getChildCount(); i++) collectTaggedRows(g.getChildAt(i), out);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_MENU) {
            View f = getCurrentFocus();
            if (f != null && f.getTag(R.id.fav_name) != null) {
                if (event.getAction() == KeyEvent.ACTION_UP) showTileMenu(f);
                return true;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP)) {
            if (moveVertically(code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1)) return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean moveVertically(int dir) {
        View focused = getCurrentFocus();
        List<ViewGroup> rows = navRows();
        int current = -1;
        for (int i = 0; i < rows.size() && focused != null; i++) {
            if (isInside(focused, rows.get(i))) { current = i; break; }
        }
        int next = current < 0 ? 0 : current + dir;
        if (next < 0 || next >= rows.size()) return true; // stay put at the top and bottom
        ViewGroup row = rows.get(next);
        View target = closestChild(row, focused);
        if (target == null) return false;
        target.requestFocus();
        if (isInside(row, rowsBox)) {
            scroll.smoothScrollTo(0, Math.max(0, offsetInRows(rowBlock(row))));
        } else {
            scroll.smoothScrollTo(0, 0);
        }
        return true;
    }

    /** The block holding a row's label and its cards. */
    private View rowBlock(ViewGroup line) {
        View p = line;
        for (int i = 0; i < 2 && p.getParent() instanceof View && p.getParent() != rowsBox; i++) {
            p = (View) p.getParent();
        }
        return p;
    }

    private int offsetInRows(View v) {
        int y = 0;
        for (View p = v; p != null && p != rowsBox; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
            y += p.getTop();
        }
        return y;
    }

    private static boolean isInside(View v, ViewGroup parent) {
        for (View p = v; p != null; p = p.getParent() instanceof View ? (View) p.getParent() : null) {
            if (p == parent) return true;
        }
        return false;
    }

    /** The child of [row] lined up best with the focused item, so Down from Netflix lands below Netflix. */
    private View closestChild(ViewGroup row, View from) {
        int fromX = Integer.MIN_VALUE;
        if (from != null) {
            int[] loc = new int[2];
            from.getLocationOnScreen(loc);
            fromX = loc[0] + from.getWidth() / 2;
        }
        View best = null;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < row.getChildCount(); i++) {
            View c = row.getChildAt(i);
            if (!c.isFocusable() || c.getVisibility() != View.VISIBLE) continue;
            if (fromX == Integer.MIN_VALUE) return c;
            int[] loc = new int[2];
            c.getLocationOnScreen(loc);
            int d = Math.abs(loc[0] + c.getWidth() / 2 - fromX);
            if (d < bestDist) { bestDist = d; best = c; }
        }
        return best;
    }

    private void openAmazonHome() {
        HomeWatcher.bypass(this, 3 * 60 * 1000L);
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setPackage(Config.AMAZON_LAUNCHER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!startSafely(home)) {
            Intent any = getPackageManager().getLaunchIntentForPackage(Config.AMAZON_LAUNCHER);
            if (any != null) startSafely(any);
        }
    }

    private boolean startSafely(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't open " + i, e);
            setStatus("Couldn't open that on this TV.");
            return false;
        }
    }

    private void setStatus(String text) {
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        handler.postDelayed(() -> status.setVisibility(View.GONE), 6000);
    }

    private int dp(int v) {
        return Ui.dp(this, v);
    }

    // ---------------------------------------------------------------- link to the brief page

    @SuppressLint("SetJavaScriptEnabled")
    private void setUpPageLink() {
        pageLink = findViewById(R.id.home_pagelink);
        WebSettings s = pageLink.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(pageLink, true);
        pageLink.setWebViewClient(new WebViewClient());
        pageLink.setFocusable(false);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        WebViewCompat.addWebMessageListener(pageLink, "BriefBridge", Collections.singleton("*"),
                (view, message, origin, isMain, reply) -> onPageMessage(message.getData(), reply));
    }

    private void loadPageLink() {
        if (pageLink == null) return;
        lastPageLoad = System.currentTimeMillis();
        pageLink.loadUrl(Config.BRIEF_URL);
    }

    private void onPageMessage(String data, JavaScriptReplyProxy reply) {
        if (data == null || !data.startsWith("__")) return;
        pageReply = reply;
        try {
            if (data.startsWith("__headline__:")) {
                String h = data.substring("__headline__:".length()).trim();
                if (!h.isEmpty()) {
                    headline.setText(h);
                    Prefs.setHeadline(this, h);
                    if (Ui.heroOf(getCurrentFocus() == null ? btnRead : getCurrentFocus()) == null) showHero(briefHero());
                }
            } else if (data.startsWith("__youtube__:")) {
                mediaRows.onYoutubeProfile(new JSONObject(data.substring("__youtube__:".length())));
            } else if (data.startsWith("__rows__:")) {
                mediaRows.onTaskRows(new JSONObject(data.substring("__rows__:".length())));
            } else if (data.startsWith("__settings__:")) {
                JSONObject st = new JSONObject(data.substring("__settings__:".length()));
                if (Prefs.favoritesPending(this)) {
                    JSONArray remote = st.optJSONArray("favorites");
                    if (remote != null && remote.toString().equals(new JSONArray(Prefs.favorites(this)).toString())) {
                        Prefs.clearFavoritesPending(this);
                        Log.i(TAG, "Apps row saved to the brief page");
                    } else {
                        pushFavorites();
                    }
                }
                applySettings(st);
            } else if (data.startsWith("__command__:")) {
                JSONObject c = new JSONObject(data.substring("__command__:".length()));
                String id = c.optString("id");
                Log.i(TAG, "Command from Claude: " + c);
                runCommand(c);
                if (!id.isEmpty()) reply.postMessage("ack:" + id);
            }
        } catch (Exception e) {
            Log.w(TAG, "Bad message from page", e);
        }
    }

    private void applySettings(JSONObject s) {
        Prefs.applyRemoteSettings(this, s);
        Log.i(TAG, "Settings from Claude: " + s);
        buildRows();
    }

    /** Commands: open an app, show/read the brief, go home, show a message. */
    private void runCommand(JSONObject c) {
        String action = c.optString("action");
        String target = c.optString("target");
        switch (action) {
            case "open": {
                PackageManager pm = getPackageManager();
                List<ResolveInfo> apps = pm.queryIntentActivities(
                        new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0);
                ResolveInfo r = findApp(apps, target, new ArrayList<>());
                if (r == null) {
                    setStatus("Couldn't find " + target + " on this TV.");
                } else {
                    Intent launch = pm.getLeanbackLaunchIntentForPackage(r.activityInfo.packageName);
                    if (launch != null) startSafely(launch);
                }
                break;
            }
            case "read_brief": openBrief("read"); break;
            case "show_brief": openBrief("show"); break;
            case "home": startSafely(new Intent(this, HomeActivity.class)); break;
            case "message": setStatus(c.optString("text")); break;
            case "check_update": Updater.check(this, true, this::setStatus); break;
            default: Log.w(TAG, "Unknown command " + action);
        }
    }
}
