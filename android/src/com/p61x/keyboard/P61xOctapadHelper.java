package com.p61x.keyboard;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Configurable 0..16-pad Stereo Octapad Engine Helper (choke groups, Shot/Loop/Gate trigger modes,
 * Octapad kits, MIDI note routing, 16-pad VU telemetry, and live engine health metrics).
 */
public final class P61xOctapadHelper {
    private static final String TAG = "P61xOctapad";
    public static final int MAX_PADS = 16;
    private static final String STATE_FILE = "drum_pads_state.json";
    private static final String KITS_FILE = "drum_kits.json";

    public static final float[] LAST_DRUM_PEAKS = new float[MAX_PADS];
    private static final int[] CHOKE_GROUPS = new int[MAX_PADS];
    private static final int[] TRIGGER_MODES = new int[MAX_PADS];
    private static final int[] PANS = new int[] {
        64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64, 64
    };
    private static volatile int octapadCount = 4;

    private static final String[][] FALLBACK_NAMES = {
        {"Kick", "Kick"}, {"Snare", "Snare"}, {"Clap / Rim", "Clap"}, {"Hi-Hat / Ride", "Hat"},
        {"Crash / Swell", "Crash"}, {"Tom 1", "Tom"}, {"Tom 2", "Tom"}, {"Tom 3 / Surdo", "Tom"},
        {"Sub Drop / 808", "Sub"}, {"Shaker / Loop", "Perc"}, {"Snap / Perc", "Perc"}, {"Ride Bell", "Cymbal"},
        {"FX Riser", "FX"}, {"Stomp / Hit", "Perc"}, {"Tambourine", "Perc"}, {"Pad FX Hit", "FX"}
    };

    private P61xOctapadHelper() {}

    public static int getOctapadCount() {
        return octapadCount;
    }

    public static boolean isGateMode(int padIdx) {
        return padIdx >= 0 && padIdx < MAX_PADS && TRIGGER_MODES[padIdx] == 2;
    }

