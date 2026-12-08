package com.p61x.keyboard;

import android.app.Activity;
import android.util.Log;
import android.webkit.WebView;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight Study Mode backend for Android:
 * - Serves a tiny 127.0.0.1 loopback /yt-player.html wrapper so YouTube embeds run with HTTP Referer/Origin.
 * - Searches YouTube asynchronously without API key dependencies or bloated WebView windows.
 */
public final class P61xStudyHelper {
    private static final String TAG = "P61xStudy";
    private static final ExecutorService EXEC = Executors.newCachedThreadPool();
    private static final Object LOCK = new Object();

    private static volatile ServerSocket serverSocket;
    private static volatile int serverPort = 0;
    private static volatile boolean running = false;

    private static final Pattern YT_URL_ID = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|embed/|shorts/)|youtu\\.be/)([A-Za-z0-9_-]{11})"
    );
    private static final Pattern YT_RAW_ID = Pattern.compile("^[A-Za-z0-9_-]{11}$");

    private static final String PLAYER_HTML =
            "<!doctype html><html><head><meta charset=\"utf-8\">"
            + "<meta name=\"referrer\" content=\"strict-origin-when-cross-origin\">"
            + "<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#000;}#player{width:100%;height:100%;}</style>"
            + "</head><body><div id=\"player\"></div><script>"
            + "let player=null,ready=false,pending=null,lastVol=70,muted=false,timer=null;"
            + "function post(p){try{window.parent.postMessage(Object.assign({source:'p61x_yt'},p),'*');}catch(e){}}"
            + "function applyCmd(msg){"
            + "if(!msg||msg.target!=='p61x_yt')return;"
            + "if(typeof msg.volume==='number')lastVol=Math.max(0,Math.min(100,Math.round(msg.volume)));"
            + "if(typeof msg.muted==='boolean')muted=msg.muted;"
            + "if(!ready||!player){pending=msg;return;}"
            + "try{"
            + "if(msg.cmd==='load'&&msg.videoId){player.loadVideoById({videoId:String(msg.videoId),suggestedQuality:'small'});player.setVolume(lastVol);if(muted)player.mute();else player.unMute();}"
            + "else if(msg.cmd==='play'){player.playVideo();}"
            + "else if(msg.cmd==='pause'){player.pauseVideo();}"
            + "else if(msg.cmd==='stop'){player.stopVideo();}"
            + "else if(msg.cmd==='setVolume'){player.setVolume(lastVol);if(lastVol<=0||muted)player.mute();else player.unMute();}"
            + "else if(msg.cmd==='seekBy'){const cur=Number(player.getCurrentTime?player.getCurrentTime():0);player.seekTo(Math.max(0,cur+Number(msg.delta||0)),true);}"
            + "}catch(e){post({type:'error',code:-1,message:String(e)});}}"
            + "window.addEventListener('message',(ev)=>applyCmd(ev.data));"
            + "window.onYouTubeIframeAPIReady=function(){"
            + "const qs=new URLSearchParams(location.search),initVid=qs.get('v')||'';"
            + "if(qs.get('vol'))lastVol=Math.max(0,Math.min(100,parseInt(qs.get('vol'),10)||70));"
            + "player=new YT.Player('player',{width:'100%',height:'100%',videoId:initVid||undefined,"
            + "playerVars:{autoplay:initVid?1:0,controls:1,playsinline:1,rel:0,modestbranding:1,iv_load_policy:3,enablejsapi:1,origin:location.origin},"
            + "events:{"
            + "onReady:()=>{ready=true;try{player.setVolume(lastVol);if(muted)player.mute();}catch(e){}post({type:'ready'});if(pending){const p=pending;pending=null;applyCmd(p);}"
            + "if(!timer){timer=setInterval(()=>{if(!player||!player.getPlayerState)return;const st=player.getPlayerState();if(st===1||st===3){post({type:'tick',state:st,current:Number(player.getCurrentTime?player.getCurrentTime():0),duration:Number(player.getDuration?player.getDuration():0)});}},800);}},"
            + "onStateChange:(ev)=>{try{if(ev.data===1){player.setVolume(lastVol);if(muted)player.mute();else player.unMute();}post({type:'state',state:ev.data,current:Number(player.getCurrentTime?player.getCurrentTime():0),duration:Number(player.getDuration?player.getDuration():0)});}catch(e){}},"
            + "onError:(ev)=>{post({type:'error',code:ev&&ev.data});}"
            + "}});};"
            + "</script><script src=\"https://www.youtube.com/iframe_api\" async></script></body></html>";

    private P61xStudyHelper() {}

    public static String setStudyModeEnabled(final Activity activity, final WebView webView, boolean enabled) {
        JSONObject out = new JSONObject();
        try {
            if (enabled) {
                if (activity != null && webView != null) {
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                webView.getSettings().setMediaPlaybackRequiresUserGesture(false);
                                webView.getSettings().setDomStorageEnabled(true);
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                int port = ensureServerStarted();
                out.put("ok", port > 0);
                out.put("enabled", true);
                out.put("playerUrl", port > 0 ? ("http://127.0.0.1:" + port + "/yt-player.html") : "");
            } else {
                stopServer();
                out.put("ok", true);
                out.put("enabled", false);
                out.put("playerUrl", "");
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", t.getMessage());
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    private static int ensureServerStarted() {
        synchronized (LOCK) {
            if (running && serverSocket != null && !serverSocket.isClosed() && serverPort > 0) {
                return serverPort;
            }
            try {
                ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                serverSocket = ss;
                serverPort = ss.getLocalPort();
                running = true;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        acceptLoop(ss);
                    }
                }, "P61xStudyHttp");
                t.setDaemon(true);
                t.start();
                return serverPort;
            } catch (Throwable t) {
                Log.w(TAG, "Study loopback server start failed", t);
                stopServer();
                return 0;
            }
        }
    }

    public static void stopServer() {
        synchronized (LOCK) {
            running = false;
            serverPort = 0;
            if (serverSocket != null) {
                try { serverSocket.close(); } catch (Throwable ignored) {}
                serverSocket = null;
            }
        }
    }

    private static void acceptLoop(ServerSocket ss) {
        byte[] body = PLAYER_HTML.getBytes(StandardCharsets.UTF_8);
        String headerStr = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\n"
                + "Referrer-Policy: strict-origin-when-cross-origin\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        byte[] hdr = headerStr.getBytes(StandardCharsets.US_ASCII);
        while (running && !ss.isClosed()) {
            try (Socket sock = ss.accept()) {
                sock.setSoTimeout(2000);
                BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = br.readLine()) != null && !line.isEmpty()) {
                    // Drain request headers cleanly before replying
                }
                OutputStream os = sock.getOutputStream();
                os.write(hdr);
                os.write(body);
                os.flush();
            } catch (Throwable ignored) {
            }
        }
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
                        item.put("videoId", directId);
                        item.put("title", "Vídeo do YouTube (" + directId + ")");
                        item.put("channel", "Link direto");
                        item.put("duration", "");
                        arr.put(item);
                        ev.put("ok", true);
                        ev.put("items", arr);
                        P61xPatch.postEventToActiveUi(ev);
                        return;
                    }
                    String html = fetchYoutubeSearchHtml(q);
                    String jsonStr = extractBalancedJsonAfter(html, "ytInitialData");
                    JSONArray items = new JSONArray();
                    if (jsonStr != null) {
                        Set<String> seen = new HashSet<>();
                        collectVideoRenderers(new JSONObject(jsonStr), items, seen, 12);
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

    private static String fetchYoutubeSearchHtml(String query) throws Exception {
        String encoded = URLEncoder.encode(query, "UTF-8");
        URL url = new URL("https://www.youtube.com/results?search_query=" + encoded + "&hl=pt&gl=BR");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(9000);
        conn.setReadTimeout(11000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        conn.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9");
        try (InputStream in = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 2500000) break;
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
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        return html.substring(start, i + 1);
                    }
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
            if (vr != null) {
                String vid = vr.optString("videoId", "");
                if (!vid.isEmpty() && !seen.contains(vid)) {
                    String title = readRunsText(vr.optJSONObject("title")).trim();
                    if (!title.isEmpty()) {
                        seen.add(vid);
                        String ch = readRunsText(vr.optJSONObject("ownerText")).trim();
                        String dur = readRunsText(vr.optJSONObject("lengthText")).trim();
                        if (dur.isEmpty()) dur = "AO VIVO";
                        JSONObject item = new JSONObject();
                        try {
                            item.put("videoId", vid);
                            item.put("title", title);
                            item.put("channel", ch);
                            item.put("duration", dur);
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
