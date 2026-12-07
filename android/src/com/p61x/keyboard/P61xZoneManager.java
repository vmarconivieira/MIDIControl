package com.p61x.keyboard;

import android.util.Log;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONObject;

public final class P61xZoneManager {
    private static final String TAG = "P61xZoneManager";
    public static final int MAX_ZONES = 8;
    public static final int DEFAULT_MAX_ZONES = 6;
    public static final int DEFAULT_ACTIVE_ZONES = 4;

    private static volatile int maxZones = DEFAULT_MAX_ZONES;
    private static volatile int activeZoneCount = DEFAULT_ACTIVE_ZONES;
    private static final int[] ZONE_CHANNELS = new int[] { 1, 1, 1, 1, 1, 1, 1, 1 };
    private static final int[] ZONE_VELOCITY_CURVES = new int[] { 0, 0, 0, 0, 0, 0, 0, 0 };
    private static final double[] ZONE_TRIM_DBS = new double[] { 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0 };
    private static volatile boolean[] ZONE_HAS_LIB = new boolean[MAX_ZONES];
    private static volatile boolean patchRemainEnabled = true;
    private static volatile String selectedAudioDeviceId = "";
    public static final String[] ZONE_ACTIVE_PATHS = new String[] { "", "", "", "", "", "", "", "" };
    public static final float[] LAST_ZONE_PEAKS = new float[MAX_ZONES];

    private P61xZoneManager() {}

    public static int getMaxZones() {
        return maxZones;
    }

    public static int setMaxZones(int mzRaw) {
        int mz = mzRaw <= 4 ? 4 : (mzRaw <= 6 ? 6 : 8);
        maxZones = mz;
        if (activeZoneCount > mz) {
            activeZoneCount = mz;
        }
        return mz;
    }

    public static int getActiveZoneCount() {
        return activeZoneCount;
    }

    public static int setActiveZoneCountState(int count) {
        int c = Math.max(4, Math.min(maxZones, count));
        activeZoneCount = c;
        return c;
    }

    public static int getZoneChannel(int z) {
        if (z < 0 || z >= MAX_ZONES) return 1;
        return ZONE_CHANNELS[z];
    }

    public static int setZoneChannelState(int z, int ch) {
        int clamped = Math.max(0, Math.min(16, ch));
        if (z >= 0 && z < MAX_ZONES) {
            ZONE_CHANNELS[z] = clamped;
        }
        return clamped;
    }

    public static void setZoneHasLib(int z, boolean hasLib) {
        if (z >= 0 && z < MAX_ZONES) {
            ZONE_HAS_LIB[z] = hasLib;
        }
    }

    public static boolean isZoneEnabledEffective(int z) {
        return z >= 0 && z < activeZoneCount && ZONE_HAS_LIB[z];
    }

    public static boolean isAnyActiveZoneOnChannel10() {
        int limit = Math.min(MAX_ZONES, activeZoneCount);
        for (int z = 0; z < limit; z++) {
            if (ZONE_CHANNELS[z] == 10) {
                return true;
            }
        }
        return false;
    }

    public static JSONArray getChannelsJsonArray() {
        JSONArray arr = new JSONArray();
        for (int z = 0; z < MAX_ZONES; z++) {
            arr.put(ZONE_CHANNELS[z]);
        }
        return arr;
    }

    public static int getZoneVelocityCurve(int z) {
        if (z < 0 || z >= MAX_ZONES) return 0;
        return ZONE_VELOCITY_CURVES[z];
    }

    public static int setZoneVelocityCurveState(int z, int curve) {
        if (z < 0 || z >= MAX_ZONES) return 0;
        int c = Math.max(0, Math.min(3, curve));
        ZONE_VELOCITY_CURVES[z] = c;
        return c;
    }

    public static JSONArray getVelocityCurvesJsonArray() {
        JSONArray arr = new JSONArray();
        for (int z = 0; z < MAX_ZONES; z++) {
            arr.put(ZONE_VELOCITY_CURVES[z]);
        }
        return arr;
    }

    public static double setZoneTrimDbState(int z, double dbTrim) {
        if (z < 0 || z >= MAX_ZONES) return 0.0;
        double clamped = Math.max(-12.0, Math.min(12.0, dbTrim));
        ZONE_TRIM_DBS[z] = clamped;
        return clamped;
    }