    public static void upgradeDrumPadsTo16(
            Context ctx, File configDir, File customDrumDir, long dspPtr, int sampleRate,
            List<JSONObject> drumCatalog, List<JSONObject> drumPads) {
        if (configDir == null || drumCatalog == null || drumPads == null) return;
        try {
            // Discover any custom audio files saved in customDrumDir
            if (customDrumDir != null && customDrumDir.isDirectory()) {
                Set<String> seenIds = new HashSet<>();
                for (JSONObject s : drumCatalog) {
                    if (s != null) seenIds.add(s.optString("id", ""));
                }
                File[] files = customDrumDir.listFiles();
                if (files != null) {
                    Arrays.sort(files);
                    for (File f : files) {
                        String n = f.getName().toLowerCase(Locale.US);
                        if (!n.endsWith(".wav") && !n.endsWith(".flac") && !n.endsWith(".ogg")) continue;
                        int dot = f.getName().lastIndexOf('.');
                        String stem = dot > 0 ? f.getName().substring(0, dot) : f.getName();
                        String sid = "custom_" + stem;
                        if (!seenIds.contains(sid)) {
                            JSONObject ce = new JSONObject();
                            ce.put("id", sid);
                            ce.put("filename", f.getName());
                            ce.put("custom_file", f.getAbsolutePath());
                            ce.put("name", stem.replace('_', ' '));
                            ce.put("category", "Custom");
                            ce.put("style", "User");
                            drumCatalog.add(ce);
                            seenIds.add(sid);
                        }
                    }
                }
            }

            JSONArray savedPads = null;
            int savedCount = 4;
            File stFile = new File(configDir, STATE_FILE);
            if (stFile.isFile()) {
                JSONObject stObj = readJsonObj(stFile);
                if (stObj != null) {
                    savedPads = stObj.optJSONArray("pads");
                    if (stObj.has("count")) {
                        savedCount = Math.max(0, Math.min(MAX_PADS, stObj.optInt("count", 4)));
                    }
                }
            }
            octapadCount = savedCount;

            List<JSONObject> existing = Arrays.asList(drumPads.toArray(new JSONObject[0]));
            drumPads.clear();
            int catLen = drumCatalog.size();
            for (int i = 0; i < MAX_PADS; i++) {
                JSONObject base = null;
                if (savedPads != null && i < savedPads.length()) {
                    base = savedPads.optJSONObject(i);
                } else if (i < existing.size()) {
                    base = existing.get(i);
                }
                JSONObject defSamp = catLen > 0 ? drumCatalog.get(i % catLen) : null;
                int tmode = base != null ? base.optInt("trigger_mode", base.optBoolean("loop", false) ? 1 : 0) : 0;
                tmode = Math.max(0, Math.min(2, tmode));
                int cg = base != null ? Math.max(0, Math.min(4, base.optInt("choke_group", 0))) : 0;
                int pan = base != null ? Math.max(0, Math.min(127, base.optInt("pan", 64))) : 64;
                int vol = base != null ? Math.max(0, Math.min(127, base.optInt("volume", 112))) : 112;
                boolean muted = base != null && base.optBoolean("muted", false);
                String sid = base != null ? base.optString("sample_id", "") : "";
                if (sid.isEmpty() && defSamp != null) sid = defSamp.optString("id", "");

                String nm = base != null ? base.optString("name", "") : "";
                if (nm.isEmpty()) nm = defSamp != null ? defSamp.optString("name", FALLBACK_NAMES[i][0]) : ("Pad " + (i + 1) + " (" + FALLBACK_NAMES[i][0] + ")");
                String cat = base != null ? base.optString("category", "") : "";
                if (cat.isEmpty()) cat = defSamp != null ? defSamp.optString("category", FALLBACK_NAMES[i][1]) : FALLBACK_NAMES[i][1];
                String style = base != null ? base.optString("style", "") : "";
                if (style.isEmpty()) style = defSamp != null ? defSamp.optString("style", "Worship") : "Worship";

                JSONObject pad = new JSONObject();
                pad.put("index", i);
                pad.put("name", nm);
                pad.put("category", cat);
                pad.put("style", style);
                pad.put("sample_id", sid);
                pad.put("volume", vol);
                pad.put("muted", muted);
                pad.put("loop", tmode == 1);
                pad.put("trigger_mode", tmode);
                pad.put("choke_group", cg);
                pad.put("pan", pan);
                drumPads.add(pad);

                CHOKE_GROUPS[i] = cg;
                TRIGGER_MODES[i] = tmode;
                PANS[i] = pan;
            }

            if (dspPtr != 0L) {
                for (int i = 0; i < MAX_PADS; i++) {
                    JSONObject pad = drumPads.get(i);
                    JSONObject samp = findCatalogSample(drumCatalog, pad.optString("sample_id", ""));
                    if (samp != null && i >= 4) {
                        loadSlotIntoDsp(ctx, dspPtr, sampleRate, i, samp, pad);
                    } else {
                        syncPadParamsToDsp(dspPtr, i, pad);
                    }
                }
            }
            saveState(configDir, drumPads);
        } catch (Throwable t) {
            Log.w(TAG, "upgradeDrumPadsTo16 failed", t);
        }
    }

    public static JSONObject findCatalogSample(List<JSONObject> drumCatalog, String sid) {
        if (drumCatalog == null || sid == null || sid.isEmpty()) return null;
        for (JSONObject s : drumCatalog) {
            if (s != null && sid.equals(s.optString("id", ""))) {
                return s;
            }
        }
        return null;
    }

