package com.morningbrief.tv;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.widget.EditText;
import android.view.inputmethod.EditorInfo;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.TextView;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The one screen of the app: asks "Ready for your brief?", then shows the brief page
 * and reads it aloud. Also handles the one-time Claude sign-in.
 */
public class BriefActivity extends Activity {

    static final String EXTRA_AUTO = "auto";
    static final String EXTRA_ACTION = "action";
    private static final String TAG = "MorningBrief";
    private static final String TOPICS_READY = "__topics_ready__";
    private static final String SHERPA = "org.woheller69.ttsengine";
    private static final String RHVOICE = "com.github.olga_yakovleva.rhvoice.android";

    private enum Mode { PROMPT, READING, SIGN_IN }

    /**
     * Injected into every frame of the page, including the frame that holds the brief itself.
     * It sends the visible text back to the app a few times while the page finishes drawing.
     */
    private static final String TEXT_GRABBER_JS =
            "(function(){"
            + "if (typeof BriefBridge === 'undefined') return;"
            + "function send(){try{"
            + "var t = document.body ? document.body.innerText : '';"
            + "var p = document.getElementById('mb-topics'); if (p && t) t = t.replace(p.innerText, '');"
            + "if (t && t.trim().length > 40) BriefBridge.postMessage(t);"
            + "}catch(e){}}"
            + "[2000,5000,9000,14000].forEach(function(ms){setTimeout(send, ms);});"
            + "})();";

    private final Handler handler = new Handler(Looper.getMainLooper());

    private WebView web;
    private View promptPanel;
    private TextView status;
    private Button btnRead;

    private Mode mode = Mode.PROMPT;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean speakWhenLoaded;
    private boolean pageHandled;

    // Claude voice (played by the page) and its fallback to the TV's own voice.
    private JavaScriptReplyProxy speakProxy;
    private String scriptText;
    private boolean cloudStarted;
    private boolean cloudSpeaking;
    private boolean cloudPaused;
    private boolean cloudBegun;
    private boolean playFocused;
    private boolean fallbackUsed;
    private int tabsSent;

    private String bestText = "";
    private List<String> chunks;
    private int chunkIndex;
    private boolean speaking;
    private boolean spokeAnything;
    private String pendingCommand;
    private int lastTtsError;

