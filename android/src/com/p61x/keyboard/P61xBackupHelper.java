package com.p61x.keyboard;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetManager;
import android.net.Uri;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONObject;

/**
 * Handles portable 1-file .zip backup export/import (presets, controller profiles,
 * MIDI mappings, favorites, drum pad layout, and app state) plus non-destructive
 * seeding of bundled factory MIDI controller profiles.
 */
public final class P61xBackupHelper {
    private static final String TAG = "P61xConsole";
    public static final int REQ_EXPORT_BACKUP_ZIP = 1003;
    public static final int REQ_IMPORT_BACKUP_ZIP = 1004;
    private static final long MAX_JSON_ENTRY_BYTES = 16L * 1024L * 1024L;

    private P61xBackupHelper() {}

    /**
     * Copies any bundled factory controller profiles from assets/config_defaults/controller_profiles
     * into configDir/controller_profiles without overwriting existing user profiles or ui_mappings.json.
     */
    public static void seedFactoryControllerProfiles(Context ctx, File configDir) {
        if (ctx == null || configDir == null) return;
        try {
            AssetManager am = ctx.getAssets();
            String[] names = am.list("config_defaults/controller_profiles");
            if (names == null || names.length == 0) return;
            File outDir = new File(configDir, "controller_profiles");
            if (!outDir.exists()) {
                outDir.mkdirs();
            }
            byte[] buf = new byte[8192];
            for (String fname : names) {
                if (fname == null || !fname.endsWith(".json")) continue;
                File target = new File(outDir, fname);
                if (target.exists() && target.length() > 0) continue;
                try (InputStream in = am.open("config_defaults/controller_profiles/" + fname);
                     OutputStream out = new FileOutputStream(target)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } catch (Throwable inner) {
                    Log.w(TAG, "seedFactoryControllerProfiles skip " + fname + ": " + inner.getMessage());
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "seedFactoryControllerProfiles failed", t);
        }
    }

    public static void startExportDialog(Activity act) {
        if (act == null) return;
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date());
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, "P61x_Backup_" + stamp + ".zip");
            act.startActivityForResult(i, REQ_EXPORT_BACKUP_ZIP);
        } catch (Throwable t) {
            emitBackupResult(false, "export", "Não foi possível abrir o seletor de arquivo: " + t.getMessage());
        }
    }

    public static void startImportDialog(Activity act) {
        if (act == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
            act.startActivityForResult(i, REQ_IMPORT_BACKUP_ZIP);
        } catch (Throwable t) {
            emitBackupResult(false, "import", "Não foi possível abrir o seletor de backup: " + t.getMessage());
        }
    }

    public static boolean handleActivityResult(
            final Activity act, final P61xEngine engine, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_EXPORT_BACKUP_ZIP && requestCode != REQ_IMPORT_BACKUP_ZIP) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            emitBackupResult(false, requestCode == REQ_EXPORT_BACKUP_ZIP ? "export" : "import",
                    "Operação cancelada.");
            return true;
        }
        final Uri uri = data.getData();
        final boolean isExport = (requestCode == REQ_EXPORT_BACKUP_ZIP);
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (isExport) {
                    performExport(act, engine, uri);
                } else {
                    performImport(act, engine, uri);
                }
            }
        }, isExport ? "P61xBackupExport" : "P61xBackupImport").start();
        return true;
    }

    private static void performExport(Activity act, P61xEngine engine, Uri uri) {
        if (engine == null) {
            emitBackupResult(false, "export", "Motor ainda não inicializado.");
            return;
        }
        File configDir = engine.getConfigDirForPatch();
        if (configDir == null || !configDir.exists()) {
            emitBackupResult(false, "export", "Pasta de configuração indisponível.");
            return;
        }
        int count = 0;
        try (OutputStream os = act.getContentResolver().openOutputStream(uri);
             ZipOutputStream zos = os != null ? new ZipOutputStream(os) : null) {
            if (zos == null) {
                emitBackupResult(false, "export", "Falha ao abrir destino do backup.");
                return;
            }
            JSONObject manifest = new JSONObject();
            manifest.put("app", "P61x Console");
            manifest.put("format", 1);
            manifest.put("platform", "android");
            manifest.put("timestamp", System.currentTimeMillis());
            zos.putNextEntry(new ZipEntry("p61x_backup_manifest.json"));
            zos.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            count = addDirJsonToZip(configDir, configDir, "config/", zos);
            emitBackupResult(true, "export",
                    "Backup completo salvo com " + count + " arquivo(s) (.zip portátil PC/Android/Mac).");
        } catch (Throwable t) {
            Log.e(TAG, "Backup export failed", t);
            emitBackupResult(false, "export", "Erro ao exportar backup: " + t.getMessage());
        }
    }

    private static int addDirJsonToZip(File root, File dir, String prefix, ZipOutputStream zos) throws Exception {
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int count = 0;
        byte[] buf = new byte[8192];
        for (File f : files) {
            if (f.isDirectory()) {
                count += addDirJsonToZip(root, f, prefix, zos);
                continue;
            }
            if (!f.getName().toLowerCase(Locale.US).endsWith(".json")) continue;
            if (f.length() > MAX_JSON_ENTRY_BYTES) continue;
            String rel = root.toURI().relativize(f.toURI()).getPath().replace('\\', '/');
            if (rel.isEmpty() || rel.contains("..")) continue;
            zos.putNextEntry(new ZipEntry(prefix + rel));
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    zos.write(buf, 0, n);
                }
            }
            zos.closeEntry();
            count++;
        }
        return count;
    }

    private static void performImport(Activity act, P61xEngine engine, Uri uri) {
        if (engine == null) {
            emitBackupResult(false, "import", "Motor ainda não inicializado.");
            return;
        }
        File configDir = engine.getConfigDirForPatch();
        if (configDir == null) {
            emitBackupResult(false, "import", "Pasta de configuração indisponível.");
            return;
        }
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        String prevAudioDeviceId = P61xZoneManager.getSelectedAudioDeviceId();
        int prevBlockSize = engine.getHwBlockSizeForPatch();
        int imported = 0;

        try (InputStream is = act.getContentResolver().openInputStream(uri);
             ZipInputStream zis = is != null ? new ZipInputStream(is) : null) {
            if (zis == null) {
                emitBackupResult(false, "import", "Não foi possível ler o arquivo .zip.");
                return;
            }
            String canonicalRoot = configDir.getCanonicalPath() + File.separator;
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                while (name.startsWith("./")) name = name.substring(2);
                if (name.equals("p61x_backup_manifest.json")) continue;
                if (name.startsWith("config/")) {
                    name = name.substring("config/".length());
                }
                if (name.isEmpty() || name.contains("..") || name.startsWith("/") || !name.toLowerCase(Locale.US).endsWith(".json")) {
                    continue;
                }
                if (!isAllowedConfigRelPath(name)) {
                    continue;
                }
                byte[] bytes = readLimitedBytes(zis, MAX_JSON_ENTRY_BYTES);
                if (bytes == null) continue;
                String text = new String(bytes, StandardCharsets.UTF_8);
                // Validate JSON syntax before touching local disk
                if ("favorites.json".equals(name)) {
                    new org.json.JSONArray(text);
                } else {
                    JSONObject parsed = new JSONObject(text);
                    if ("app_state.json".equals(name)) {
                        // Keep current device's audio interface selection intact across cross-device restore
                        if (prevAudioDeviceId != null && !prevAudioDeviceId.isEmpty()) {
                            parsed.put("audio_device_id", prevAudioDeviceId);
                        } else {
                            parsed.remove("audio_device_id");
                        }
                        if (prevBlockSize > 0) {
                            parsed.put("hw_block_size", prevBlockSize);
                        }
                        text = parsed.toString(2);
                    }
                }
                File outFile = new File(configDir, name);
                if (!outFile.getCanonicalPath().startsWith(canonicalRoot)) {
                    continue;
                }
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(text.getBytes(StandardCharsets.UTF_8));
                }
                imported++;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Backup import failed", t);
            emitBackupResult(false, "import", "Erro ao restaurar backup: " + t.getMessage());
            return;
        }

        if (imported == 0) {
            emitBackupResult(false, "import", "Nenhum arquivo válido de preset ou perfil MIDI encontrado no .zip.");
            return;
        }

        seedFactoryControllerProfiles(act, configDir);
        try {
            String initialStateJson = engine.reloadAfterBackup();
            JSONObject ev = new JSONObject();
            ev.put("event", "backup_restored");
            ev.put("imported_count", imported);
            ev.put("state", new JSONObject(initialStateJson));
            P61xPatch.postEventToActiveUi(ev);
        } catch (Throwable t) {
            Log.w(TAG, "reloadAfterBackup partial warning", t);
        }
        emitBackupResult(true, "import",
                "Backup restaurado (" + imported + " arquivo(s)). Presets, perfis MIDI e favoritos atualizados!");
    }

    private static boolean isAllowedConfigRelPath(String rel) {
        if ("standalone_presets.json".equals(rel)
                || "app_state.json".equals(rel)
                || "ui_mappings.json".equals(rel)
                || "midi_mappings.json".equals(rel)
                || "favorites.json".equals(rel)
                || "drum_pads_state.json".equals(rel)
                || "drum_kits.json".equals(rel)
                || "controller_state.json".equals(rel)
                || "user_timbres.json".equals(rel)
                || "custom_catalog.json".equals(rel)) {
            return true;
        }
        return rel.startsWith("controller_profiles/") && !rel.substring("controller_profiles/".length()).contains("/");
    }

    private static byte[] readLimitedBytes(InputStream is, long maxBytes) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0L;
        int n;
        while ((n = is.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) return null;
            baos.write(buf, 0, n);
        }
        return baos.toByteArray();
    }

    private static void emitBackupResult(boolean ok, String action, String message) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("event", "backup_result");
            ev.put("ok", ok);
            ev.put("action", action);
            ev.put("message", message);
            P61xPatch.postEventToActiveUi(ev);
        } catch (Throwable ignored) {
        }
    }
}
