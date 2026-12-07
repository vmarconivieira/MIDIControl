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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages the Android User Timbres Library (.sf2, .sfz, .zip SFZ packages, and .wav/.flac/.ogg melodic samples),
 * syncing them into user_timbres.json and P61xEngine's runtime catalog with per-timbre Gain Trim (-12..+12 dB).
 */
public final class P61xUserTimbreHelper {
    private static final String TAG = "P61xUserTimbre";
    private static final String USER_TIMBRES_FILE = "user_timbres.json";
    private static final String CATEGORY_USER_KEY = "9 - USER_SFZ";
    private static final String CATEGORY_USER_NAME = "SFZ / Meus Timbres";

    private P61xUserTimbreHelper() {}

    public static File getUserTimbresDir(Context ctx) {
        File base = ctx != null ? ctx.getFilesDir() : new File("/tmp");
        File dir = new File(base, "user_timbres");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public static String cleanSlug(String name) {
        if (name == null) return "timbre";
        String s = name.trim().replaceAll("[^A-Za-z0-9_.-]+", "_").replaceAll("^_+|_+$", "");
        return s.isEmpty() ? "timbre" : s;
    }

    public static String detectFormat(String path) {
        if (path == null) return "sf2";
        String low = path.toLowerCase(Locale.US);
        if (low.endsWith(".sfz")) return "sfz";
        if (low.endsWith(".wav") || low.endsWith(".flac") || low.endsWith(".ogg")) return "audio";
        return "sf2";
    }

    public static String resolveUriDisplayName(Context ctx, Uri uri, String fallback) {
        if (ctx != null && uri != null) {
            try (Cursor c = ctx.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.trim().isEmpty()) {
                        return n.trim();
                    }
                }
            } catch (Throwable ignored) {
            }
            String last = uri.getLastPathSegment();
            if (last != null && !last.trim().isEmpty()) {
                int slash = last.lastIndexOf('/');
                String b = slash >= 0 ? last.substring(slash + 1) : last;
                if (!b.trim().isEmpty()) return b.trim();
            }
        }
        return fallback;
    }

    public static JSONArray loadRawItems(File configDir) {
        if (configDir == null) return new JSONArray();
        File f = new File(configDir, USER_TIMBRES_FILE);
        if (!f.isFile()) return new JSONArray();
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            String txt = new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
            if (txt.isEmpty()) return new JSONArray();
            if (txt.startsWith("[")) return new JSONArray(txt);
            JSONObject obj = new JSONObject(txt);
            JSONArray arr = obj.optJSONArray("items");
            return arr != null ? arr : new JSONArray();
        } catch (Throwable t) {
            Log.w(TAG, "loadRawItems error", t);
            return new JSONArray();
        }
    }

    public static void saveRawItems(File configDir, JSONArray items) {
        if (configDir == null) return;
        try {
            if (!configDir.exists()) configDir.mkdirs();
            JSONObject wrap = new JSONObject();
            wrap.put("items", items != null ? items : new JSONArray());
            try (FileOutputStream fos = new FileOutputStream(new File(configDir, USER_TIMBRES_FILE))) {
                fos.write(wrap.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "saveRawItems error", t);
        }
    }

    public static void syncUserTimbresIntoCatalog(
            File configDir, List<JSONObject> timbreList, Map<String, JSONObject> timbreById) {
        if (configDir == null || timbreList == null || timbreById == null) return;
        for (int i = timbreList.size() - 1; i >= 0; i--) {
            JSONObject cur = timbreList.get(i);
            if (cur != null && cur.optBoolean("is_user_timbre", false)) {
                String id = cur.optString("lib_id", "");
                if (!id.isEmpty()) timbreById.remove(id);
                timbreList.remove(i);
            }
        }

        JSONArray raw = loadRawItems(configDir);
        for (int i = 0; i < raw.length(); i++) {
            JSONObject u = raw.optJSONObject(i);
            if (u == null) continue;
            String lid = u.optString("lib_id", "").trim();
            String src = u.optString("source_path", "").trim();
            if (lid.isEmpty() || src.isEmpty() || !new File(src).isFile()) continue;

            try {
                String fmt = u.optString("source_format", detectFormat(src));
                String ckey = u.optString("category_key", CATEGORY_USER_KEY);
                String cname = u.optString("category_name", CATEGORY_USER_NAME);
                String mname = u.optString("model_name", new File(src).getName());
                double trimDb = Math.max(-12.0, Math.min(12.0, u.optDouble("trim_db", 0.0)));
                String img = "../soundimages/INSTR_GRAND_PIANO_2.png";
                if ("sfz".equals(fmt)) img = "../soundimages/INSTR_PAD_1.png";
                else if ("audio".equals(fmt)) img = "../soundimages/INSTR_E_PIANO.png";

                JSONObject entry = new JSONObject();
                entry.put("lib_id", lid);
                entry.put("category_key", ckey);
                entry.put("category_name", cname);
                entry.put("zone_title", u.optString("zone_title", cname.toUpperCase(Locale.US)));
                entry.put("model_name", mname);
                entry.put("image_path", u.optString("image_path", img));
                entry.put("is_numares", false);
                entry.put("is_user_timbre", true);
                entry.put("source_format", fmt);
                entry.put("source_path", src);
                entry.put("custom_path", src);
                entry.put("trim_db", trimDb);
                entry.put("size_bytes", u.optLong("size_bytes", new File(src).length()));
                entry.put("bank", u.optInt("bank", 0));
                entry.put("prog", u.optInt("prog", 0));
                timbreById.put(lid, entry);
                timbreList.add(entry);
            } catch (Throwable ignored) {
            }
        }
    }

    public static JSONObject findUserTimbre(File configDir, String libId) {
        if (configDir == null || libId == null || libId.isEmpty()) return null;
        JSONArray raw = loadRawItems(configDir);
        for (int i = 0; i < raw.length(); i++) {
            JSONObject u = raw.optJSONObject(i);
            if (u != null && libId.equals(u.optString("lib_id", ""))) {
                return u;
            }
        }
        return null;
    }

    public static String importUri(
            Context ctx, File configDir, File customSf2Dir, Uri uri,
            List<JSONObject> timbreList, Map<String, JSONObject> timbreById) {
        if (ctx == null || uri == null) {
            return "{\"imported\":false,\"ok\":false,\"catalog\":[]}";
        }
        String displayName = resolveUriDisplayName(ctx, uri, "imported_" + System.currentTimeMillis() + ".sf2");
        String low = displayName.toLowerCase(Locale.US);
        File userRoot = getUserTimbresDir(ctx);
        JSONArray items = loadRawItems(configDir);
        List<JSONObject> added = new ArrayList<>();
        String warning = "";

        try {
            if (low.endsWith(".zip")) {
                String basePkg = cleanSlug(displayName.replaceAll("(?i)\\.zip$", ""));
                File destRoot = new File(userRoot, basePkg);
                if (!destRoot.exists()) destRoot.mkdirs();
                String rootCanon = destRoot.getCanonicalPath() + File.separator;

                List<File> found = new ArrayList<>();
                try (InputStream is = ctx.getContentResolver().openInputStream(uri);
                     ZipInputStream zis = is != null ? new ZipInputStream(is) : null) {
                    if (zis != null) {
                        byte[] buf = new byte[65536];
                        ZipEntry ze;
                        while ((ze = zis.getNextEntry()) != null) {
                            if (ze.isDirectory()) continue;
                            String rel = ze.getName().replace('\\', '/');
                            if (rel.contains("__MACOSX") || rel.startsWith("/") || rel.contains("..")) continue;
                            File outFile = new File(destRoot, rel);
                            if (!outFile.getCanonicalPath().startsWith(rootCanon)) continue;
                            File p = outFile.getParentFile();
                            if (p != null && !p.exists()) p.mkdirs();
                            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                                int n;
                                while ((n = zis.read(buf)) > 0) {
                                    fos.write(buf, 0, n);
                                }
                            }
                            String rl = outFile.getName().toLowerCase(Locale.US);
                            if (rl.endsWith(".sfz") || rl.endsWith(".sf2")) {
                                found.add(outFile);
                            }
                        }
                    }
                }
                if (found.isEmpty()) {
                    collectFallbackAudio(destRoot, found);
                }
                for (File f : found) {
                    JSONObject rec = registerUserFile(items, f, timbreById);
                    if (rec != null) added.add(rec);
                }
            } else if (low.endsWith(".sf2") || low.endsWith(".sfz") || low.endsWith(".wav") || low.endsWith(".flac") || low.endsWith(".ogg")) {
                File destDir = low.endsWith(".sf2") && customSf2Dir != null ? customSf2Dir : userRoot;
                if (!destDir.exists()) destDir.mkdirs();
                File outFile = new File(destDir, displayName);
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
                if (low.endsWith(".sfz")) {
                    warning = "Arquivo .sfz importado. Para SFZ com subpastas de amostras, compacte a pasta em .zip!";
                }
                JSONObject rec = registerUserFile(items, outFile, timbreById);
                if (rec != null) added.add(rec);
            } else {
                return "{\"imported\":false,\"ok\":false,\"error\":\"Use .sfz, .sf2, .zip, .wav, .flac ou .ogg\"}";
            }

            if (added.isEmpty()) {
                return "{\"imported\":false,\"ok\":false,\"error\":\"Nenhum timbre encontrado no arquivo selecionado.\"}";
            }

            saveRawItems(configDir, items);
            syncUserTimbresIntoCatalog(configDir, timbreList, timbreById);

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("imported", true);
            out.put("imported_count", added.size());
            out.put("filename", displayName);
            if (!warning.isEmpty()) out.put("warning", warning);
            out.put("catalog", toCatalogJsonArray(timbreList));
            return out.toString();
        } catch (Throwable t) {
            Log.w(TAG, "importUri error", t);
            return "{\"imported\":false,\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t.getMessage())) + "}";
        }
    }

    private static void collectFallbackAudio(File dir, List<File> out) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) {
                collectFallbackAudio(f, out);
            } else {
                String n = f.getName().toLowerCase(Locale.US);
                if (n.endsWith(".wav") || n.endsWith(".flac") || n.endsWith(".ogg")) {
                    out.add(f);
                    return;
                }
            }
        }
    }

    private static JSONObject registerUserFile(JSONArray items, File file, Map<String, JSONObject> timbreById) throws Exception {
        String abs = file.getAbsolutePath();
        for (int i = 0; i < items.length(); i++) {
            JSONObject e = items.optJSONObject(i);
            if (e != null && abs.equals(e.optString("source_path", ""))) {
                return e;
            }
        }
        String fmt = detectFormat(abs);
        String stem = file.getName();
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        String modelName = stem.replace('_', ' ').trim();
        if (modelName.isEmpty()) modelName = "User Timbre";
        File parent = file.getParentFile();
        if ("sfz".equals(fmt) && parent != null) {
            String pName = parent.getName();
            if (!pName.equalsIgnoreCase("user_timbres") && !modelName.toLowerCase(Locale.US).contains(pName.toLowerCase(Locale.US))) {
                modelName = modelName + " (" + pName + ")";
            }
        }

        String baseSlug = cleanSlug(modelName);
        Set<String> usedIds = new HashSet<>(timbreById.keySet());
        for (int i = 0; i < items.length(); i++) {
            JSONObject e = items.optJSONObject(i);
            if (e != null) usedIds.add(e.optString("lib_id", ""));
        }
        String lid = CATEGORY_USER_KEY + "/" + baseSlug;
        int k = 2;
        while (usedIds.contains(lid)) {
            lid = CATEGORY_USER_KEY + "/" + baseSlug + "_" + k++;
        }

        int bank = 0;
        int prog = 0;
        if ("sf2".equals(fmt)) {
            int[] bp = readFirstSf2Preset(file);
            bank = bp[0];
            prog = bp[1];
        }
        long sizeBytes = "sfz".equals(fmt) && parent != null ? computeFolderAudioBytes(parent) : file.length();

        JSONObject rec = new JSONObject();
        rec.put("lib_id", lid);
        rec.put("model_name", modelName);
        rec.put("category_key", CATEGORY_USER_KEY);
        rec.put("category_name", CATEGORY_USER_NAME);
        rec.put("zone_title", "MEUS TIMBRES / SFZ");
        rec.put("source_path", abs);
        rec.put("source_format", fmt);
        rec.put("trim_db", 0.0);
        rec.put("size_bytes", sizeBytes);
        rec.put("bank", bank);
        rec.put("prog", prog);
        rec.put("created_at", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        items.put(rec);
        return rec;
    }

    private static long computeFolderAudioBytes(File dir) {
        long sum = 0;
        File[] list = dir.listFiles();
        if (list == null) return 0;
        for (File f : list) {
            if (f.isDirectory()) sum += computeFolderAudioBytes(f);
            else {
                String n = f.getName().toLowerCase(Locale.US);
                if (n.endsWith(".wav") || n.endsWith(".flac") || n.endsWith(".ogg") || n.endsWith(".sfz")) {
                    sum += f.length();
                }
            }
        }
        return sum;
    }

    private static int[] readFirstSf2Preset(File sf2File) {
        try (FileInputStream fis = new FileInputStream(sf2File)) {
            long len = sf2File.length();
            int readLen = (int) Math.min(len, 65536L);
            if (len > readLen) fis.skip(len - readLen);
            byte[] buf = new byte[readLen];
            int got = 0;
            while (got < readLen) {
                int r = fis.read(buf, got, readLen - got);
                if (r <= 0) break;
                got += r;
            }
            for (int i = 0; i <= got - 46; i++) {
                if (buf[i] == 'p' && buf[i + 1] == 'h' && buf[i + 2] == 'd' && buf[i + 3] == 'r') {
                    int sz = ByteBuffer.wrap(buf, i + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (sz >= 38 && i + 8 + 38 <= got) {
                        ByteBuffer rec = ByteBuffer.wrap(buf, i + 8, 38).order(ByteOrder.LITTLE_ENDIAN);
                        int prog = rec.getShort(20) & 0xFFFF;
                        int bank = rec.getShort(22) & 0xFFFF;
                        return new int[] { bank, prog };
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new int[] { 0, 0 };
    }

    public static String updateMeta(
            File configDir, String libId, String modelName, String categoryKey, double trimDb,
            List<JSONObject> timbreList, Map<String, JSONObject> timbreById) {
        JSONArray items = loadRawItems(configDir);
        boolean found = false;
        for (int i = 0; i < items.length(); i++) {
            JSONObject u = items.optJSONObject(i);
            if (u != null && libId.equals(u.optString("lib_id", ""))) {
                try {
                    if (modelName != null && !modelName.trim().isEmpty()) {
                        u.put("model_name", modelName.trim());
                    }
                    if (categoryKey != null && !categoryKey.trim().isEmpty()) {
                        u.put("category_key", categoryKey.trim());
                    }
                    double t = Math.max(-12.0, Math.min(12.0, trimDb));
                    u.put("trim_db", Math.round(t * 100.0) / 100.0);
                    found = true;
                } catch (Throwable ignored) {
                }
                break;
            }
        }
        if (!found) return "{\"ok\":false}";
        saveRawItems(configDir, items);
        syncUserTimbresIntoCatalog(configDir, timbreList, timbreById);
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("catalog", toCatalogJsonArray(timbreList));
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    public static String deleteTimbre(
            File configDir, String libId,
            List<JSONObject> timbreList, Map<String, JSONObject> timbreById) {
        JSONArray items = loadRawItems(configDir);
        JSONArray kept = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < items.length(); i++) {
            JSONObject u = items.optJSONObject(i);
            if (u != null && libId.equals(u.optString("lib_id", ""))) {
                removed = true;
                continue;
            }
            kept.put(u);
        }
        if (!removed) return "{\"ok\":false}";
        saveRawItems(configDir, kept);
        syncUserTimbresIntoCatalog(configDir, timbreList, timbreById);
        try {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("catalog", toCatalogJsonArray(timbreList));
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    private static JSONArray toCatalogJsonArray(List<JSONObject> timbreList) {
        JSONArray arr = new JSONArray();
        for (JSONObject obj : timbreList) {
            arr.put(obj);
        }
        return arr;
    }
}