    public static void loadSlotIntoDsp(
            Context ctx, long dspPtr, int sampleRate, int idx, JSONObject samp, JSONObject pad) {
        if (dspPtr == 0L || idx < 0 || idx >= MAX_PADS || samp == null || pad == null) return;
        try {
            AudioDecoder.DecodedPcm pcm = null;
            String customFile = samp.optString("custom_file", "");
            if (!customFile.isEmpty() && new File(customFile).isFile()) {
                pcm = AudioDecoder.decodeUriAudio(ctx, Uri.fromFile(new File(customFile)), sampleRate, false);
            } else {
                String assetPath = samp.optString("asset_path", "");
                if (!assetPath.isEmpty() && ctx != null) {
                    pcm = AudioDecoder.decodeAssetAudio(ctx, assetPath, sampleRate, false);
                } else {
                    String fname = samp.optString("filename", "");
                    if (!fname.isEmpty() && ctx != null) {
                        pcm = AudioDecoder.decodeAssetAudio(ctx, "drum_pads/" + fname, sampleRate, false);
                    }
                }
            }
            if (pcm != null && pcm.interleavedLr != null && pcm.frames > 16) {
                NativeDsp.nativeSetDrumPadSample(dspPtr, idx, pcm.interleavedLr, pcm.frames);
            }
            syncPadParamsToDsp(dspPtr, idx, pad);
        } catch (Throwable t) {
            Log.w(TAG, "loadSlotIntoDsp(" + idx + ") failed", t);
        }
    }

    public static void syncPadParamsToDsp(long dspPtr, int idx, JSONObject pad) {
        if (dspPtr == 0L || idx < 0 || idx >= MAX_PADS || pad == null) return;
        int vol = Math.max(0, Math.min(127, pad.optInt("volume", 112)));
        boolean muted = pad.optBoolean("muted", false);
        int tmode = Math.max(0, Math.min(2, pad.optInt("trigger_mode", pad.optBoolean("loop", false) ? 1 : 0)));
        int cg = Math.max(0, Math.min(4, pad.optInt("choke_group", 0)));
        int pan = Math.max(0, Math.min(127, pad.optInt("pan", 64)));
        CHOKE_GROUPS[idx] = cg;
        TRIGGER_MODES[idx] = tmode;
        PANS[idx] = pan;
        NativeDsp.nativeSetDrumPadParams(dspPtr, idx, vol, muted ? 1 : 0, (tmode == 1) ? 1 : 0);
        NativeDsp.nativeSetDrumPadPro(dspPtr, idx, cg, tmode, pan);
    }

    public static void saveState(File configDir, List<JSONObject> drumPads) {
        if (configDir == null || drumPads == null) return;
        try {
            if (!configDir.exists()) configDir.mkdirs();
            JSONObject obj = new JSONObject();
            obj.put("count", octapadCount);
            JSONArray arr = new JSONArray();
            for (JSONObject p : drumPads) arr.put(p);
            obj.put("pads", arr);
            writeJsonObj(new File(configDir, STATE_FILE), obj);
        } catch (Throwable t) {
            Log.w(TAG, "saveState failed", t);
        }
    }

    public static String setOctapadCount(File configDir, long dspPtr, List<JSONObject> drumPads, int count) {
        int prev = octapadCount;
        int c = Math.max(0, Math.min(MAX_PADS, count));
        octapadCount = c;
        if (dspPtr != 0L && c < prev) {
            for (int i = c; i < MAX_PADS; i++) {
                NativeDsp.nativeTriggerDrumPad(dspPtr, i, 0, 1);
            }
        }
        saveState(configDir, drumPads);
        return getStateJson(configDir, drumPads, null);
    }

    public static String setDrumPadPro(
            File configDir, long dspPtr, List<JSONObject> drumPads, List<JSONObject> drumCatalog,
            int padIdx, int chokeGroup, int triggerMode, int pan) {
        if (padIdx >= 0 && padIdx < MAX_PADS && drumPads != null && padIdx < drumPads.size()) {
            try {
                JSONObject pad = drumPads.get(padIdx);
                int cg = Math.max(0, Math.min(4, chokeGroup));
                int tm = Math.max(0, Math.min(2, triggerMode));
                int pn = Math.max(0, Math.min(127, pan));
                pad.put("choke_group", cg);
                pad.put("trigger_mode", tm);
                pad.put("loop", tm == 1);
                pad.put("pan", pn);
                syncPadParamsToDsp(dspPtr, padIdx, pad);
                saveState(configDir, drumPads);
            } catch (Throwable ignored) {
            }
        }
        return getStateJson(configDir, drumPads, drumCatalog);
    }

