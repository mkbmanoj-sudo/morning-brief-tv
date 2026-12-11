package com.morningbrief.tv;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.util.Xml;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Picture rows on the home screen: new uploads from your YouTube channels (read straight from
 * YouTube's public channel feeds), headlines from your news apps' public feeds, your Watch Later
 * list, and rows the morning task writes (such as "New on your services").
 */
class MediaRows {

    private static final String TAG = "MorningBriefHome";
    private static final String YOUTUBE_PKG = "com.amazon.firetv.youtube";
    private static final long NEW_WINDOW_MS = 3L * 24 * 60 * 60 * 1000;
    private static final long BADGE_WINDOW_MS = 24L * 60 * 60 * 1000;
    private static final int MAX_NEW = 24;
    private static final int MAX_NEWS = 12;
    /** Marks a horizontal row of cards, for the home screen's Up/Down handling. */
    static final String ROW_TAG = "home_row";

    interface BitmapCallback { void done(Bitmap b); }

    static class Item {
        String title = "";
        String subtitle = "";
        String image;      // https only
        String videoId;    // YouTube
        String app;        // app name on the TV, e.g. "Netflix"
        String url;        // optional link (https)
        String source;     // news source name
        int color;         // news source colour
        String eyebrow;    // preview label
        long published;
    }

    private final Activity activity;
    private final LinearLayout top;
    private final LinearLayout container;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(10 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private final LruCache<String, Bitmap> backdrops = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private final Set<String> missing = Collections.synchronizedSet(new HashSet<>());
    private Map<String, String> packages;

    private View youtubeRow, newsRow, watchLaterRow;
    private final List<View> taskRows = new ArrayList<>();
    private long lastYoutubeFetch, lastNewsFetch;

    MediaRows(Activity activity, LinearLayout top, LinearLayout container) {
        this.activity = activity;
        this.top = top;
        this.container = container;
    }

    void shutdown() { pool.shutdownNow(); }

    // ---------------------------------------------------------------- YouTube

    /** Called with doc profile/youtube: {channels:[{id,name}], watchLater:[{id,title}]}. */
    void onYoutubeProfile(JSONObject p) {
        JSONArray wl = p.optJSONArray("watchLater");
        if (wl != null && wl.length() > 0) {
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < wl.length(); i++) {
                JSONObject o = wl.optJSONObject(i);
                if (o == null || !validId(o.optString("id"))) continue;
                Item it = new Item();
                it.videoId = o.optString("id");
                it.title = o.optString("title");
                it.subtitle = "Watch later";
                it.eyebrow = "Watch later";
                it.image = thumb(it.videoId);
                items.add(it);
            }
            watchLaterRow = replaceRow(container, watchLaterRow, "Your Watch Later", items, newsRow == null ? 0 : 1);
        }
        JSONArray ch = p.optJSONArray("channels");
        if (ch == null || System.currentTimeMillis() - lastYoutubeFetch < 10 * 60 * 1000L) return;
        lastYoutubeFetch = System.currentTimeMillis();
        List<String[]> channels = new ArrayList<>();
        for (int i = 0; i < ch.length() && i < 40; i++) {
            JSONObject o = ch.optJSONObject(i);
            if (o != null && o.optString("id").matches("UC[\\w-]{22}")) {
                channels.add(new String[] {o.optString("id"), o.optString("name")});
            }
        }
        pool.execute(() -> {
            List<Item> fresh = new ArrayList<>();
            List<Item> latest = new ArrayList<>();
            long cutoff = System.currentTimeMillis() - NEW_WINDOW_MS;
            for (String[] c : channels) {
                try {
                    List<Item> items = readYoutubeFeed(c[0], c[1]);
                    long newest = 0;
                    for (Item it : items) {
                        newest = Math.max(newest, it.published);
                        if (it.published >= cutoff) fresh.add(it);
                    }
                    Collections.sort(items, (a, b) -> Long.compare(b.published, a.published));
                    for (int i = 0; i < items.size() && i < 2; i++) latest.add(items.get(i));
                    Log.i(TAG, "Feed " + c[1] + ": " + items.size() + " videos, newest "
                            + (newest == 0 ? "unknown" : ago(newest)));
                } catch (Exception e) {
                    Log.w(TAG, "Feed failed for " + c[1] + ": " + e);
                }
            }
            String rowTitle = "New from your YouTube channels";
            if (fresh.isEmpty()) {
                fresh = latest;
                rowTitle = "Latest from your YouTube channels";
            }
            final String title = rowTitle;
            Collections.sort(fresh, (a, b) -> Long.compare(b.published, a.published));
            List<Item> pick = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Item it : fresh) {
                if (seen.add(it.videoId)) pick.add(it);
                if (pick.size() >= MAX_NEW) break;
            }
            Log.i(TAG, "New YouTube videos: " + pick.size());
            main.post(() -> youtubeRow = replaceRow(top, youtubeRow, title, pick, 0));
        });
    }

    private List<Item> readYoutubeFeed(String channelId, String channelName) throws Exception {
        List<Item> out = new ArrayList<>();
        for (Item it : readFeed("https://www.youtube.com/feeds/videos.xml?channel_id=" + channelId)) {
            if (!validId(it.videoId)) continue;
            it.subtitle = channelName;
            it.eyebrow = channelName;
            it.image = thumb(it.videoId);
            out.add(it);
        }
        return out;
    }

    private static boolean validId(String id) { return id != null && id.matches("[\\w-]{11}"); }

    private static String thumb(String id) { return "https://i.ytimg.com/vi/" + id + "/mqdefault.jpg"; }

    private static String[] bigThumbs(String id) {
        return new String[] {"https://i.ytimg.com/vi/" + id + "/maxresdefault.jpg",
                "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg"};
    }

    // ---------------------------------------------------------------- news

    /** Reads every news source's public headline feed; at most every 15 minutes. */
    void refreshNews() {
        if (System.currentTimeMillis() - lastNewsFetch < 15 * 60 * 1000L) return;
        lastNewsFetch = System.currentTimeMillis();
        pool.execute(() -> {
            List<List<Item>> perSource = new ArrayList<>();
            for (String[] src : Config.NEWS_FEEDS) {
                List<Item> got = null;
                for (int u = 3; u < src.length && got == null; u++) {
                    try {
                        List<Item> items = readFeed(src[u]);
                        if (!items.isEmpty()) got = items;
                        Log.i(TAG, "News " + src[0] + " (" + src[u] + "): " + items.size() + " stories");
                    } catch (Exception e) {
                        Log.w(TAG, "News feed failed " + src[0] + " (" + src[u] + "): " + e);
                    }
                }
                if (got == null) continue;
                int color;
                try { color = Color.parseColor(src[2]); } catch (RuntimeException e) { color = Ui.ACCENT; }
                Collections.sort(got, (a, b) -> Long.compare(b.published, a.published));
                List<Item> keep = new ArrayList<>();
                long stale = System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000;
                for (Item it : got) {
                    if (it.title.isEmpty()) continue;
                    if (it.published > 0 && it.published < stale) continue; // old feed, skip
                    if (it.published == 0 && got.size() > 3) continue;
                    it.source = src[0];
                    it.app = src[1];
                    it.color = color;
                    it.eyebrow = src[0];
                    keep.add(it);
                    if (keep.size() >= 3) break;
                }
                if (keep.isEmpty()) {
                    Log.i(TAG, "News " + src[0] + ": no stories from the last 3 days, left out");
                    continue;
                }
                perSource.add(keep);
            }
            // Take each source's newest story first, then each one's second, and so on.
            List<Item> mixed = new ArrayList<>();
            for (int round = 0; round < 3 && mixed.size() < MAX_NEWS; round++) {
                List<Item> layer = new ArrayList<>();
                for (List<Item> s : perSource) if (round < s.size()) layer.add(s.get(round));
                Collections.sort(layer, (a, b) -> Long.compare(b.published, a.published));
                for (Item it : layer) if (mixed.size() < MAX_NEWS) mixed.add(it);
            }
            Log.i(TAG, "News stories shown: " + mixed.size());
            main.post(() -> newsRow = replaceRow(container, newsRow, "Top news from your news apps", mixed, 0));
        });
    }

    /** Reads an RSS or Atom feed: title, link, date and picture of each story. */
    private List<Item> readFeed(String url) throws Exception {
        List<Item> out = new ArrayList<>();
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            XmlPullParser x = Xml.newPullParser();
            try { x.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); } catch (Exception ignored) {}
            x.setInput(in, null);
            Item cur = null;
            String tag = null;
            for (int e = x.getEventType(); e != XmlPullParser.END_DOCUMENT; e = x.next()) {
                if (e == XmlPullParser.START_TAG) {
                    tag = x.getName();
                    if ("entry".equals(tag) || "item".equals(tag)) {
                        cur = new Item();
                    } else if (cur != null) {
                        String u = x.getAttributeValue(null, "url");
                        String href = x.getAttributeValue(null, "href");
                        if (("media:content".equals(tag) || "media:thumbnail".equals(tag) || "enclosure".equals(tag))
                                && u != null && u.startsWith("https://") && cur.image == null) {
                            String type = x.getAttributeValue(null, "type");
                            if (type == null || type.startsWith("image")) cur.image = u;
                        } else if ("link".equals(tag) && href != null && cur.url == null && href.startsWith("http")) {
                            cur.url = href;
                        }
                    }
                } else if ((e == XmlPullParser.TEXT || e == XmlPullParser.CDSECT) && cur != null && tag != null) {
                    String t = x.getText().trim();
                    if (t.isEmpty()) continue;
                    switch (tag) {
                        case "yt:videoId": cur.videoId = t; break;
                        case "title": if (cur.title.isEmpty()) cur.title = unescape(t); break;
                        case "link": if (cur.url == null && t.startsWith("http")) cur.url = t; break;
                        case "published": case "pubDate": case "updated": case "dc:date":
                            if (cur.published == 0) cur.published = parseAnyDate(t);
                            break;
                        default: break;
                    }
                } else if (e == XmlPullParser.END_TAG) {
                    String name = x.getName();
                    if (("entry".equals(name) || "item".equals(name)) && cur != null) {
                        out.add(cur);
                        cur = null;
                    }
                    tag = null;
                }
            }
        } finally {
            c.disconnect();
        }
        return out;
    }

    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
                .replace("&#x27;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }

    private static long parseAnyDate(String s) {
        if (s.length() >= 19 && s.charAt(4) == '-' && s.charAt(10) == 'T') return parseDate(s);
        String[] patterns = {"EEE, dd MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm:ss Z",
                "EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, d MMM yyyy HH:mm:ss zzz", "dd MMM yyyy HH:mm:ss Z"};
        for (String p : patterns) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("UTC"));
                java.util.Date d = f.parse(s);
                if (d != null) return d.getTime();
            } catch (Exception ignored) {
                // try the next pattern
            }
        }
        return 0;
    }

    /** Parses "2026-12-10T21:00:13+00:00" by hand, so no date library quirks apply. */
    static long parseDate(String s) {
        try {
            if (s == null || s.length() < 19) return 0;
            java.util.Calendar c = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
            c.clear();
            c.set(Integer.parseInt(s.substring(0, 4)), Integer.parseInt(s.substring(5, 7)) - 1,
                    Integer.parseInt(s.substring(8, 10)), Integer.parseInt(s.substring(11, 13)),
                    Integer.parseInt(s.substring(14, 16)), Integer.parseInt(s.substring(17, 19)));
            long t = c.getTimeInMillis();
            int z = Math.max(s.indexOf('+', 19), s.indexOf('-', 19));
            if (z > 0 && s.length() >= z + 6) {
                int off = Integer.parseInt(s.substring(z + 1, z + 3)) * 60 + Integer.parseInt(s.substring(z + 4, z + 6));
                t -= (s.charAt(z) == '+' ? 1 : -1) * off * 60_000L;
            }
            return t;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- rows from the morning task

    /** Called with doc tv/rows: {rows:[{title, items:[{title, subtitle, app, url, image}]}]}. */
    void onTaskRows(JSONObject doc) {
        for (View v : taskRows) container.removeView(v);
        taskRows.clear();
        JSONArray rows = doc.optJSONArray("rows");
        if (rows == null) return;
        for (int r = 0; r < rows.length() && r < 4; r++) {
            JSONObject row = rows.optJSONObject(r);
            if (row == null) continue;
            JSONArray arr = row.optJSONArray("items");
            if (arr == null) continue;
            String rowTitle = row.optString("title", "For you");
            List<Item> items = new ArrayList<>();
            for (int i = 0; i < arr.length() && i < 20; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.title = o.optString("title");
                it.subtitle = o.optString("subtitle");
                it.app = o.optString("app");
                it.eyebrow = rowTitle;
                String url = o.optString("url");
                if (url.startsWith("https://")) it.url = url;
                String img = o.optString("image");
                if (img.startsWith("https://")) it.image = img;
                String vid = o.optString("videoId");
                if (validId(vid)) { it.videoId = vid; if (it.image == null) it.image = thumb(vid); }
                if (!it.title.isEmpty()) items.add(it);
            }
            View v = buildRow(rowTitle, items);
            if (v != null) {
                container.addView(v);
                taskRows.add(v);
            }
        }
    }

    // ---------------------------------------------------------------- views

    private View replaceRow(LinearLayout parent, View old, String title, List<Item> items, int position) {
        int index = old == null ? -1 : parent.indexOfChild(old);
        boolean hadFocus = old != null && old.hasFocus();
        if (old != null) parent.removeView(old);
        View row = buildRow(title, items);
        if (row == null) return null;
        if (index < 0) index = Math.min(position, parent.getChildCount());
        parent.addView(row, index);
        if (hadFocus) {
            View first = ((ViewGroup) row).findViewWithTag(ROW_TAG);
            if (first instanceof ViewGroup && ((ViewGroup) first).getChildCount() > 0) {
                ((ViewGroup) first).getChildAt(0).requestFocus();
            }
        }
        return row;
    }

    private View buildRow(String title, List<Item> items) {
        if (items.isEmpty()) return null;
        packages = null; // look installed apps up again for this row
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);

        TextView t = new TextView(activity);
        t.setText(title.toUpperCase(Locale.US));
        t.setTextColor(0xFF94A3B8);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        t.setLetterSpacing(0.1f);
        t.getPaint().setFakeBoldText(true);
        t.setPadding(0, dp(12), 0, 0);
        box.addView(t);

        HorizontalScrollView sc = new HorizontalScrollView(activity);
        sc.setHorizontalScrollBarEnabled(false);
        sc.setClipChildren(false);
        sc.setClipToPadding(false);
        sc.setPadding(0, dp(8), 0, dp(4));
        LinearLayout line = new LinearLayout(activity);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setClipChildren(false);
        line.setPadding(dp(4), 0, dp(40), 0);
        line.setTag(ROW_TAG);
        for (Item it : items) line.addView(it.source != null ? newsCard(it) : videoCard(it));
        sc.addView(line);
        box.addView(sc);
        return box;
    }

    /** A picture card: 16:9 thumbnail with a focus ring, then the title and a detail line. */
    private View videoCard(Item it) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(168), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(11));
        card.setLayoutParams(lp);
        card.setFocusable(true);
        card.setClickable(true);
        card.setClipChildren(false);
        card.setContentDescription(it.title);

        FrameLayout frame = new FrameLayout(activity);
        frame.setBackground(Ui.rounded(activity, 0xFF272F42, 7));
        frame.setClipToOutline(true);
        frame.setDuplicateParentStateEnabled(true);
        frame.setForeground(Ui.ring(activity, 7));
        frame.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(94)));
        if (it.image != null) {
            ImageView img = new ImageView(activity);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            loadImage(it.image, img);
            frame.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            TextView ph = new TextView(activity);
            ph.setText(it.app == null || it.app.isEmpty() ? it.title : it.app);
            ph.setTextColor(0xFFE2E8F0);
            ph.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            ph.setGravity(Gravity.CENTER);
            ph.getPaint().setFakeBoldText(true);
            frame.addView(ph, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        if (it.published > 0 && System.currentTimeMillis() - it.published < BADGE_WINDOW_MS) {
            TextView badge = new TextView(activity);
            badge.setText("NEW");
            badge.setTextColor(0xFF14181D);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 7);
            badge.getPaint().setFakeBoldText(true);
            badge.setBackground(Ui.rounded(activity, Ui.ACCENT, 3));
            badge.setPadding(dp(4), dp(1), dp(4), dp(1));
            FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            bp.setMargins(dp(5), dp(5), 0, 0);
            frame.addView(badge, bp);
        }
        card.addView(frame);

        TextView title = new TextView(activity);
        title.setText(it.title);
        title.setTextColor(0xFFE2E8F0);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setLineSpacing(0, 1.05f);
        title.setPadding(dp(1), dp(6), dp(1), 0);
        card.addView(title);

        String sub = it.subtitle;
        if (it.published > 0) sub = (sub.isEmpty() ? "" : sub + "  ·  ") + ago(it.published);
        if (!sub.isEmpty()) {
            TextView s = new TextView(activity);
            s.setText(sub);
            s.setTextColor(0xFF94A3B8);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);
            s.setSingleLine(true);
            s.setEllipsize(TextUtils.TruncateAt.END);
            s.setPadding(dp(1), dp(2), dp(1), 0);
            card.addView(s);
        }

        Ui.setHero(card, heroFor(it));
        Ui.focusGrow(card, 1.06f);
        card.setOnClickListener(v -> open(it));
        return card;
    }

    /** A headline card: source name in its colour, the headline, and how long ago. */
    private View newsCard(Item it) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(168), dp(94));
        lp.setMarginEnd(dp(11));
        card.setLayoutParams(lp);
        card.setFocusable(true);
        card.setClickable(true);
        card.setBackground(Ui.rounded(activity, 0xFF16202E, 7));
        card.setForeground(Ui.ring(activity, 7));
        card.setPadding(dp(9), dp(8), dp(9), dp(7));
        card.setContentDescription(it.source + ": " + it.title);

        TextView src = new TextView(activity);
        src.setText(it.source.toUpperCase(Locale.US));
        src.setTextColor(it.color);
        src.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);
        src.setLetterSpacing(0.06f);
        src.getPaint().setFakeBoldText(true);
        card.addView(src);

        TextView hd = new TextView(activity);
        hd.setText(it.title);
        hd.setTextColor(0xFFF1F5F9);
        hd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        hd.setMaxLines(3);
        hd.setEllipsize(TextUtils.TruncateAt.END);
        hd.setLineSpacing(0, 1.05f);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        hp.topMargin = dp(3);
        card.addView(hd, hp);

        TextView when = new TextView(activity);
        when.setText(it.published > 0 ? ago(it.published) : "Latest");
        when.setTextColor(0xFF94A3B8);
        when.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);
        card.addView(when);

        Ui.setHero(card, heroFor(it));
        Ui.focusGrow(card, 1.06f);
        card.setOnClickListener(v -> open(it));
        return card;
    }

    private Ui.Hero heroFor(Item it) {
        String when = it.published > 0 ? "  ·  " + ago(it.published) : "";
        if (it.source != null) {
            boolean hasApp = findPackage(it.app) != null;
            return new Ui.Hero(it.source + when, it.title, "Top story from " + it.source,
                    hasApp ? "Press OK to open the " + it.source + " app"
                            : (it.url != null ? "Press OK to read it in the browser" : ""),
                    it.image == null ? null : new String[] {it.image});
        }
        if (it.videoId != null) {
            String eyebrow = (it.eyebrow == null ? "YouTube" : it.eyebrow) + when;
            String meta = "Watch later".equals(it.eyebrow) ? "YouTube  ·  saved to watch later" : "YouTube  ·  from a channel you follow";
            return new Ui.Hero(eyebrow, it.title, meta, "Press OK to watch on YouTube", bigThumbs(it.videoId));
        }
        String app = it.app == null || it.app.isEmpty() ? "" : it.app;
        return new Ui.Hero(it.eyebrow, it.title, it.subtitle.isEmpty() ? app : it.subtitle,
                app.isEmpty() ? "" : "Press OK to open " + app,
                it.image == null ? null : new String[] {it.image});
    }

    static String ago(long t) {
        long m = (System.currentTimeMillis() - t) / 60_000L;
        if (m < 2) return "just now";
        if (m < 60) return m + " min ago";
        long h = m / 60;
        if (h < 24) return h + (h == 1 ? " hour ago" : " hours ago");
        long d = h / 24;
        return d + (d == 1 ? " day ago" : " days ago");
    }

    // ---------------------------------------------------------------- opening things

    private void open(Item it) {
        if (it.videoId != null) {
            Uri u = Uri.parse("https://www.youtube.com/watch?v=" + it.videoId);
            if (start(new Intent(Intent.ACTION_VIEW, u).setPackage(YOUTUBE_PKG))) return;
            if (start(new Intent(Intent.ACTION_VIEW, u))) return;
            launchApp("YouTube");
            return;
        }
        String pkg = it.app == null || it.app.isEmpty() ? null : findPackage(it.app);
        if (it.source != null) {
            if (pkg != null) { launchApp(it.app); return; }
            if (it.url != null) start(new Intent(Intent.ACTION_VIEW, Uri.parse(it.url)));
            return;
        }
        if (it.url != null && pkg != null
                && start(new Intent(Intent.ACTION_VIEW, Uri.parse(it.url)).setPackage(pkg))) return;
        if (pkg != null) launchApp(it.app);
    }

    private void launchApp(String name) {
        String pkg = findPackage(name);
        if (pkg == null) return;
        Intent i = activity.getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = activity.getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) start(i);
    }

    /** Finds an installed TV app by its name, e.g. "Fox News"; null if it isn't on the TV. */
    private String findPackage(String name) {
        if (name == null || name.isEmpty()) return null;
        if (packages == null) {
            packages = new HashMap<>();
            PackageManager pm = activity.getPackageManager();
            for (ResolveInfo r : pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER), 0)) {
                packages.put(String.valueOf(r.loadLabel(pm)).toLowerCase(Locale.US), r.activityInfo.packageName);
            }
        }
        String w = name.toLowerCase(Locale.US);
        if (packages.containsKey(w)) return packages.get(w);
        for (Map.Entry<String, String> e : packages.entrySet()) {
            String k = e.getKey();
            if (k.startsWith(w + " ") || k.startsWith(w + ":") || k.endsWith(" " + w) || k.contains(" " + w + " ")) return e.getValue();
        }
        return null;
    }

    private boolean start(Intent i) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- images

    private void loadImage(String url, ImageView into) {
        Bitmap cached = images.get(url);
        if (cached != null) { into.setImageBitmap(cached); return; }
        into.setTag(url);
        pool.execute(() -> {
            Bitmap b = download(url);
            if (b == null) return;
            images.put(url, b);
            main.post(() -> { if (url.equals(into.getTag())) into.setImageBitmap(b); });
        });
    }

    /** Loads the first of [urls] that works, for the big preview picture. Calls back on the main thread. */
    void loadBackdrop(String[] urls, BitmapCallback cb) {
        for (String u : urls) {
            Bitmap cached = backdrops.get(u);
            if (cached != null) { cb.done(cached); return; }
            if (!missing.contains(u)) break;
        }
        pool.execute(() -> {
            for (String u : urls) {
                if (missing.contains(u)) continue;
                Bitmap b = download(u);
                if (b != null) {
                    backdrops.put(u, b);
                    main.post(() -> cb.done(b));
                    return;
                }
                missing.add(u);
            }
            main.post(() -> cb.done(null));
        });
    }

    private Bitmap download(String url) {
        try {
            HttpURLConnection c = open(url);
            try (InputStream in = c.getInputStream()) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeStream(in, null, o);
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            Log.w(TAG, "Image failed: " + url + " " + e);
            return null;
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; AFTDEC012E) MorningBriefTV/2.0");
        return c;
    }

    private int dp(int v) { return Ui.dp(activity, v); }
}