    private final Runnable collectAndSpeak = this::collectAndSpeak;
    private final Runnable fallbackWatchdog = () -> {
        if (mode == Mode.READING && speakWhenLoaded && !cloudStarted) {
            Log.i(TAG, "Claude voice didn't start; using the TV voice");
            fallbackSpeak();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_brief);

        web = findViewById(R.id.web);
        promptPanel = findViewById(R.id.prompt_panel);
        status = findViewById(R.id.status);
        btnRead = findViewById(R.id.btn_read);
        Button btnShow = findViewById(R.id.btn_show);
        Button btnLater = findViewById(R.id.btn_later);
        Button btnSignIn = findViewById(R.id.btn_sign_in);

        btnRead.setOnClickListener(v -> startBrief(true));
        btnShow.setOnClickListener(v -> startBrief(false));
        btnLater.setOnClickListener(v -> finish());
        btnSignIn.setOnClickListener(v -> startSignIn());
        Button btnTopics = findViewById(R.id.btn_topics);
        btnTopics.setOnClickListener(v -> askForTopicChange());

        setUpWebView();
        setUpSpeech();
        handleLaunch(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunch(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        WakeService.start(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (tts != null) tts.shutdown();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- screens

    private void handleLaunch(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_AUTO, false)) {
            Prefs.markPrompted(this);
        }
        String action = intent == null ? null : intent.getStringExtra(EXTRA_ACTION);
        if (intent != null) intent.removeExtra(EXTRA_ACTION);
        if ("read".equals(action)) {
            startBrief(true);
        } else if ("show".equals(action)) {
            startBrief(false);
        } else if ("topics".equals(action)) {
            showPrompt();
            askForTopicChange();
        } else {
            showPrompt();
        }
    }

    private void showPrompt() {
        stopSpeaking();
        stopCloud();
        handler.removeCallbacks(collectAndSpeak);
        handler.removeCallbacks(fallbackWatchdog);
        mode = Mode.PROMPT;
        web.setVisibility(View.GONE);
        web.stopLoading();
        promptPanel.setVisibility(View.VISIBLE);
        setStatus("");
        btnRead.requestFocus();
    }

    private void startBrief(boolean speak) {
        mode = Mode.READING;
        speakWhenLoaded = speak;
        pageHandled = false;
        bestText = "";
        chunks = null;
        speakProxy = null;
        scriptText = null;
        cloudStarted = cloudSpeaking = cloudPaused = cloudBegun = playFocused = fallbackUsed = false;
        tabsSent = 0;
        promptPanel.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.requestFocus();
        setStatus(R.string.status_loading);
        web.loadUrl(Config.BRIEF_URL);
    }

    /** Lets you type (or dictate with the TV keyboard's mic) a change such as "more business news". */
    private void askForTopicChange() {
        EditText field = new EditText(this);
        field.setHint(R.string.topics_hint);
        field.setSingleLine(true);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        field.setPadding(pad, pad / 2, pad, pad / 2);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.topics_title)
                .setMessage(R.string.topics_message)
                .setView(field)
                .setPositiveButton(R.string.topics_save, (d, w) -> sendTopicChange(field.getText().toString()))
                .setNegativeButton(R.string.topics_cancel, null)
                .create();
        field.setOnEditorActionListener((v, actionId, e) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                dialog.dismiss();
                sendTopicChange(field.getText().toString());
                return true;
            }
            return false;
        });
        dialog.show();
        field.requestFocus();
    }

    /** Opens the brief page; once its topics panel says it's ready, the change is handed to it. */
    private void sendTopicChange(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return;
        pendingCommand = t.length() > 200 ? t.substring(0, 200) : t;
        startBrief(false);
        setStatus(R.string.status_topic_saving);
        handler.postDelayed(() -> {
            if (pendingCommand != null) {
                pendingCommand = null;
                setStatus(R.string.status_topic_failed);
            }
        }, 45000);
    }

    private void startSignIn() {
        mode = Mode.SIGN_IN;
        promptPanel.setVisibility(View.GONE);
        web.setVisibility(View.VISIBLE);
        web.requestFocus();
        setStatus(R.string.status_sign_in);
        web.loadUrl(Config.LOGIN_URL);
    }

    private void setStatus(int resId) {
        status.setText(resId);
        status.setVisibility(View.VISIBLE);
    }

    private void setStatus(String text) {
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- web page

    @SuppressLint("SetJavaScriptEnabled")
    private void setUpWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(web, true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                onPageLoaded(url);
            }
        });

        // The brief sits inside a frame from a different site than claude.ai, so the
        // app listens to every frame and keeps the longest text it receives.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "BriefBridge", Collections.singleton("*"),
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        String data = message.getData();
                        if (TOPICS_READY.equals(data)) {
                            if (pendingCommand != null) {
                                Log.i(TAG, "Sending topic change to the page");
                                replyProxy.postMessage("cmd:" + pendingCommand);
                                pendingCommand = null;
                                setStatus(R.string.status_topic_saved);
                            }
                            return;
                        }
                        if (data != null && data.startsWith("__")) {
                            onPageSignal(data, replyProxy);
                            return;
                        }
                        if (data != null && data.length() > bestText.length()) bestText = data;
                    });
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(web, TEXT_GRABBER_JS,
                        Collections.singleton("*"));
            }
        }
    }

    private void onPageLoaded(String url) {
        if (mode != Mode.READING || pageHandled || url == null || "about:blank".equals(url)) return;
        pageHandled = true;
        CookieManager.getInstance().flush();

        if (url.contains("/login") || url.contains("/signin")) {
            speakWhenLoaded = false;
            setStatus(R.string.status_need_sign_in);
            return;
        }
        if (speakWhenLoaded) {
            setStatus(R.string.status_preparing);
            handler.postDelayed(fallbackWatchdog, Config.CLOUD_VOICE_WAIT_MS);
        } else if (pendingCommand == null) {
            setStatus(R.string.status_shown);
        }
    }

    /** Messages from the page's Play button script (speak.js). */
    private void onPageSignal(String data, JavaScriptReplyProxy proxy) {
        Log.i(TAG, "Page says " + (data.length() > 40 ? data.substring(0, 40) + "…" : data));
        if (data.startsWith("__script__:")) {
            scriptText = data.substring("__script__:".length());
        } else if (data.equals("__speak_ready__")) {
            speakProxy = proxy;
            if (mode == Mode.READING && speakWhenLoaded && !cloudBegun && !fallbackUsed) beginCloudPlay();
        } else if (data.equals("__play_focused__")) {
            playFocused = true;
        } else if (data.equals("__speak_started__")) {
            cloudStarted = true;
            cloudSpeaking = true;
            cloudPaused = false;
            handler.removeCallbacks(fallbackWatchdog);
            setStatus(R.string.status_reading);
        } else if (data.equals("__speak_done__")) {
            cloudSpeaking = false;
            setStatus(R.string.status_done);
        } else if (data.startsWith("__speak_failed__") || data.equals("__script_missing__")) {
            if (mode == Mode.READING && speakWhenLoaded && !cloudStarted) fallbackSpeak();
        }
    }

    /**
     * Claude's voice only starts after a key press inside the page, so move focus to the
     * page's Play button (asking the page first, then with Tab presses) and press Enter.
     */
    private void beginCloudPlay() {
        cloudBegun = true;
        playFocused = false;
        tabsSent = 0;
        web.requestFocus();
        try { speakProxy.postMessage("focus-play"); } catch (RuntimeException ignored) {}
        handler.postDelayed(this::stepToPlayButton, 400);
    }

    private void stepToPlayButton() {
        if (mode != Mode.READING || cloudStarted || fallbackUsed) return;
        if (playFocused) {
            Log.i(TAG, "Play button focused after " + tabsSent + " tabs; pressing it");
            sendKey(KeyEvent.KEYCODE_ENTER);
            return;
        }
        if (tabsSent >= 60) {
            Log.w(TAG, "Couldn't reach the Play button");
            fallbackSpeak();
            return;
        }
        tabsSent++;
        sendKey(KeyEvent.KEYCODE_TAB);
        handler.postDelayed(this::stepToPlayButton, 150);
    }

    private void sendKey(int code) {
        long now = android.os.SystemClock.uptimeMillis();
        web.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
        web.dispatchKeyEvent(new KeyEvent(now, now + 50, KeyEvent.ACTION_UP, code, 0));
    }

    private void stopCloud() {
        if (speakProxy != null && (cloudSpeaking || cloudPaused)) {
            try { speakProxy.postMessage("stop"); } catch (RuntimeException ignored) {}
        }
        cloudSpeaking = false;
        cloudPaused = false;
    }

    /** The TV's own voice reads the spoken script, or the page text if there is no script. */
    private void fallbackSpeak() {
        if (fallbackUsed) return;
        fallbackUsed = true;
        handler.removeCallbacks(fallbackWatchdog);
        if (scriptText != null && scriptText.trim().length() > 40) {
            speakText(scriptText, false);
        } else {
            collectAndSpeak();
        }
    }

    private void collectAndSpeak() {
        if (mode != Mode.READING || !speakWhenLoaded) return;
        if (bestText.trim().length() > 40) {
            speakText(bestText);
            return;
        }
        // Fallback for older TVs: read whatever text the main page has.
        web.evaluateJavascript("(function(){return document.body ? document.body.innerText : '';})()",
                value -> speakText(unquote(value)));
    }

    private static String unquote(String jsValue) {
        if (jsValue == null || "null".equals(jsValue)) return "";
        try {
            return new JSONArray("[" + jsValue + "]").getString(0);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- speech

    private final java.util.Set<String> triedEngines = new java.util.HashSet<>();

    private void setUpSpeech() {
        startEngine(pickEngine());
    }

    /** Starts a speech engine; if it fails, moves on to the next one so the brief is never silent. */
    private void startEngine(String engine) {
        if (engine != null) triedEngines.add(engine);
        Log.i(TAG, "Using speech engine: " + (engine == null ? "TV default" : engine));
        TextToSpeech.OnInitListener onInit = result -> {
            ttsReady = result == TextToSpeech.SUCCESS;
            Log.i(TAG, "TTS init result=" + result + " for " + engine);
            if (!ttsReady) {
                String next = nextEngine();
                if (next != null) {
                    try { tts.shutdown(); } catch (RuntimeException ignored) {}
                    startEngine(next);
                }
                return;
            }
            chooseVoice();
            tts.setSpeechRate(Prefs.speechRate(this));
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                    Log.i(TAG, "TTS start " + id);
                    runOnUiThread(() -> spokeAnything = true);
                }

                @Override
                public void onDone(String id) {
                    Log.i(TAG, "TTS done " + id);
                    runOnUiThread(() -> onChunkDone(id));
                }

                @Override
                public void onError(String id) {
                    Log.w(TAG, "TTS error " + id);
                    runOnUiThread(() -> onChunkDone(id));
                }

                @Override
                public void onError(String id, int errorCode) {
                    Log.w(TAG, "TTS error " + id + " code=" + errorCode);
                    runOnUiThread(() -> {
                        lastTtsError = errorCode;
                        onChunkDone(id);
                    });
                }
            });
        };
        tts = engine == null ? new TextToSpeech(this, onInit) : new TextToSpeech(this, onInit, engine);
    }

    /** Next engine to try after a failure: SherpaTTS, then any other, then Pico. */
    private String nextEngine() {
        if (!triedEngines.contains(RHVOICE) && engineResolves(RHVOICE)) return RHVOICE;
        if (!triedEngines.contains(SHERPA) && engineResolves(SHERPA)) return SHERPA;
        String pico = null;
        try {
            for (ResolveInfo r : getPackageManager().queryIntentServices(
                    new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)) {
                String pkg = r.serviceInfo.packageName;
                if (pkg.startsWith("com.ivona") || triedEngines.contains(pkg)) continue;
                if (pkg.equals("com.svox.pico")) { pico = pkg; continue; }
                return pkg;
            }
        } catch (RuntimeException ignored) {}
        return pico;
    }

    /**
     * The TV's own engine (IVONA) has no voices for other apps, so prefer any other
     * installed engine, such as SherpaTTS.
     */
    private String pickEngine() {
        // 1. The engine chosen as the TV's default, unless it's Amazon's voiceless one.
        try {
            String def = android.provider.Settings.Secure.getString(getContentResolver(), "tts_default_synth");
            Log.i(TAG, "TV default speech engine: " + def);
            if (def != null && !def.isEmpty() && !def.startsWith("com.ivona") && engineResolves(def)) return def;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the default engine", e);
        }
        // 2. RHVoice, then SherpaTTS, by name.
        if (engineResolves(RHVOICE)) return RHVOICE;
        if (engineResolves(SHERPA)) return SHERPA;
        // 3. Anything else except Amazon's engine and the old Pico voice, then Pico as a last resort.
        String pico = null;
        try {
            List<ResolveInfo> found = getPackageManager().queryIntentServices(
                    new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0);
            for (ResolveInfo r : found) {
                String pkg = r.serviceInfo.packageName;
                Log.i(TAG, "Installed speech engine: " + pkg);
                if (pkg.startsWith("com.ivona")) continue;
                if (pkg.equals("com.svox.pico")) { pico = pkg; continue; }
                return pkg;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not list speech engines", e);
        }
        return pico;
    }

    private boolean engineResolves(String pkg) {
        try {
            Intent i = new Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(pkg);
            boolean ok = !getPackageManager().queryIntentServices(i, 0).isEmpty();
            Log.i(TAG, "Speech engine " + pkg + (ok ? " is available" : " is NOT available"));
            return ok;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Fire TV's voice engine rejects requests for a language it has no voice for, and then
     * finishes without speaking. So list what the TV really has and pick an installed English voice.
     */
    private void chooseVoice() {
        Voice chosen = null;
        try {
            Voice def = tts.getDefaultVoice();
            Log.i(TAG, "Default voice: " + describe(def));
            Set<Voice> voices = tts.getVoices();
            if (voices != null) {
                for (Voice v : voices) Log.i(TAG, "Available voice: " + describe(v));
            }
            if (usable(def)) {
                chosen = def;
            } else if (voices != null) {
                for (Voice v : voices) {
                    if (usable(v) && "US".equals(v.getLocale().getCountry())) { chosen = v; break; }
                }
                if (chosen == null) {
                    for (Voice v : voices) {
                        if (usable(v)) { chosen = v; break; }
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not list voices", e);
        }

        if (chosen != null) {
            int r = tts.setVoice(chosen);
            Log.i(TAG, "setVoice(" + chosen.getName() + ") result=" + r);
        } else {
            for (Locale loc : new Locale[] {Locale.US, Locale.UK, Locale.ENGLISH}) {
                int r = tts.setLanguage(loc);
                Log.i(TAG, "setLanguage(" + loc + ") result=" + r);
                if (r >= TextToSpeech.LANG_AVAILABLE) break;
            }
        }
    }

    private static boolean usable(Voice v) {
        if (v == null || v.getLocale() == null) return false;
        if (!"en".equals(v.getLocale().getLanguage())) return false;
        if (v.isNetworkConnectionRequired()) return false;
        Set<String> f = v.getFeatures();
        return f == null || !f.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
    }

    private static String describe(Voice v) {
        if (v == null) return "none";
        return v.getName() + " " + v.getLocale() + " network=" + v.isNetworkConnectionRequired()
                + " features=" + v.getFeatures();
    }

    private void speakText(String text) {
        speakText(text, true);
    }

    private void speakText(String text, boolean withIntro) {
        if (mode != Mode.READING) return;
        if (!ttsReady) {
            setStatus(R.string.status_no_tts);
            return;
        }
        String clean = text.replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                .replaceAll("\\n\\s*\\n+", "\n")
                .trim();
        if (clean.length() < 40) {
            setStatus(R.string.status_no_text);
            return;
        }
        int max = Math.min(3000, TextToSpeech.getMaxSpeechInputLength() - 100);
        chunks = new ArrayList<>();
        if (withIntro) chunks.add(getString(R.string.speech_intro));
        chunks.addAll(split(clean, max));
        Log.i(TAG, "Speaking " + clean.length() + " chars in " + chunks.size() + " pieces");
        spokeAnything = false;
        lastTtsError = 0;
        speakFrom(0);
    }

    private void speakFrom(int index) {
        if (chunks == null || index >= chunks.size()) return;
        tts.stop();
        speaking = true;
        chunkIndex = index;
        Bundle params = new Bundle();
        params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
        for (int i = index; i < chunks.size(); i++) {
            int r = tts.speak(chunks.get(i), TextToSpeech.QUEUE_ADD, params, "c" + i);
            if (r != TextToSpeech.SUCCESS) Log.w(TAG, "speak() refused piece " + i + " result=" + r);
        }
        setStatus(R.string.status_reading);
    }

    private void onChunkDone(String id) {
        if (!speaking || id == null || !id.startsWith("c")) return;
        try {
            chunkIndex = Integer.parseInt(id.substring(1)) + 1;
        } catch (NumberFormatException ignored) {
            return;
        }
        if (chunks != null && chunkIndex >= chunks.size()) {
            speaking = false;
            if (spokeAnything) {
                setStatus(R.string.status_done);
            } else {
                Log.w(TAG, "Voice engine finished without speaking, last error=" + lastTtsError);
                setStatus(getString(R.string.status_voice_failed, lastTtsError));
            }
        }
    }

    private void pauseSpeaking() {
        speaking = false;
        if (tts != null) tts.stop();
        setStatus(R.string.status_paused);
    }

    private void stopSpeaking() {
        speaking = false;
        if (tts != null) tts.stop();
    }

    /** Splits text into pieces no longer than max, preferring line and sentence breaks. */
    private static List<String> split(String text, int max) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : text.split("\n")) {
            String piece = line.trim();
            if (piece.isEmpty()) continue;
            while (piece.length() > max) {
                int cut = piece.lastIndexOf(". ", max);
                if (cut < max / 2) cut = piece.lastIndexOf(' ', max);
                if (cut <= 0) cut = max;
                flush(out, cur);
                out.add(piece.substring(0, cut + 1).trim());
                piece = piece.substring(Math.min(cut + 1, piece.length())).trim();
            }
            if (cur.length() + piece.length() + 2 > max) flush(out, cur);
            if (cur.length() > 0) {
                // Headings and list items often lack punctuation; add a pause between lines.
                char last = cur.charAt(cur.length() - 1);
                cur.append(".!?:;".indexOf(last) >= 0 ? "\n" : ".\n");
            }
            cur.append(piece);
        }
        flush(out, cur);
        return out;
    }

    private static void flush(List<String> out, StringBuilder cur) {
        if (cur.length() > 0) {
            out.add(cur.toString());
            cur.setLength(0);
        }
    }

    // ---------------------------------------------------------------- remote

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean playPause = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE;
        if (mode == Mode.READING && cloudStarted && speakProxy != null && playPause) {
            try {
                speakProxy.postMessage(cloudPaused ? "resume" : "pause");
            } catch (RuntimeException ignored) {}
            cloudPaused = !cloudPaused;
            setStatus(cloudPaused ? R.string.status_paused : R.string.status_reading);
            return true;
        }
        if (mode == Mode.READING && chunks != null
                && (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE)) {
            if (speaking) {
                pauseSpeaking();
            } else {
                speakFrom(Math.min(chunkIndex, chunks.size() - 1));
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (mode == Mode.SIGN_IN) {
            // Save the sign-in so the brief page opens without asking again.
            CookieManager.getInstance().flush();
            showPrompt();
            return;
        }
        if (mode == Mode.READING) {
            stopCloud();
            stopSpeaking();
            finish();
            return;
        }
        super.onBackPressed();
    }
}
