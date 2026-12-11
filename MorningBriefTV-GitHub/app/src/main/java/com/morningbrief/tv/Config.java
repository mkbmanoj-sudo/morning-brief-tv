package com.morningbrief.tv;

/** Settings you may want to change. Rebuild and reinstall after editing. */
final class Config {
    private Config() {}

    /** Your "Morning brief" page. */
    static final String BRIEF_URL = "https://claude.ai/artifact/5e2nGdm3eJUFmKmZf2KokR";

    /** Claude sign-in page, used once so the TV can open your private page. */
    static final String LOGIN_URL = "https://claude.ai/login";

    /** The prompt only appears on its own between these hours (24-hour clock, TV's local time). */
    static final int MORNING_START_HOUR = 4;
    static final int MORNING_END_HOUR = 12;

    /** Wait after the TV wakes before coming to the front, so the home screen has finished loading. */
    static final long LAUNCH_DELAY_MS = 3000;

    /** Time allowed for the page to finish drawing before its text is read. */
    static final long READ_DELAY_MS = 10000;

    /** How long to wait for Claude's voice to start before the TV's own voice reads instead. */
    static final long CLOUD_VOICE_WAIT_MS = 30000;

    /** Amazon's own home screen app on this TV. */
    static final String AMAZON_LAUNCHER = "com.amazon.tv.launcher";

    /** Apps shown on the home screen, matched by their name on the TV. Changeable from the brief page. */
    static final String[] FAVORITE_APPS = {
            "Hulu", "Sling", "Netflix", "Prime Video", "Max", "HBO Max", "Disney+", "YouTube"};

    /**
     * News rows: {name on screen, app name on the TV, colour, feed addresses to try in order}.
     * Each feed is a public RSS headline feed. A source whose feeds all fail is simply left out.
     */
    static final String[][] NEWS_FEEDS = {
            {"CNN", "CNN", "#F87171",
                    "https://rss.cnn.com/rss/cnn_topstories.rss", "http://rss.cnn.com/rss/cnn_topstories.rss",
                    "https://rss.cnn.com/rss/cnn_latest.rss"},
            {"Fox News", "Fox News", "#93C5FD",
                    "https://moxie.foxnews.com/google-publisher/latest.xml"},
            {"Bloomberg", "Bloomberg", "#C4B5FD",
                    "https://feeds.bloomberg.com/markets/news.rss", "https://feeds.bloomberg.com/politics/news.rss"},
            {"CNBC", "CNBC", "#FCD34D",
                    "https://www.cnbc.com/id/100003114/device/rss/rss.html",
                    "https://search.cnbc.com/rs/search/combinedcms/view.xml?partnerId=wrss01&id=100003114"},
            {"Newsmax", "Newsmax", "#FCA5A5",
                    "https://www.newsmax.com/rss/Newsfront/16/", "https://www.newsmax.com/rss/US/18/"},
    };

    /**
     * Where the cloud build publishes the app (ends with "/"). Empty turns self-updating off.
     * The home screen checks here once an hour and offers newer versions.
     */
    static final String UPDATE_URL = "";

    /** 1.0 is normal speaking speed (TV voice only). */
    static final float SPEECH_RATE = 0.95f;
}