    public static String saveDrumKit(File configDir, List<JSONObject> drumPads, List<JSONObject> drumCatalog, String kitName) {
        String name = kitName != null ? kitName.trim() : "";
        if (configDir == null || name.isEmpty() || drumPads == null) {
            return "{\"ok\":false}";
        }
        try {
            File kFile = new File(configDir, KITS_FILE);
            JSONObject kits = readJsonObj(kFile);
            if (kits == null) kits = new JSONObject();
            JSONObject entry = new JSONObject();
            entry.put("count", octapadCount);
            JSONArray arr = new JSONArray();
            for (JSONObject p : drumPads) arr.put(new JSONObject(p.toString()));
            entry.put("pads", arr);
            kits.put(name, entry);
            writeJsonObj(kFile, kits);

            JSONObject out = new JSONObject(getStateJson(configDir, drumPads, drumCatalog));
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("kit", name);
            res.put("drum_pads", out);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    public static String loadDrumKit(
            Context ctx, File configDir, long dspPtr, int sampleRate,
            List<JSONObject> drumPads, List<JSONObject> drumCatalog, String kitName) {
        String name = kitName != null ? kitName.trim() : "";
        if (configDir == null || name.isEmpty() || drumPads == null) {
            return "{\"ok\":false}";
        }
        try {
            JSONObject kits = readJsonObj(new File(configDir, KITS_FILE));
            JSONObject kit = kits != null ? kits.optJSONObject(name) : null;
            if (kit == null) return "{\"ok\":false}";
            if (kit.has("count")) {
                octapadCount = Math.max(0, Math.min(MAX_PADS, kit.optInt("count", octapadCount)));
            }
            JSONArray arr = kit.optJSONArray("pads");
            if (arr != null) {
                for (int i = 0; i < Math.min(MAX_PADS, Math.min(arr.length(), drumPads.size())); i++) {
                    JSONObject src = arr.optJSONObject(i);
                    JSONObject dst = drumPads.get(i);
                    if (src == null || dst == null) continue;
                    Iterator<String> ks = src.keys();
                    while (ks.hasNext()) {
                        String k = ks.next();
                        dst.put(k, src.get(k));
                    }
                    dst.put("index", i);
                }
            }
            saveState(configDir, drumPads);
            for (int i = 0; i < Math.min(MAX_PADS, drumPads.size()); i++) {
                JSONObject pad = drumPads.get(i);
                JSONObject samp = findCatalogSample(drumCatalog, pad.optString("sample_id", ""));
                if (samp != null) loadSlotIntoDsp(ctx, dspPtr, sampleRate, i, samp, pad);
                else syncPadParamsToDsp(dspPtr, i, pad);
            }
            JSONObject out = new JSONObject(getStateJson(configDir, drumPads, drumCatalog));
            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("kit", name);
            res.put("drum_pads", out);
            return res.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    public static String getStateJson(File configDir, List<JSONObject> drumPads, List<JSONObject> drumCatalog) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("count", octapadCount);
            JSONArray pArr = new JSONArray();
            if (drumPads != null) {
                for (JSONObject p : drumPads) pArr.put(p);
            }
            obj.put("pads", pArr);
            JSONArray cArr = new JSONArray();
            if (drumCatalog != null) {
                for (JSONObject c : drumCatalog) cArr.put(c);
            }
            obj.put("catalog", cArr);
            JSONArray kArr = new JSONArray();
            if (configDir != null) {
                JSONObject kits = readJsonObj(new File(configDir, KITS_FILE));
                if (kits != null) {
                    Iterator<String> ks = kits.keys();
                    while (ks.hasNext()) kArr.put(ks.next());
                }
            }
            obj.put("kits", kArr);
            return obj.toString();
        } catch (Throwable t) {
            return "{\"count\":4,\"pads\":[],\"catalog\":[],\"kits\":[]}";
        }
    }

    public static Integer matchDrumPad(JSONObject uiMappings, String msgType, int channel, int number, int vel) {
        if ("note".equals(msgType) && vel <= 0) return null;
        int limit = octapadCount;
        if (limit <= 0) return null;
        if (uiMappings != null) {
            for (int i = 0; i < limit; i++) {
                JSONObject ent = uiMappings.optJSONObject("drum_pad_" + i);
                if (ent == null) continue;
                String et = ent.optString("type", "").toLowerCase(Locale.US);
                int en = ent.optInt("number", -1);
                if (!msgType.equals(et) || en != number) continue;
                String chCfg = String.valueOf(ent.opt("channel")).trim();
                if ("0".equals(chCfg) || "all".equalsIgnoreCase(chCfg) || String.valueOf(channel).equals(chCfg)) {
                    return i;
                }
            }
        }
        if (channel == 10 && "note".equals(msgType)) {
            if (limit <= 4) {
                switch (number) {
                    case 36: case 40: return 0;
                    case 37: case 38: case 41: return 1;
                    case 39: case 42: return 2;
                    case 43: case 46: case 49: return 3;
                    default: break;
                }
            } else {
                int idx = number - 36;
                if (idx >= 0 && idx < limit) {
                    return idx;
                }
            }
        }
        return null;
    }

    private static String resolveUriDisplayName(Context ctx, Uri uri, String fallback) {
        String name = fallback;
        try {
            Cursor cursor = ctx.getContentResolver().query(uri, null, null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (idx >= 0) {
                            String raw = cursor.getString(idx);
                            if (raw != null && !raw.trim().isEmpty()) {
                                name = raw.trim().replace('/', '_').replace('\\', '_');
                            }
                        }
                    }
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return name;
    }

    public static String importCustomDrumUri(
            Context ctx, File configDir, File customDrumDir, long dspPtr, int sampleRate,
            List<JSONObject> drumCatalog, List<JSONObject> drumPads, int padIdx, Uri uri) {
        if (ctx == null || uri == null || padIdx < 0 || padIdx >= MAX_PADS || drumPads == null || padIdx >= drumPads.size()) {
            return "{\"imported\":false}";
        }
        String fname = resolveUriDisplayName(ctx, uri, "drum_" + System.currentTimeMillis() + ".wav");
        try {
            if (customDrumDir != null && !customDrumDir.exists()) customDrumDir.mkdirs();
            File outFile = new File(customDrumDir != null ? customDrumDir : ctx.getFilesDir(), fname);
            try (InputStream is = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                if (is != null) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                    }
                }
            }
            int dot = fname.lastIndexOf('.');
            String stem = dot > 0 ? fname.substring(0, dot) : fname;
            String sid = "custom_" + stem;
            JSONObject entry = new JSONObject();
            entry.put("id", sid);
            entry.put("filename", fname);
            entry.put("custom_file", outFile.getAbsolutePath());
            entry.put("name", stem.replace('_', ' '));
            entry.put("category", "Custom");
            entry.put("style", "User");

            for (int i = drumCatalog.size() - 1; i >= 0; i--) {
                JSONObject old = drumCatalog.get(i);
                if (old != null && sid.equals(old.optString("id", ""))) {
                    drumCatalog.remove(i);
                }
            }
            drumCatalog.add(entry);

            JSONObject pad = drumPads.get(padIdx);
            pad.put("sample_id", sid);
            pad.put("name", entry.optString("name", sid));
            pad.put("category", "Custom");
            pad.put("style", "User");
            saveState(configDir, drumPads);
            loadSlotIntoDsp(ctx, dspPtr, sampleRate, padIdx, entry, pad);

            JSONObject res = new JSONObject();
            res.put("imported", true);
            res.put("filename", fname);
            res.put("drum_pads", new JSONObject(getStateJson(configDir, drumPads, drumCatalog)));
            return res.toString();
        } catch (Throwable t) {
            Log.w(TAG, "importCustomDrumUri error", t);
            return "{\"imported\":false}";
        }
    }

    private static JSONObject readJsonObj(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeJsonObj(File f, JSONObject obj) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }
}