    public static JSONArray getTrimDbsJsonArray() {
        JSONArray arr = new JSONArray();
        try {
            for (int z = 0; z < MAX_ZONES; z++) {
                arr.put(ZONE_TRIM_DBS[z]);
            }
        } catch (Throwable ignored) {
        }
        return arr;
    }

    public static boolean isPatchRemainEnabled() {
        return patchRemainEnabled;
    }

    public static boolean setPatchRemainEnabledState(boolean en) {
        patchRemainEnabled = en;
        return patchRemainEnabled;
    }

    public static String getSelectedAudioDeviceId() {
        return selectedAudioDeviceId != null ? selectedAudioDeviceId : "";
    }

    public static void setSelectedAudioDeviceIdState(String devId) {
        selectedAudioDeviceId = devId != null ? devId.trim() : "";
    }

    public static void padAllBanksTo8Zones(JSONObject banks) {
        if (banks == null) return;
        try {
            Iterator<String> it = banks.keys();
            while (it.hasNext()) {
                String bname = it.next();
                JSONArray plist = banks.optJSONArray(bname);
                if (plist == null) continue;
                for (int i = 0; i < plist.length(); i++) {
                    JSONObject p = plist.optJSONObject(i);
                    if (p != null) {
                        padPreset(p);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "padAllBanksTo8Zones failed", t);
        }
    }

    public static void padPreset(JSONObject p) {
        if (p == null) return;
        try {
            padStringArray(p, "libs", "");
            padStringArray(p, "zone_names", "Zona Livre");
            padStringArray(p, "zone_models", "");
            padIntArray(p, "volumes", 90);
            padBoolArray(p, "mutes", false);
            padIntArray(p, "rev", 50);
            padIntArray(p, "dly", 18);
            padIntArray(p, "transposes", 0);
            padIntArray(p, "key_lows", 21);
            padIntArray(p, "key_his", 108);
            padIntArray(p, "pans", 64);
            padIntArray(p, "cutoffs", 127);
            padIntArray(p, "resonances", 0);
            padIntArray(p, "tones", 64);
            padIntArray(p, "chorus_ccs", 0);
            padIntArray(p, "chorus", 0);
            padIntArray(p, "attack_ccs", 64);
            padIntArray(p, "release_ccs", 64);
            padBoolArray(p, "sustain_enables", true);
            padIntArray(p, "channels", 1);
            padIntArray(p, "velocity_curves", 0);
            padDoubleArray(p, "trim_dbs", 0.0);

            JSONArray eqs = p.optJSONArray("eqs");
            if (eqs == null) {
                eqs = new JSONArray();
                p.put("eqs", eqs);
            }
            while (eqs.length() < MAX_ZONES) {
                JSONArray row = new JSONArray();
                for (int b = 0; b < 5; b++) row.put(0.0);
                eqs.put(row);
            }

            int zc = p.optInt("zone_count", DEFAULT_ACTIVE_ZONES);
            JSONArray libs = p.optJSONArray("libs");
            if (libs != null) {
                for (int z = DEFAULT_ACTIVE_ZONES; z < Math.min(MAX_ZONES, libs.length()); z++) {
                    if (!libs.optString(z, "").trim().isEmpty()) {
                        zc = Math.max(zc, z + 1);
                    }
                }
            }
            p.put("zone_count", Math.max(DEFAULT_ACTIVE_ZONES, Math.min(MAX_ZONES, zc)));
        } catch (Throwable t) {
            Log.w(TAG, "padPreset failed", t);
        }
    }

    public static int computeActiveZoneCount(JSONObject preset) {
        if (preset == null) return DEFAULT_ACTIVE_ZONES;
        int zc = preset.optInt("zone_count", DEFAULT_ACTIVE_ZONES);
        JSONArray libs = preset.optJSONArray("libs");
        int cap = maxZones;
        if (libs != null) {
            for (int z = DEFAULT_ACTIVE_ZONES; z < Math.min(cap, libs.length()); z++) {
                if (!libs.optString(z, "").trim().isEmpty()) {
                    zc = Math.max(zc, z + 1);
                }
            }
        }
        return Math.max(DEFAULT_ACTIVE_ZONES, Math.min(cap, zc));
    }

    public static void ensureIntArray(JSONObject preset, String key, int idx, int val, int defVal) {
        if (preset == null || idx < 0 || idx >= MAX_ZONES) return;
        try {
            JSONArray arr = padIntArray(preset, key, defVal);
            arr.put(idx, val);
        } catch (Throwable ignored) {
        }
    }

    public static void ensureBoolArray(JSONObject preset, String key, int idx, boolean val, boolean defVal) {
        if (preset == null || idx < 0 || idx >= MAX_ZONES) return;
        try {
            JSONArray arr = padBoolArray(preset, key, defVal);
            arr.put(idx, val);
        } catch (Throwable ignored) {
        }
    }

    public static void ensureStringArray(JSONObject preset, String key, int idx, String val, String defVal) {
        if (preset == null || idx < 0 || idx >= MAX_ZONES) return;
        try {
            JSONArray arr = padStringArray(preset, key, defVal);
            arr.put(idx, val != null ? val : defVal);
        } catch (Throwable ignored) {
        }
    }

    public static void ensureEqBandRow(JSONObject preset, int z, float b0, float b1, float b2, float b3, float b4) {
        if (preset == null || z < 0 || z >= MAX_ZONES) return;
        try {
            padPreset(preset);
            JSONArray eqs = preset.optJSONArray("eqs");
            if (eqs != null) {
                JSONArray row = new JSONArray();
                row.put(Math.round(b0 * 10.0f) / 10.0f);
                row.put(Math.round(b1 * 10.0f) / 10.0f);
                row.put(Math.round(b2 * 10.0f) / 10.0f);
                row.put(Math.round(b3 * 10.0f) / 10.0f);
                row.put(Math.round(b4 * 10.0f) / 10.0f);
                eqs.put(z, row);
            }
        } catch (Throwable ignored) {
        }
    }

    public static String computeActiveTag(JSONObject preset, int activeZ) {
        if (preset == null) return "";
        JSONArray models = preset.optJSONArray("zone_models");
        JSONArray mutes = preset.optJSONArray("mutes");
        if (models == null) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        int limit = Math.min(activeZ, models.length());
        for (int z = 0; z < limit; z++) {
            boolean muted = mutes != null && mutes.optBoolean(z, false);
            String m = models.optString(z, "").trim();
            if (!muted && !m.isEmpty()) {
                if (count > 0) sb.append(" + ");
                sb.append(m);
                count++;
                if (count >= 3) break;
            }
        }
        return sb.toString();
    }

    private static JSONArray padStringArray(JSONObject p, String key, String defVal) throws Exception {
        JSONArray arr = p.optJSONArray(key);
        if (arr == null) {
            arr = new JSONArray();
            p.put(key, arr);
        }
        while (arr.length() < MAX_ZONES) {
            arr.put(defVal);
        }
        return arr;
    }

    private static JSONArray padIntArray(JSONObject p, String key, int defVal) throws Exception {
        JSONArray arr = p.optJSONArray(key);
        if (arr == null) {
            arr = new JSONArray();
            p.put(key, arr);
        }
        while (arr.length() < MAX_ZONES) {
            arr.put(defVal);
        }
        return arr;
    }

    private static JSONArray padDoubleArray(JSONObject p, String key, double defVal) throws Exception {
        JSONArray arr = p.optJSONArray(key);
        if (arr == null) {
            arr = new JSONArray();
            p.put(key, arr);
        }
        while (arr.length() < MAX_ZONES) {
            arr.put(defVal);
        }
        return arr;
    }

    public static void ensureDoubleArray(JSONObject preset, String key, int idx, double val, double defVal) {
        if (preset == null || idx < 0 || idx >= MAX_ZONES) return;
        try {
            JSONArray arr = padDoubleArray(preset, key, defVal);
            arr.put(idx, val);
        } catch (Throwable ignored) {
        }
    }

    private static JSONArray padBoolArray(JSONObject p, String key, boolean defVal) throws Exception {
        JSONArray arr = p.optJSONArray(key);
        if (arr == null) {
            arr = new JSONArray();
            p.put(key, arr);
        }
        while (arr.length() < MAX_ZONES) {
            arr.put(defVal);
        }
        return arr;
    }
}
