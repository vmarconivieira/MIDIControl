package com.p61x.keyboard;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight Study Mode controller for Android:
 * - Rich YouTube search + autocomplete without API keys.
 * - Single on-demand mini WebView running m.youtube.com/watch (eliminates Embed Error 150/153).
 * - Freed completely when stopped or disabled (0 MB overhead during live stage use).
 */
public final class P61xStudyHelper {
    private static final String TAG = "P61xStudy";
    private static final ExecutorService EXEC = Executors.newCachedThreadPool();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private static final Pattern YT_URL_ID = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|embed/|shorts/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
    );
    private static final Pattern YT_RAW_ID = Pattern.compile("^[A-Za-z0-9_-]{11}$");

    private static volatile WebView ytWebView;
    private static volatile WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static volatile WeakReference<WebView> mainWebViewRef = new WeakReference<>(null);
    private static volatile boolean studyEnabled = false;
    private static volatile String currentVideoId = "";
    private static volatile double targetVolume = 0.70;
    private static volatile boolean targetMuted = false;
    private static volatile boolean wantPlay = true;
    private static volatile boolean loopEnabled = false;
    private static volatile boolean videoVisible = false;
    private static volatile double fracX = 0, fracY = 0, fracW = 0, fracH = 0;

    private static final Runnable POLL_RUNNABLE = new Runnable() {
        @Override
        public void run() {
            final WebView yw = ytWebView;
            if (!studyEnabled || yw == null || currentVideoId.isEmpty()) {
                return;
            }
            pollPlayerTick(yw);
            MAIN.postDelayed(this, 650);
        }
    };

    private P61xStudyHelper() {}

    private static WebView findOtherWebView(View v, WebView skip) {
        if (v == null || v == skip) return null;
        if (v instanceof WebView) return (WebView) v;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                WebView w = findOtherWebView(vg.getChildAt(i), skip);
                if (w != null) return w;
            }
        }
        return null;
    }

    private static WebView resolveMainWebViewOnUi(Activity activity) {
        if (activity == null) return null;
        WebView cached = mainWebViewRef.get();
        if (cached != null && cached != ytWebView && cached.getParent() != null) {
            return cached;
        }
        View root = activity.findViewById(android.R.id.content);
        WebView found = findOtherWebView(root, ytWebView);
        if (found != null) {
            mainWebViewRef = new WeakReference<>(found);
        }
        return found;
    }

    public static String setStudyModeEnabled(final Activity activity, boolean enabled) {
        activityRef = new WeakReference<>(activity);
        studyEnabled = enabled;
        JSONObject out = new JSONObject();
        try {
            if (!enabled) {
                destroyPlayerOnUi();
            } else if (activity != null) {
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            WebView mw = resolveMainWebViewOnUi(activity);
                            if (mw != null) {
                                mw.getSettings().setMediaPlaybackRequiresUserGesture(false);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }
            out.put("ok", true);
            out.put("enabled", enabled);
            out.put("engine", "native_webview");
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getMessage());
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    public static void stopServer() {
        studyEnabled = false;
        destroyPlayerOnUi();
    }

    public static void loadVideo(final Activity activity, final String videoId) {
        if (activity == null || videoId == null || videoId.trim().isEmpty()) return;
        activityRef = new WeakReference<>(activity);
        studyEnabled = true;
        currentVideoId = videoId.trim();
        wantPlay = true;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView mw = resolveMainWebViewOnUi(activity);
                    ensureYtWebView(activity, mw);
                    applyLayoutNow(mw);
                    emitPlayerState("loading", 0, 0);
                    ytWebView.loadUrl("https://m.youtube.com/watch?v=" + URLEncoder.encode(currentVideoId, "UTF-8"));
                    MAIN.removeCallbacks(POLL_RUNNABLE);
                    MAIN.postDelayed(POLL_RUNNABLE, 900);
                } catch (Throwable t) {
                    Log.w(TAG, "loadVideo failed", t);
                }
            }
        });
    }

    public static void control(final Activity activity, final String cmd, final double val) {
        if (cmd == null) return;
        activityRef = new WeakReference<>(activity);
        if ("stop".equals(cmd)) {
            destroyPlayerOnUi();
            emitPlayerState("stopped", 0, 0);
            return;
        }
        if ("setVolume".equals(cmd)) {
            targetVolume = Math.max(0.0, Math.min(1.0, val / 100.0));
        } else if ("setMuted".equals(cmd)) {
            targetMuted = val > 0.5;
        } else if ("play".equals(cmd)) {
            wantPlay = true;
        } else if ("pause".equals(cmd)) {
            wantPlay = false;
        } else if ("setLoop".equals(cmd)) {
            loopEnabled = val > 0.5;
        }
        final WebView yw = ytWebView;
        if (yw == null || activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    String js = null;
                    if ("play".equals(cmd)) {
                        js = "(() => { const v=document.querySelector('video'); if(v){ v.play().catch(()=>{}); } })()";
                    } else if ("pause".equals(cmd)) {
                        js = "(() => { const v=document.querySelector('video'); if(v) v.pause(); })()";
                    } else if ("setVolume".equals(cmd) || "setMuted".equals(cmd)) {
                        js = String.format(Locale.US,
                                "(() => { const v=document.querySelector('video'); if(v){ const m=%s; if(!m && v.muted){ const b=document.querySelector('button.ytp-unmute'); if(b)b.click(); } v.muted=m; v.volume=m?0:%.3f; } })()",
                                targetMuted ? "true" : "false", targetVolume);
                    } else if ("seekBy".equals(cmd)) {
                        js = String.format(Locale.US,
                                "(() => { const v=document.querySelector('video'); if(v && !isNaN(v.duration)){ v.currentTime=Math.max(0, Math.min(v.duration-0.5, v.currentTime+(%.2f))); } })()",
                                val);
                    } else if ("seekTo".equals(cmd)) {
                        js = String.format(Locale.US,
                                "(() => { const v=document.querySelector('video'); if(v && !isNaN(v.duration)){ v.currentTime=Math.max(0, Math.min(v.duration-0.5, %.2f)); } })()",
                                val);
                    }
                    if (js != null) yw.evaluateJavascript(js, null);
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void setVideoLayout(
            final Activity activity,
            final boolean visible, final double x, final double y, final double w, final double h) {
        videoVisible = visible;
        fracX = x;
        fracY = y;
        fracW = w;
        fracH = h;
        activityRef = new WeakReference<>(activity);
        if (activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                applyLayoutNow(resolveMainWebViewOnUi(activity));
            }
        });
    }

    private static void ensureYtWebView(final Activity activity, final WebView mainWebView) {
        if (ytWebView != null) return;
        WebView yw = new WebView(activity);
        yw.setBackgroundColor(Color.BLACK);
        WebSettings ws = yw.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setUserAgentString(MOBILE_UA);
        yw.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
                return !(u.startsWith("https://") || u.startsWith("http://"));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pollPlayerTick(view);
            }
        });
        ViewGroup host = null;
        if (mainWebView != null && mainWebView.getParent() instanceof ViewGroup) {
            host = (ViewGroup) mainWebView.getParent();
        } else {
            View root = activity.findViewById(android.R.id.content);
            if (root instanceof ViewGroup) host = (ViewGroup) root;
        }
        if (host != null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(4, 4);
            host.addView(yw, 0, lp);
            if (mainWebView != null) mainWebView.bringToFront();
        }
        ytWebView = yw;
    }

    private static void applyLayoutNow(WebView mainWebView) {
        WebView yw = ytWebView;
        if (yw == null) return;
        ViewGroup.LayoutParams rawLp = yw.getLayoutParams();
        if (!(rawLp instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
        if (videoVisible && mainWebView != null && fracW > 0.02 && fracH > 0.02) {
            int mw = Math.max(1, mainWebView.getWidth());
            int mh = Math.max(1, mainWebView.getHeight());
            lp.width = Math.max(120, (int) Math.round(fracW * mw));
            lp.height = Math.max(80, (int) Math.round(fracH * mh));
            lp.leftMargin = Math.max(0, (int) Math.round(fracX * mw));
            lp.topMargin = Math.max(0, (int) Math.round(fracY * mh));
            yw.setLayoutParams(lp);
            yw.bringToFront();
        } else {
            lp.width = 4;
            lp.height = 4;
            lp.leftMargin = 0;
            lp.topMargin = 0;
            yw.setLayoutParams(lp);
            if (mainWebView != null) mainWebView.bringToFront();
        }
    }

    private static void destroyPlayerOnUi() {
        MAIN.removeCallbacks(POLL_RUNNABLE);
        currentVideoId = "";
        wantPlay = false;
        Activity act = activityRef.get();
        Runnable cleanup = new Runnable() {
            @Override
            public void run() {
                WebView yw = ytWebView;
                ytWebView = null;
                if (yw != null) {
                    try { yw.loadUrl("about:blank"); } catch (Throwable ignored) {}
                    try {
                        ViewParent p = yw.getParent();
                        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(yw);
                    } catch (Throwable ignored) {}
                    try { yw.destroy(); } catch (Throwable ignored) {}
                }
            }
        };
        if (act != null && Looper.myLooper() != Looper.getMainLooper()) {
            act.runOnUiThread(cleanup);
        } else {
            cleanup.run();
        }
    }

    private static void pollPlayerTick(WebView yw) {
        if (yw == null) return;
        String js = String.format(Locale.US,
                "(() => {"
                + "if(!document.getElementById('p61xCleanCss')){"
                + "const st=document.createElement('style');st.id='p61xCleanCss';"
                + "st.textContent='ytm-mobile-topbar-renderer,.watch-below-the-player,ytm-single-column-watch-next-results-renderer,#header-bar,ytm-engagement-panel-section-list-renderer{display:none!important}body,ytm-watch{overflow:hidden!important;background:#000!important}.player-container,#player-container-id,.html5-video-player,video.html5-main-video{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;max-height:100vh!important;left:0!important;top:0!important;z-index:9999!important}button.ytp-unmute{display:none!important}';"
                + "(document.head||document.documentElement).appendChild(st);}"
                + "const v=document.querySelector('video');if(!v)return JSON.stringify({hasVideo:false});"
                + "const wantP=%s;const m=%s;const vol=%.3f;const lp=%s;"
                + "if(wantP&&v.paused&&!v.ended&&v.readyState>=2){v.play().catch(()=>{});}"
                + "if(!m&&v.muted){const ub=document.querySelector('button.ytp-unmute');if(ub)ub.click();v.muted=false;}"
                + "v.muted=m;v.volume=m?0:vol;"
                + "if(v.ended&&lp){v.currentTime=0;v.play().catch(()=>{});}"
                + "return JSON.stringify({hasVideo:true,paused:v.paused,ended:v.ended,cur:Number(v.currentTime||0),dur:Number(v.duration||0)});"
                + "})()",
                wantPlay ? "true" : "false",
                targetMuted ? "true" : "false",
                targetVolume,
                loopEnabled ? "true" : "false");
        try {
            yw.evaluateJavascript(js, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    if (value == null || "null".equals(value)) return;
                    try {
                        String raw = new JSONObject("{\"s\":" + value + "}").optString("s", "");
                        if (raw.isEmpty()) return;
                        JSONObject d = new JSONObject(raw);
                        if (!d.optBoolean("hasVideo", false)) return;
                        boolean ended = d.optBoolean("ended", false);
                        boolean paused = d.optBoolean("paused", false);
                        if (ended && !loopEnabled) wantPlay = false;
                        String st = (ended && !loopEnabled) ? "ended" : (paused ? "paused" : "playing");
                        emitPlayerState(st, d.optDouble("cur", 0), d.optDouble("dur", 0));
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void emitPlayerState(String state, double cur, double dur) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("event", "study_player_state");
            ev.put("videoId", currentVideoId);
            ev.put("state", state);
            ev.put("current", cur);
            ev.put("duration", dur);
            P61xPatch.postEventToActiveUi(ev);
        } catch (Throwable ignored) {}
    }

    public static void suggestYoutubeAsync(final String rawQuery) {
        final String q = rawQuery != null ? rawQuery.trim() : "";
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject ev = new JSONObject();
                JSONArray suggs = new JSONArray();
                try {
                    if (q.length() >= 2 && extractDirectVideoId(q) == null) {
                        String u = "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=pt-BR&q="
                                + URLEncoder.encode(q, "UTF-8");
                        String raw = httpGetUtf8(u, 2500, false);
                        JSONArray arr = new JSONArray(raw);
                        JSONArray cand = arr.optJSONArray(1);
                        if (cand != null) {
                            for (int i = 0; i < cand.length() && suggs.length() < 6; i++) {
                                String s = cand.optString(i, "").trim();
                                if (!s.isEmpty()) suggs.put(s);
                            }
                        }
                    }
                    ev.put("event", "study_suggest_result");
                    ev.put("query", q);
                    ev.put("suggestions", suggs);
                    P61xPatch.postEventToActiveUi(ev);
                } catch (Throwable ignored) {}
            }
        });
    }

    public static void searchYoutubeAsync(final String rawQuery) {
        final String q = rawQuery != null ? rawQuery.trim() : "";
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject ev = new JSONObject();
                try {
                    ev.put("event", "study_search_result");
                    ev.put("query", q);
                    if (q.isEmpty()) {
                        ev.put("ok", false);
                        ev.put("items", new JSONArray());
                        ev.put("error", "Digite o nome da música ou cole o link do YouTube.");
                        P61xPatch.postEventToActiveUi(ev);
                        return;
                    }
                    String directId = extractDirectVideoId(q);
                    if (directId != null) {
                        JSONArray arr = new JSONArray();
                        JSONObject item = new JSONObject();
                        String title = "Vídeo do YouTube (" + directId + ")";
                        String author = "Link direto";
                        try {
                            String oe = httpGetUtf8("https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=" + directId + "&format=json", 3000, false);
                            JSONObject o = new JSONObject(oe);
                            if (!o.optString("title", "").isEmpty()) title = o.optString("title");
                            if (!o.optString("author_name", "").isEmpty()) author = o.optString("author_name");
                        } catch (Throwable ignored) {}
                        item.put("videoId", directId);
                        item.put("title", title);
                        item.put("channel", author);
                        item.put("duration", "YT");
                        item.put("views", "");
                        item.put("thumb", "https://i.ytimg.com/vi/" + directId + "/mqdefault.jpg");
                        arr.put(item);
                        ev.put("ok", true);
                        ev.put("items", arr);
                        P61xPatch.postEventToActiveUi(ev);
                        return;
                    }
                    String html = httpGetUtf8(
                            "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8") + "&hl=pt&gl=BR",
                            10000, true);
                    String jsonStr = extractBalancedJsonAfter(html, "ytInitialData");
                    JSONArray items = new JSONArray();
                    if (jsonStr != null) {
                        Set<String> seen = new HashSet<>();
                        collectVideoRenderers(new JSONObject(jsonStr), items, seen, 20);
                    }
                    ev.put("ok", items.length() > 0);
                    ev.put("items", items);
                    if (items.length() == 0) {
                        ev.put("error", "Nenhum resultado encontrado. Tente outro termo ou cole o link.");
                    }
                } catch (Throwable t) {
                    try {
                        ev.put("ok", false);
                        ev.put("items", new JSONArray());
                        ev.put("error", "Erro na busca do YouTube: " + t.getMessage());
                    } catch (Throwable ignored) {}
                }
                P61xPatch.postEventToActiveUi(ev);
            }
        });
    }

    private static String extractDirectVideoId(String s) {
        Matcher m = YT_URL_ID.matcher(s);
        if (m.find()) return m.group(1);
        if (YT_RAW_ID.matcher(s).matches()) return s;
        return null;
    }

    private static String httpGetUtf8(String urlStr, int timeoutMs, boolean withYoutubeCookies) throws Exception {
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        conn.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9");
        if (withYoutubeCookies) {
            conn.setRequestProperty("Cookie", "CONSENT=YES+cb.20210328-17-p0.pt+FX+999; SOCS=CAI");
        }
        try (InputStream in = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 2600000) break;
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String extractBalancedJsonAfter(String html, String marker) {
        if (html == null) return null;
        int idx = html.indexOf(marker);
        if (idx < 0) return null;
        int start = html.indexOf('{', idx);
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        int len = html.length();
        for (int i = start; i < len; i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return html.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static String readRunsText(JSONObject obj) {
        if (obj == null) return "";
        String simple = obj.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        JSONArray runs = obj.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString();
    }

    private static void collectVideoRenderers(Object node, JSONArray out, Set<String> seen, int limit) {
        if (node == null || out.length() >= limit) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            JSONObject vr = obj.optJSONObject("videoRenderer");
            if (vr == null) vr = obj.optJSONObject("compactVideoRenderer");
            if (vr != null) {
                String vid = vr.optString("videoId", "");
                if (!vid.isEmpty() && !seen.contains(vid)) {
                    String title = readRunsText(vr.optJSONObject("title")).trim();
                    if (!title.isEmpty()) {
                        seen.add(vid);
                        String ch = readRunsText(vr.optJSONObject("ownerText")).trim();
                        if (ch.isEmpty()) ch = readRunsText(vr.optJSONObject("longBylineText")).trim();
                        if (ch.isEmpty()) ch = readRunsText(vr.optJSONObject("shortBylineText")).trim();
                        String dur = readRunsText(vr.optJSONObject("lengthText")).trim();
                        if (dur.isEmpty()) dur = "AO VIVO";
                        String views = readRunsText(vr.optJSONObject("shortViewCountText")).trim();
                        JSONObject item = new JSONObject();
                        try {
                            item.put("videoId", vid);
                            item.put("title", title);
                            item.put("channel", ch);
                            item.put("duration", dur);
                            item.put("views", views);
                            item.put("thumb", "https://i.ytimg.com/vi/" + vid + "/mqdefault.jpg");
                            out.put(item);
                        } catch (Throwable ignored) {}
                    }
                }
            }
            JSONArray keys = obj.names();
            if (keys != null) {
                for (int i = 0; i < keys.length() && out.length() < limit; i++) {
                    String k = keys.optString(i, null);
                    if (k != null) collectVideoRenderers(obj.opt(k), out, seen, limit);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < limit; i++) {
                collectVideoRenderers(arr.opt(i), out, seen, limit);
            }
        }
    }
}
