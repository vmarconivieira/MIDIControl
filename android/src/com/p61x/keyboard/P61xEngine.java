package com.p61x.keyboard;

import android.app.ActivityManager;
import android.content.Context;
import android.net.Uri;
import android.util.Log;
import java.io.File;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public final class P61xEngine {
    private static final int[] KEY_SEMITONES = new int[12];

    private final Context ctx = null;
    private final File padPcmDir = null;
    private final Object engineLock = new Object();
    private File configDir;
    private JSONObject banks;
    private String currentBank;
    private int currentPresetIndex;
    private List<String> favorites;
    private LinkedHashMap<String, Integer> loadedSfids;
    private final String[] zoneActivePaths = null;
    private final float[] lastZonePeaks = null;
    private float[] lastPadPeaks;
    private float[] lastDrumPeaks;
    private float lastSynthMasterPeak;
    private float lastPadMasterPeak;
    private float lastMasterPeak;
    private int activeVoices;
    private boolean streamActive;
    private int tickCounter;
    private boolean lastVuNonZero;
    private float revRoom;
    private float revDamp;
    private float revLevel;
    private float dlyFb;
    private float dlyLevel;
    private JSONObject uiMappings;
    private UsbMidiController midiController;
    private String activeControllerProfile;
    private String uiTheme;
    private volatile long dspPtr;
    private volatile int hwBlockSize;
    private volatile int hwSampleRate;
    private volatile double latencyMs;
    private volatile boolean padReady;
    private final File customSf2Dir = null;
    private final File customDrumDir = null;
    private final List<JSONObject> drumCatalog = null;
    private final List<JSONObject> drumPads = null;
    private final List<JSONObject> timbreList = null;
    private final Map<String, JSONObject> timbreById = null;

    public void initialize() {}
    public void onResume() {}
    public void shutdown() {}
    public long getDspPtr() { return this.dspPtr; }
    public String getPadStateJson() { return "{}"; }
    public void saveUiMappings(String jsonMappings) {}

    public String getDrumPadsStateJson() {
        synchronized (this.engineLock) {
            return P61xOctapadHelper.getStateJson(this.configDir, this.drumPads, this.drumCatalog);
        }
    }

    private void syncPadToDsp() {}
    private float[] readCachedFloatPcm(File f) { return null; }
    private void writeCachedFloatPcm(File f, float[] data) {}
    private void loadAllContinuousPads$orig() {}
    private void initDrumPads$orig() {}
    private void loadCatalogAndBanks() {}
    private String getInitialStateJson$orig() { return "{}"; }
    private void saveAppState$orig() {}
    private void emit(JSONObject ev) {}
    private JSONObject findTimbreEntry(String libId) { return null; }
    private JSONObject getCurrentPresetObj() { return null; }
    private String resolveAndExtractSf2(JSONObject entry) { return null; }
    private String readFileString(File f) { return null; }
    private void writeFileString(File f, String content) {}
    private static JSONArray toJsonArr(float[] arr) { return new JSONArray(); }

    private void initDrumPads() {
        try {
            initDrumPads$orig();
        } catch (Throwable t) {
            Log.w("P61xConsole", "initDrumPads$orig warning", t);
        }
        int sr = this.hwSampleRate > 8000 ? this.hwSampleRate : 48000;
        P61xOctapadHelper.upgradeDrumPadsTo16(
                this.ctx, this.configDir, this.customDrumDir, this.dspPtr, sr,
                this.drumCatalog, this.drumPads);
    }

    private void saveDrumPadsState() {
        P61xOctapadHelper.saveState(this.configDir, this.drumPads);
    }

    void fixPadSemitonesForPatch() {
        int[] ks = KEY_SEMITONES;
        if (ks != null && ks.length == 12) {
            // Align Android pad semitone offsets with Windows P61x reference
            // (C=0 -> 1.0x native pitch instead of -12 / 0.5x sub-octave shift)
            int[] fixed = new int[] { 0, 1, 2, 3, 4, 5, 6, -5, -4, -3, -2, -1 };
            System.arraycopy(fixed, 0, ks, 0, 12);
        }
    }

    private void loadAllContinuousPads() {
        try {
            fixPadSemitonesForPatch();
            P61xAudioHelper.purgeLegacyPadCache(this.padPcmDir);

            int sr = this.hwSampleRate > 8000 ? this.hwSampleRate : 48000;
            int expectedFrames = P61xAudioHelper.expectedPadFramesForRate(sr);
            boolean anyLoaded = false;

            for (int i = 0; i < 4; i++) {
                long ptr = this.dspPtr;
                if (ptr == 0L) return;

                File cacheFile = new File(this.padPcmDir, "pad_layer_" + i + "_" + sr + "_v3.f32");
                float[] pcm = readCachedFloatPcm(cacheFile);
                if (pcm != null) {
                    int cachedFrames = pcm.length / 2;
                    if (Math.abs(cachedFrames - expectedFrames) > 256) {
                        pcm = null;
                    }
                }

                if (pcm == null) {
                    AudioDecoder.DecodedPcm dec = AudioDecoder.decodeAssetAudio(
                            this.ctx, "pad_loops/pad_layer_" + i + ".ogg", sr, false);
                    if (dec != null && dec.interleavedLr != null && dec.frames > 16) {
                        pcm = P61xAudioHelper.ensurePadFrameCount(
                                dec.interleavedLr, dec.frames, expectedFrames, i, sr);
                        if (pcm != null && pcm.length >= 32) {
                            writeCachedFloatPcm(cacheFile, pcm);
                        }
                    }
                }

                ptr = this.dspPtr;
                if (pcm != null && pcm.length >= 32 && ptr != 0L) {
                    NativeDsp.nativeSetPadLayer(ptr, i, pcm, pcm.length / 2);
                    anyLoaded = true;
                }
            }

            this.padReady = anyLoaded;
            syncPadToDsp();
        } catch (Throwable t) {
            Log.w("P61xConsole", "Validated loadAllContinuousPads failed, falling back", t);
            try {
                loadAllContinuousPads$orig();
            } catch (Throwable t2) {
                Log.w("P61xConsole", "loadAllContinuousPads$orig fallback failed", t2);
            }
        }
    }

    Context getContextForPatch() {
        return this.ctx;
    }

    File getConfigDirForPatch() {
        return this.configDir;
    }

    long getDspPtrForPatch() {
        return this.dspPtr;
    }

    int getHwBlockSizeForPatch() {
        return this.hwBlockSize;
    }

    int getHwSampleRateForPatch() {
        return this.hwSampleRate;
    }

    double getLatencyMsForPatch() {
        return this.latencyMs;
    }

    String applyAudioConfigForPatch(String deviceId, int blockSize) {
        synchronized (this.engineLock) {
            int clamped = Math.max(128, Math.min(1024, blockSize));
            this.hwBlockSize = clamped;
            String cleanDev = (deviceId == null || "auto".equalsIgnoreCase(deviceId.trim())) ? "" : deviceId.trim();
            P61xZoneManager.setSelectedAudioDeviceIdState(cleanDev);
            long ptr = this.dspPtr;
            if (ptr != 0L) {
                NativeDsp.nativeStopStream(ptr);
                double lat = NativeDsp.nativeStartStreamDevice(ptr, cleanDev, (double) this.hwSampleRate, this.hwBlockSize);
                if (lat <= 0.0 && !cleanDev.isEmpty()) {
                    lat = NativeDsp.nativeStartStreamDevice(ptr, "", (double) this.hwSampleRate, this.hwBlockSize);
                    if (lat > 0.0) {
                        cleanDev = "";
                        P61xZoneManager.setSelectedAudioDeviceIdState("");
                    }
                }
                if (lat > 0.0) {
                    this.latencyMs = lat;
                    this.streamActive = true;
                }
            }
            saveAppState();
            return "{\"ok\":true,\"block_size\":" + this.hwBlockSize
                    + ",\"latency_ms\":" + this.latencyMs
                    + ",\"device_id\":" + JSONObject.quote(cleanDev) + "}";
        }
    }

    String applyAudioBlockSizeForPatch(int blockSize) {
        return applyAudioConfigForPatch(P61xZoneManager.getSelectedAudioDeviceId(), blockSize);
    }

    public String selectAudioConfig(String deviceId, int blockSize) {
        return P61xAudioHelper.selectAudioConfig(this, deviceId, blockSize);
    }

    // -------------------------------------------------------------------------
    // Upgraded Multi-Zone (4..8 Zones), Channel Routing, 9h Delay & 0-CC Defaults
    // -------------------------------------------------------------------------
    private void loadPersistedState() {
        synchronized (this.engineLock) {
            for (int i = 0; i < P61xZoneManager.MAX_ZONES; i++) {
                P61xZoneManager.ZONE_ACTIVE_PATHS[i] = "";
                P61xZoneManager.LAST_ZONE_PEAKS[i] = 0.0f;
                if (this.zoneActivePaths != null && i < this.zoneActivePaths.length) {
                    this.zoneActivePaths[i] = "";
                }
                if (this.lastZonePeaks != null && i < this.lastZonePeaks.length) {
                    this.lastZonePeaks[i] = 0.0f;
                }
            }

            try {
                File uiFile = new File(this.configDir, "ui_mappings.json");
                String uiRaw = readFileString(uiFile);
                if (uiRaw != null && !uiRaw.trim().isEmpty()) {
                    this.uiMappings = new JSONObject(uiRaw);
                } else {
                    this.uiMappings = new JSONObject();
                }
            } catch (Throwable t) {
                this.uiMappings = new JSONObject();
            }

            try {
                File favFile = new File(this.configDir, "favorites.json");
                String favRaw = readFileString(favFile);
                if (this.favorites != null) {
                    this.favorites.clear();
                    if (favRaw != null && !favRaw.trim().isEmpty()) {
                        JSONArray favArr = new JSONArray(favRaw);
                        for (int i = 0; i < favArr.length(); i++) {
                            String id = favArr.optString(i, "").trim();
                            if (!id.isEmpty()) {
                                this.favorites.add(id);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            float dlyLevelCfg = 0.27f;
            int maxZonesCfg = P61xZoneManager.DEFAULT_MAX_ZONES;
            boolean patchRemainCfg = true;
            String audioDevCfg = "";

            P61xBackupHelper.seedFactoryControllerProfiles(this.ctx, this.configDir);

            try {
                File appFile = new File(this.configDir, "app_state.json");
                String appRaw = readFileString(appFile);
                if (appRaw != null && !appRaw.trim().isEmpty()) {
                    JSONObject st = new JSONObject(appRaw);
                    this.uiTheme = st.optString("ui_theme", "modern");
                    this.currentBank = st.optString("current_bank", "0 - Live Rig");
                    this.currentPresetIndex = st.optInt("current_preset_index", 0);
                    this.activeControllerProfile = st.optString("active_controller_profile", "");
                    this.revRoom = (float) st.optDouble("rev_room", 0.84);
                    this.revDamp = (float) st.optDouble("rev_damp", 0.28);
                    this.revLevel = (float) st.optDouble("rev_level", 1.10);
                    this.dlyFb = (float) st.optDouble("dly_feedback", 0.22);
                    dlyLevelCfg = (float) st.optDouble("dly_level", 0.27);
                    maxZonesCfg = st.optInt("max_zones", P61xZoneManager.DEFAULT_MAX_ZONES);
                    patchRemainCfg = st.optBoolean("patch_remain", true);
                    audioDevCfg = st.optString("audio_device_id", "");
                }
            } catch (Throwable ignored) {
            }
            this.dlyLevel = dlyLevelCfg;
            P61xZoneManager.setMaxZones(maxZonesCfg);
            P61xZoneManager.setPatchRemainEnabledState(patchRemainCfg);
            P61xZoneManager.setSelectedAudioDeviceIdState(audioDevCfg);

            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetMasterFx(
                        this.dspPtr, this.revRoom, this.revDamp, this.revLevel, this.dlyFb, this.dlyLevel);
                NativeDsp.nativeSetPatchRemain(this.dspPtr, patchRemainCfg ? 1 : 0);
            }

            P61xZoneManager.padAllBanksTo8Zones(this.banks);
            P61xUserTimbreHelper.syncUserTimbresIntoCatalog(this.configDir, this.timbreList, this.timbreById);

            if (this.banks != null && (this.currentBank == null || !this.banks.has(this.currentBank))) {
                if (this.banks.has("0 - Live Rig")) {
                    this.currentBank = "0 - Live Rig";
                } else {
                    Iterator<String> ks = this.banks.keys();
                    if (ks.hasNext()) {
                        this.currentBank = ks.next();
                    }
                }
                this.currentPresetIndex = 0;
            }
        }
    }

    private void saveAppState() {
        saveAppState$orig();
        try {
            File appFile = new File(this.configDir, "app_state.json");
            String raw = readFileString(appFile);
            JSONObject obj = (raw != null && !raw.trim().isEmpty()) ? new JSONObject(raw) : new JSONObject();
            obj.put("max_zones", P61xZoneManager.getMaxZones());
            obj.put("patch_remain", P61xZoneManager.isPatchRemainEnabled());
            obj.put("audio_device_id", P61xZoneManager.getSelectedAudioDeviceId());
            writeFileString(appFile, obj.toString());
        } catch (Throwable t) {
            Log.w("P61xConsole", "saveAppState max_zones failed", t);
        }
    }

    private int loadSoundfontLruLocked(String sf2Path) {
        if (this.dspPtr == 0L || sf2Path == null || sf2Path.isEmpty()) {
            return -1;
        }
        Integer existing = this.loadedSfids.get(sf2Path);
        if (existing != null && existing.intValue() > 0) {
            this.loadedSfids.remove(sf2Path);
            this.loadedSfids.put(sf2Path, existing);
            return existing.intValue();
        }

        long maxBytes = 384L * 1024L * 1024L;
        try {
            if (this.ctx != null) {
                ActivityManager am = (ActivityManager) this.ctx.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                    am.getMemoryInfo(mi);
                    if (mi.totalMem > 0L) {
                        long budget = (mi.totalMem * 28L) / 100L;
                        maxBytes = Math.max(256L * 1024L * 1024L, Math.min(900L * 1024L * 1024L, budget));
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        long incomingBytes = 0L;
        try {
            File incoming = new File(sf2Path);
            if (incoming.exists()) incomingBytes = incoming.length();
        } catch (Throwable ignored) {
        }

        long residentBytes = 0L;
        for (String p : this.loadedSfids.keySet()) {
            try {
                File f = new File(p);
                if (f.exists()) residentBytes += f.length();
            } catch (Throwable ignored) {
            }
        }

        while ((residentBytes + incomingBytes > maxBytes || this.loadedSfids.size() >= 12)
                && !this.loadedSfids.isEmpty()) {
            String evictPath = null;
            for (Map.Entry<String, Integer> entry : this.loadedSfids.entrySet()) {
                String candidate = entry.getKey();
                Integer candSfid = entry.getValue();
                boolean active = false;
                for (String act : P61xZoneManager.ZONE_ACTIVE_PATHS) {
                    if (candidate.equals(act)) {
                        active = true;
                        break;
                    }
                }
                if (!active && candSfid != null && candSfid.intValue() > 0) {
                    if (NativeDsp.nativeIsSfidInUse(this.dspPtr, candSfid.intValue()) != 0) {
                        active = true;
                    }
                }
                if (!active) {
                    evictPath = candidate;
                    break;
                }
            }
            if (evictPath == null) {
                break;
            }
            try {
                File ef = new File(evictPath);
                if (ef.exists()) residentBytes = Math.max(0L, residentBytes - ef.length());
            } catch (Throwable ignored) {
            }
            Integer oldSfid = this.loadedSfids.remove(evictPath);
            if (oldSfid != null && oldSfid.intValue() > 0) {
                NativeDsp.nativeUnloadSoundfont(this.dspPtr, oldSfid.intValue());
            }
        }

        int sfid = NativeDsp.nativeLoadSoundfont(this.dspPtr, sf2Path);
        if (sfid > 0) {
            this.loadedSfids.put(sf2Path, Integer.valueOf(sfid));
        }
        return sfid;
    }

    private void savePresetArrVal(String key, int z, int val) {
        if (z < 0 || z >= P61xZoneManager.MAX_ZONES) return;
        JSONObject p = getCurrentPresetObj();
        if (p == null) return;
        int defVal = 0;
        if ("volumes".equals(key)) defVal = 90;
        else if ("key_his".equals(key)) defVal = 108;
        else if ("key_lows".equals(key)) defVal = 21;
        else if ("cutoffs".equals(key)) defVal = 127;
        else if ("pans".equals(key) || "tones".equals(key) || "attack_ccs".equals(key) || "release_ccs".equals(key)) defVal = 64;
        else if ("rev".equals(key)) defVal = 50;
        else if ("dly".equals(key)) defVal = 18;
        else if ("channels".equals(key)) defVal = 1;
        P61xZoneManager.ensureIntArray(p, key, z, val, defVal);
    }

    private void tickTelemetryAndWatchdog() {
        long ptr = this.dspPtr;
        if (ptr == 0L) return;

        float[] rawZ = new float[P61xZoneManager.MAX_ZONES];
        float[] rawP = new float[5];
        float[] rawD = new float[P61xOctapadHelper.MAX_PADS];
        float[] misc = new float[6];
        NativeDsp.nativeGetTelemetry(ptr, rawZ, rawP, rawD, misc);

        this.streamActive = misc[4] > 0.5f;
        this.activeVoices = Math.round(misc[3]);
        this.tickCounter++;

        if (!this.streamActive && (this.tickCounter % 10) == 0) {
            try {
                String targetDev = P61xZoneManager.getSelectedAudioDeviceId();
                double lat = NativeDsp.nativeStartStreamDevice(ptr, targetDev, (double) this.hwSampleRate, this.hwBlockSize);
                if (lat <= 0.0 && targetDev != null && !targetDev.isEmpty()) {
                    lat = NativeDsp.nativeStartStreamDevice(ptr, "", (double) this.hwSampleRate, this.hwBlockSize);
                }
                if (lat > 0.0) {
                    this.latencyMs = lat;
                    this.streamActive = true;
                }
            } catch (Throwable ignored) {
            }
        }

        boolean anyVu = this.activeVoices > 0;
        for (int z = 0; z < P61xZoneManager.MAX_ZONES; z++) {
            float v = Math.max(rawZ[z], P61xZoneManager.LAST_ZONE_PEAKS[z] * 0.72f);
            P61xZoneManager.LAST_ZONE_PEAKS[z] = v;
            if (this.lastZonePeaks != null && z < this.lastZonePeaks.length) {
                this.lastZonePeaks[z] = v;
            }
            if (v > 0.002f) anyVu = true;
        }
        for (int p = 0; p < Math.min(5, this.lastPadPeaks.length); p++) {
            float v = Math.max(rawP[p], this.lastPadPeaks[p] * 0.72f);
            this.lastPadPeaks[p] = v;
            if (v > 0.002f) anyVu = true;
        }
        for (int d = 0; d < P61xOctapadHelper.MAX_PADS; d++) {
            float v = Math.max(rawD[d], P61xOctapadHelper.LAST_DRUM_PEAKS[d] * 0.72f);
            P61xOctapadHelper.LAST_DRUM_PEAKS[d] = v;
            if (this.lastDrumPeaks != null && d < this.lastDrumPeaks.length) {
                this.lastDrumPeaks[d] = v;
            }
            if (v > 0.002f) anyVu = true;
        }
        this.lastSynthMasterPeak = Math.max(misc[0], this.lastSynthMasterPeak * 0.72f);
        this.lastPadMasterPeak = Math.max(misc[1], this.lastPadMasterPeak * 0.72f);
        this.lastMasterPeak = Math.max(misc[2], this.lastMasterPeak * 0.72f);
        if (this.lastMasterPeak > 0.002f) anyVu = true;

        if (!anyVu && !this.lastVuNonZero && (this.tickCounter % 8) != 0) {
            return;
        }
        this.lastVuNonZero = anyVu;

        try {
            JSONObject ev = new JSONObject();
            ev.put("event", "vu_telemetry");
            ev.put("zone_vu", toJsonArr(P61xZoneManager.LAST_ZONE_PEAKS));
            ev.put("pad_vu", toJsonArr(this.lastPadPeaks));
            ev.put("drum_vu", toJsonArr(P61xOctapadHelper.LAST_DRUM_PEAKS));
            ev.put("drum_pad_count", P61xOctapadHelper.getOctapadCount());
            ev.put("synth_master_vu", (double) this.lastSynthMasterPeak);
            ev.put("pad_master_vu", (double) this.lastPadMasterPeak);
            ev.put("master_vu", (double) this.lastMasterPeak);
            ev.put("active_voices", this.activeVoices);
            ev.put("latency_ms", this.latencyMs);
            ev.put("stream_active", this.streamActive);
            ev.put("engine_health", P61xOctapadHelper.getEngineHealthJsonObj(ptr));
            emit(ev);
        } catch (Throwable ignored) {
        }
    }

    public String getInitialStateJson() {
        try {
            P61xUserTimbreHelper.syncUserTimbresIntoCatalog(this.configDir, this.timbreList, this.timbreById);
            JSONObject obj = new JSONObject(getInitialStateJson$orig());
            obj.put("max_zones", P61xZoneManager.getMaxZones());
            obj.put("active_zones", P61xZoneManager.getActiveZoneCount());
            obj.put("midi_channels", P61xZoneManager.getChannelsJsonArray());
            obj.put("velocity_curves", P61xZoneManager.getVelocityCurvesJsonArray());
            obj.put("trim_dbs", P61xZoneManager.getTrimDbsJsonArray());
            obj.put("octapad_count", P61xOctapadHelper.getOctapadCount());
            obj.put("drum_pads", new JSONObject(P61xOctapadHelper.getStateJson(this.configDir, this.drumPads, this.drumCatalog)));
            obj.put("engine_health", P61xOctapadHelper.getEngineHealthJsonObj(this.dspPtr));
            obj.put("patch_remain", P61xZoneManager.isPatchRemainEnabled());
            return obj.toString();
        } catch (Throwable t) {
            return getInitialStateJson$orig();
        }
    }

    public void applyPreset(String bankName, int presetIdx) {
        synchronized (this.engineLock) {
            if (this.banks != null && bankName != null && this.banks.has(bankName)) {
                this.currentBank = bankName;
            }
            JSONArray plist = this.banks != null ? this.banks.optJSONArray(this.currentBank) : null;
            if (plist == null || plist.length() == 0) {
                return;
            }
            this.currentPresetIndex = Math.max(0, Math.min(plist.length() - 1, presetIdx));
            JSONObject preset = plist.optJSONObject(this.currentPresetIndex);
            if (preset == null) {
                return;
            }
            P61xZoneManager.padPreset(preset);

            long ptr = this.dspPtr;
            boolean patchRemain = P61xZoneManager.isPatchRemainEnabled();
            if (ptr != 0L) {
                NativeDsp.nativeSetBpm(ptr, (float) preset.optDouble("bpm", 120.0));
                if (patchRemain) {
                    NativeDsp.nativeBeginPresetSwitch(ptr);
                }
            }

            int activeZ = P61xZoneManager.computeActiveZoneCount(preset);
            P61xZoneManager.setActiveZoneCountState(activeZ);

            JSONArray libs = preset.optJSONArray("libs");
            JSONArray vols = preset.optJSONArray("volumes");
            JSONArray mutes = preset.optJSONArray("mutes");
            JSONArray revs = preset.optJSONArray("rev");
            JSONArray dlys = preset.optJSONArray("dly");
            JSONArray transposes = preset.optJSONArray("transposes");
            JSONArray keyLows = preset.optJSONArray("key_lows");
            JSONArray keyHis = preset.optJSONArray("key_his");
            JSONArray pans = preset.optJSONArray("pans");
            JSONArray cutoffs = preset.optJSONArray("cutoffs");
            JSONArray resonances = preset.optJSONArray("resonances");
            JSONArray tones = preset.optJSONArray("tones");
            JSONArray chorusArr = preset.optJSONArray("chorus_ccs");
            if (chorusArr == null) chorusArr = preset.optJSONArray("chorus");
            JSONArray atkArr = preset.optJSONArray("attack_ccs");
            JSONArray relArr = preset.optJSONArray("release_ccs");
            JSONArray eqs = preset.optJSONArray("eqs");
            JSONArray sustains = preset.optJSONArray("sustain_enables");
            JSONArray channels = preset.optJSONArray("channels");
            JSONArray velCurves = preset.optJSONArray("velocity_curves");
            JSONArray trimDbs = preset.optJSONArray("trim_dbs");

            boolean[] usedChannels = new boolean[17];
            usedChannels[1] = true;

            for (int z = 0; z < P61xZoneManager.MAX_ZONES; z++) {
                String libId = (z < activeZ && libs != null) ? libs.optString(z, "").trim() : "";
                String sfPath = "";
                int sfid = -1;
                int pBank = 0;
                int pProg = 0;
                double entryTrimDb = 0.0;
                if (!libId.isEmpty()) {
                    JSONObject ent = findTimbreEntry(libId);
                    if (ent != null) {
                        entryTrimDb = ent.optDouble("trim_db", 0.0);
                        String extPath = resolveAndExtractSf2(ent);
                        if (extPath != null && !extPath.isEmpty()) {
                            sfPath = extPath;
                            sfid = loadSoundfontLruLocked(extPath);
                            pBank = ent.optInt("bank", 0);
                            pProg = ent.optInt("prog", 0);
                        }
                    }
                }
                P61xZoneManager.ZONE_ACTIVE_PATHS[z] = sfPath;
                if (this.zoneActivePaths != null && z < this.zoneActivePaths.length) {
                    this.zoneActivePaths[z] = sfPath;
                }
                boolean hasLoaded = !libId.isEmpty() && sfid > 0;
                P61xZoneManager.setZoneHasLib(z, hasLoaded);
                boolean effEn = (z < activeZ) && hasLoaded;

                int ch = channels != null ? Math.max(0, Math.min(16, channels.optInt(z, 1))) : 1;
                P61xZoneManager.setZoneChannelState(z, ch);
                if (ch >= 1 && ch <= 16) usedChannels[ch] = true;

                if (ptr != 0L) {
                    if (hasLoaded) {
                        NativeDsp.nativeSetZoneProgram(ptr, z, sfid, pBank, pProg);
                    }
                    int vol = vols != null ? vols.optInt(z, 90) : 90;
                    int mut = (mutes != null && mutes.optBoolean(z, false)) ? 1 : 0;
                    int rev = revs != null ? revs.optInt(z, 50) : 50;
                    int dly = dlys != null ? dlys.optInt(z, 18) : 18;
                    int pan = pans != null ? pans.optInt(z, 64) : 64;
                    int cut = cutoffs != null ? cutoffs.optInt(z, 127) : 127;
                    int res = resonances != null ? resonances.optInt(z, 0) : 0;
                    int tone = tones != null ? tones.optInt(z, 64) : 64;
                    int cho = chorusArr != null ? chorusArr.optInt(z, 0) : 0;
                    int atk = atkArr != null ? atkArr.optInt(z, 64) : 64;
                    int rel = relArr != null ? relArr.optInt(z, 64) : 64;
                    int tr = transposes != null ? transposes.optInt(z, 0) : 0;
                    int kl = keyLows != null ? keyLows.optInt(z, 21) : 21;
                    int kh = keyHis != null ? keyHis.optInt(z, 108) : 108;
                    boolean sus = sustains == null || sustains.optBoolean(z, true);

                    NativeDsp.nativeSetZoneVolume(ptr, z, vol);
                    NativeDsp.nativeSetZoneMute(ptr, z, mut);
                    NativeDsp.nativeSetZoneSolo(ptr, z, 0);
                    NativeDsp.nativeSetZoneFx(ptr, z, 0, rev);
                    NativeDsp.nativeSetZoneFx(ptr, z, 1, dly);
                    NativeDsp.nativeSetZonePan(ptr, z, pan);
                    NativeDsp.nativeSetZoneTone(ptr, z, tone);
                    NativeDsp.nativeSetZoneFilter(ptr, z, cut, res, tone);
                    NativeDsp.nativeSetZoneChorus(ptr, z, cho);
                    NativeDsp.nativeSetZoneEnvelope(ptr, z, atk, rel);
                    P61xAudioHelper.setZoneParamsWithGlobalTranspose(
                            ptr, z, tr, kl, kh, 0, 127, sus ? 1 : 0, effEn ? 1 : 0);

                    float b0 = 0f, b1 = 0f, b2 = 0f, b3 = 0f, b4 = 0f;
                    JSONArray eqRow = eqs != null ? eqs.optJSONArray(z) : null;
                    if (eqRow != null) {
                        b0 = (float) eqRow.optDouble(0, 0.0);
                        b1 = (float) eqRow.optDouble(1, 0.0);
                        b2 = (float) eqRow.optDouble(2, 0.0);
                        b3 = (float) eqRow.optDouble(3, 0.0);
                        b4 = (float) eqRow.optDouble(4, 0.0);
                    }
                    NativeDsp.nativeSetZoneEq(ptr, z, b0, b1, b2, b3, b4);
                    int vc = velCurves != null ? velCurves.optInt(z, 0) : 0;
                    vc = P61xZoneManager.setZoneVelocityCurveState(z, vc);
                    NativeDsp.nativeSetZoneVelocityCurve(ptr, z, vc);
                    double tz = (trimDbs != null && Math.abs(trimDbs.optDouble(z, 0.0)) > 0.01)
                            ? trimDbs.optDouble(z, 0.0)
                            : entryTrimDb;
                    tz = P61xZoneManager.setZoneTrimDbState(z, tz);
                    NativeDsp.nativeSetZoneGainTrim(ptr, z, (float) tz);
                    NativeDsp.nativeSetZoneChannel(ptr, z, ch);
                    NativeDsp.nativeSetZoneEnabled(ptr, z, effEn ? 1 : 0);
                }
            }

            if (ptr != 0L) {
                for (int c = 1; c <= 16; c++) {
                    if (usedChannels[c]) {
                        NativeDsp.nativeSendPerformanceCcCh(ptr, c, 11, 127);
                        if (!patchRemain) {
                            NativeDsp.nativeSendPerformanceCcCh(ptr, c, 64, 0);
                        }
                        NativeDsp.nativeSendPerformanceCcCh(ptr, c, 1, 0);
                        NativeDsp.nativePitchBendCh(ptr, c, 8192);
                    }
                }
            }
            saveAppState();
        }
    }

    public String setZoneTimbre(int zoneIdx, String libId) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return "{}";
        synchronized (this.engineLock) {
            JSONObject ent = findTimbreEntry(libId);
            if (ent == null) return "{}";
            String sfPath = resolveAndExtractSf2(ent);
            if (sfPath == null || sfPath.isEmpty()) return "{}";
            P61xZoneManager.ZONE_ACTIVE_PATHS[zoneIdx] = sfPath;
            if (this.zoneActivePaths != null && zoneIdx < this.zoneActivePaths.length) {
                this.zoneActivePaths[zoneIdx] = sfPath;
            }
            int sfid = loadSoundfontLruLocked(sfPath);
            int pBank = ent.optInt("bank", 0);
            int pProg = ent.optInt("prog", 0);
            double trimDb = P61xZoneManager.setZoneTrimDbState(zoneIdx, ent.optDouble("trim_db", 0.0));
            if (this.dspPtr != 0L && sfid > 0) {
                NativeDsp.nativeSetZoneProgram(this.dspPtr, zoneIdx, sfid, pBank, pProg);
                NativeDsp.nativeSetZoneGainTrim(this.dspPtr, zoneIdx, (float) trimDb);
                P61xZoneManager.setZoneHasLib(zoneIdx, true);
                int en = (zoneIdx < P61xZoneManager.getActiveZoneCount()) ? 1 : 0;
                NativeDsp.nativeSetZoneEnabled(this.dspPtr, zoneIdx, en);
            }

            String resolvedId = ent.optString("lib_id", libId);
            String zoneTitle = ent.optString("zone_title", ent.optString("category_name", "Zona " + (zoneIdx + 1)));
            String modelName = ent.optString("model_name", ent.optString("name", ""));
            JSONObject preset = getCurrentPresetObj();
            String tag = "";
            if (preset != null) {
                P61xZoneManager.ensureStringArray(preset, "libs", zoneIdx, resolvedId, "");
                P61xZoneManager.ensureStringArray(preset, "zone_names", zoneIdx, zoneTitle, "Zona Livre");
                P61xZoneManager.ensureStringArray(preset, "zone_models", zoneIdx, modelName, "");
                P61xZoneManager.ensureDoubleArray(preset, "trim_dbs", zoneIdx, trimDb, 0.0);
                tag = P61xZoneManager.computeActiveTag(preset, P61xZoneManager.getActiveZoneCount());
                if (!tag.isEmpty()) {
                    try { preset.put("tag", tag); } catch (Throwable ignored) {}
                }
            }
            try {
                JSONObject out = new JSONObject();
                out.put("zone_idx", zoneIdx);
                out.put("lib_id", resolvedId);
                out.put("zone_title", zoneTitle);
                out.put("model_name", modelName);
                out.put("trim_db", trimDb);
                out.put("tag", tag);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public String setZoneChannel(int zoneIdx, int channel) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return "{}";
        synchronized (this.engineLock) {
            int ch = P61xZoneManager.setZoneChannelState(zoneIdx, channel);
            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetZoneChannel(this.dspPtr, zoneIdx, ch);
            }
            JSONObject preset = getCurrentPresetObj();
            if (preset != null) {
                P61xZoneManager.ensureIntArray(preset, "channels", zoneIdx, ch, 1);
            }
            try {
                JSONObject out = new JSONObject();
                out.put("zone_idx", zoneIdx);
                out.put("channel", ch);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public String setZoneVelocityCurve(int zoneIdx, int curve) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return "{}";
        synchronized (this.engineLock) {
            int vc = P61xZoneManager.setZoneVelocityCurveState(zoneIdx, curve);
            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetZoneVelocityCurve(this.dspPtr, zoneIdx, vc);
            }
            JSONObject preset = getCurrentPresetObj();
            if (preset != null) {
                P61xZoneManager.ensureIntArray(preset, "velocity_curves", zoneIdx, vc, 0);
            }
            try {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("zone_idx", zoneIdx);
                out.put("velocity_curve", vc);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public String setPatchRemain(boolean enabled) {
        synchronized (this.engineLock) {
            boolean en = P61xZoneManager.setPatchRemainEnabledState(enabled);
            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetPatchRemain(this.dspPtr, en ? 1 : 0);
            }
            saveAppState();
            try {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("patch_remain", en);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public String reloadAfterBackup() {
        synchronized (this.engineLock) {
            P61xBackupHelper.seedFactoryControllerProfiles(this.ctx, this.configDir);
            loadCatalogAndBanks();
            loadPersistedState();
            initDrumPads();
            loadAllContinuousPads();
            if (this.midiController != null && this.uiMappings != null) {
                this.midiController.setMappings(this.uiMappings);
            }
            applyPreset(this.currentBank, this.currentPresetIndex);
            return getInitialStateJson();
        }
    }

    public String setActiveZoneCount(int count) {
        synchronized (this.engineLock) {
            int cnt = P61xZoneManager.setActiveZoneCountState(count);
            JSONObject preset = getCurrentPresetObj();
            if (preset != null) {
                P61xZoneManager.padPreset(preset);
                try { preset.put("zone_count", cnt); } catch (Throwable ignored) {}
                JSONArray libs = preset.optJSONArray("libs");
                for (int z = 0; z < P61xZoneManager.MAX_ZONES; z++) {
                    boolean hasLib = libs != null && !libs.optString(z, "").trim().isEmpty();
                    P61xZoneManager.setZoneHasLib(z, hasLib);
                    if (this.dspPtr != 0L) {
                        NativeDsp.nativeSetZoneEnabled(this.dspPtr, z, (z < cnt && hasLib) ? 1 : 0);
                    }
                }
            }
            try {
                JSONObject out = new JSONObject();
                out.put("active_zones", cnt);
                out.put("max_zones", P61xZoneManager.getMaxZones());
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public String setMaxZonesSetting(int maxZones) {
        synchronized (this.engineLock) {
            int mz = P61xZoneManager.setMaxZones(maxZones);
            int az = P61xZoneManager.getActiveZoneCount();
            JSONObject preset = getCurrentPresetObj();
            if (preset != null) {
                try { preset.put("zone_count", az); } catch (Throwable ignored) {}
            }
            if (this.dspPtr != 0L) {
                for (int z = az; z < P61xZoneManager.MAX_ZONES; z++) {
                    NativeDsp.nativeSetZoneEnabled(this.dspPtr, z, 0);
                }
            }
            saveAppState();
            try {
                JSONObject out = new JSONObject();
                out.put("max_zones", mz);
                out.put("active_zones", az);
                return out.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }
    }

    public void setZoneVolume(int zoneIdx, int val) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        int clamped = Math.max(0, Math.min(127, val));
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneVolume(this.dspPtr, zoneIdx, clamped);
            savePresetArrVal("volumes", zoneIdx, clamped);
        }
    }

    public void setZoneMute(int zoneIdx, boolean muted) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneMute(this.dspPtr, zoneIdx, muted ? 1 : 0);
            P61xZoneManager.ensureBoolArray(getCurrentPresetObj(), "mutes", zoneIdx, muted, false);
        }
    }

    public void setZoneSolo(int zoneIdx, boolean soloed) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        if (this.dspPtr != 0L) NativeDsp.nativeSetZoneSolo(this.dspPtr, zoneIdx, soloed ? 1 : 0);
    }

    public void setZoneFx(int zoneIdx, String fxType, int val) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        if ("chorus".equals(fxType)) {
            setZoneChorus(zoneIdx, val);
            return;
        }
        int clamped = Math.max(0, Math.min(127, val));
        boolean isDly = "dly".equals(fxType);
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneFx(this.dspPtr, zoneIdx, isDly ? 1 : 0, clamped);
            savePresetArrVal(isDly ? "dly" : "rev", zoneIdx, clamped);
        }
    }

    public void setZoneChorus(int zoneIdx, int val) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        int clamped = Math.max(0, Math.min(127, val));
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneChorus(this.dspPtr, zoneIdx, clamped);
            savePresetArrVal("chorus_ccs", zoneIdx, clamped);
            savePresetArrVal("chorus", zoneIdx, clamped);
        }
    }

    public void setZoneEnvelope(int zoneIdx, int attack, int release) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        int atk = Math.max(0, Math.min(127, attack));
        int rel = Math.max(0, Math.min(127, release));
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneEnvelope(this.dspPtr, zoneIdx, atk, rel);
            savePresetArrVal("attack_ccs", zoneIdx, atk);
            savePresetArrVal("release_ccs", zoneIdx, rel);
        }
    }

    public void setZoneEq(int zoneIdx, float b0, float b1, float b2, float b3, float b4) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) NativeDsp.nativeSetZoneEq(this.dspPtr, zoneIdx, b0, b1, b2, b3, b4);
            P61xZoneManager.ensureEqBandRow(getCurrentPresetObj(), zoneIdx, b0, b1, b2, b3, b4);
        }
    }

    public void setZoneParams(
            int zoneIdx, int transpose, int keyLow, int keyHi,
            int pan, int cutoff, int resonance, int tone, boolean sustain) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return;
        int tr = Math.max(-24, Math.min(24, transpose));
        int kl = Math.max(0, Math.min(127, keyLow));
        int kh = Math.max(kl, Math.min(127, keyHi));
        int panV = Math.max(0, Math.min(127, pan));
        int cutV = Math.max(0, Math.min(127, cutoff));
        int resV = Math.max(0, Math.min(127, resonance));
        int toneV = Math.max(0, Math.min(127, tone));
        synchronized (this.engineLock) {
            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetZonePan(this.dspPtr, zoneIdx, panV);
                NativeDsp.nativeSetZoneTone(this.dspPtr, zoneIdx, toneV);
                NativeDsp.nativeSetZoneFilter(this.dspPtr, zoneIdx, cutV, resV, toneV);
                int effEn = P61xZoneManager.isZoneEnabledEffective(zoneIdx) ? 1 : 0;
                P61xAudioHelper.setZoneParamsWithGlobalTranspose(
                        this.dspPtr, zoneIdx, tr, kl, kh, 0, 127, sustain ? 1 : 0, effEn);
            }
            savePresetArrVal("transposes", zoneIdx, tr);
            savePresetArrVal("key_lows", zoneIdx, kl);
            savePresetArrVal("key_his", zoneIdx, kh);
            savePresetArrVal("pans", zoneIdx, panV);
            savePresetArrVal("cutoffs", zoneIdx, cutV);
            savePresetArrVal("resonances", zoneIdx, resV);
            savePresetArrVal("tones", zoneIdx, toneV);
            P61xZoneManager.ensureBoolArray(getCurrentPresetObj(), "sustain_enables", zoneIdx, sustain, true);
        }
    }

    public void sendNoteOn(int note, int vel) {
        if (this.dspPtr != 0L) {
            NativeDsp.nativeNoteOnCh(this.dspPtr, 1, note, vel);
        }
    }

    public void sendNoteOff(int note) {
        if (this.dspPtr != 0L) {
            NativeDsp.nativeNoteOffCh(this.dspPtr, 1, note);
        }
    }

    public void sendRawMidi(String jsonStr) {
        if (this.dspPtr == 0L || jsonStr == null) return;
        try {
            JSONArray arr = new JSONArray(jsonStr);
            if (arr.length() < 1) return;
            int status = arr.optInt(0, 0);
            int cmd = status & 0xF0;
            int ch = (status & 0x0F) + 1;
            int d1 = arr.length() > 1 ? arr.optInt(1, 0) : 0;
            int d2 = arr.length() > 2 ? arr.optInt(2, 0) : 0;
            if (cmd == 0x90) {
                if (d2 > 0) NativeDsp.nativeNoteOnCh(this.dspPtr, ch, d1, d2);
                else NativeDsp.nativeNoteOffCh(this.dspPtr, ch, d1);
            } else if (cmd == 0x80) {
                NativeDsp.nativeNoteOffCh(this.dspPtr, ch, d1);
            } else if (cmd == 0xB0 && (d1 == 1 || d1 == 11 || d1 == 64 || d1 == 66 || d1 == 67 || d1 == 74)) {
                NativeDsp.nativeSendPerformanceCcCh(this.dspPtr, ch, d1, d2);
            } else if (cmd == 0xE0) {
                NativeDsp.nativePitchBendCh(this.dspPtr, ch, ((d2 & 0x7F) << 7) | (d1 & 0x7F));
            }
        } catch (Throwable ignored) {
        }
    }

    // -------------------------------------------------------------------------
    // v1.6.0 Gain Trim, User SFZ Library, 0..16 Octapad & Controller Profiles
    // -------------------------------------------------------------------------
    public String setZoneGainTrim(int zoneIdx, double dbTrim) {
        if (zoneIdx < 0 || zoneIdx >= P61xZoneManager.MAX_ZONES) return "{}";
        synchronized (this.engineLock) {
            double t = P61xZoneManager.setZoneTrimDbState(zoneIdx, dbTrim);
            if (this.dspPtr != 0L) {
                NativeDsp.nativeSetZoneGainTrim(this.dspPtr, zoneIdx, (float) t);
            }
            JSONObject preset = getCurrentPresetObj();
            if (preset != null) {
                P61xZoneManager.ensureDoubleArray(preset, "trim_dbs", zoneIdx, t, 0.0);
            }
            try {
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("zone_idx", zoneIdx);
                out.put("trim_db", t);
                return out.toString();
            } catch (Throwable ex) {
                return "{}";
            }
        }
    }

    public String importCustomSf2Uri(Uri uri) {
        synchronized (this.engineLock) {
            return P61xUserTimbreHelper.importUri(
                    this.ctx, this.configDir, this.customSf2Dir, uri, this.timbreList, this.timbreById);
        }
    }

    public String updateUserTimbreMeta(String libId, String modelName, String categoryKey, double trimDb) {
        synchronized (this.engineLock) {
            return P61xUserTimbreHelper.updateMeta(
                    this.configDir, libId, modelName, categoryKey, trimDb, this.timbreList, this.timbreById);
        }
    }

    public String deleteUserTimbre(String libId) {
        synchronized (this.engineLock) {
            return P61xUserTimbreHelper.deleteTimbre(this.configDir, libId, this.timbreList, this.timbreById);
        }
    }

    public void triggerDrumPad(int padIdx, int velocity) {
        if (padIdx < 0 || padIdx >= P61xOctapadHelper.MAX_PADS || this.dspPtr == 0L) return;
        int vel = Math.max(1, Math.min(127, velocity));
        NativeDsp.nativeTriggerDrumPad(this.dspPtr, padIdx, vel, 0);
    }

    public void stopDrumPad(int padIdx) {
        if (padIdx < 0 || padIdx >= P61xOctapadHelper.MAX_PADS || this.dspPtr == 0L) return;
        NativeDsp.nativeTriggerDrumPad(this.dspPtr, padIdx, 0, 1);
    }

    public void setDrumPadVolume(int padIdx, int volume) {
        if (padIdx < 0 || padIdx >= P61xOctapadHelper.MAX_PADS) return;
        synchronized (this.engineLock) {
            if (this.drumPads != null && padIdx < this.drumPads.size()) {
                JSONObject pad = this.drumPads.get(padIdx);
                try { pad.put("volume", Math.max(0, Math.min(127, volume))); } catch (Throwable ignored) {}
                P61xOctapadHelper.syncPadParamsToDsp(this.dspPtr, padIdx, pad);
                P61xOctapadHelper.saveState(this.configDir, this.drumPads);
            }
        }
    }

    public void setDrumPadMute(int padIdx, boolean muted) {
        if (padIdx < 0 || padIdx >= P61xOctapadHelper.MAX_PADS) return;
        synchronized (this.engineLock) {
            if (this.drumPads != null && padIdx < this.drumPads.size()) {
                JSONObject pad = this.drumPads.get(padIdx);
                try { pad.put("muted", muted); } catch (Throwable ignored) {}
                P61xOctapadHelper.syncPadParamsToDsp(this.dspPtr, padIdx, pad);
                if (muted && this.dspPtr != 0L) NativeDsp.nativeTriggerDrumPad(this.dspPtr, padIdx, 0, 1);
                P61xOctapadHelper.saveState(this.configDir, this.drumPads);
            }
        }
    }

    public void setDrumPadLoop(int padIdx, boolean loop) {
        if (padIdx < 0 || padIdx >= P61xOctapadHelper.MAX_PADS) return;
        synchronized (this.engineLock) {
            if (this.drumPads != null && padIdx < this.drumPads.size()) {
                JSONObject pad = this.drumPads.get(padIdx);
                try {
                    pad.put("loop", loop);
                    pad.put("trigger_mode", loop ? 1 : 0);
                } catch (Throwable ignored) {}
                P61xOctapadHelper.syncPadParamsToDsp(this.dspPtr, padIdx, pad);
                P61xOctapadHelper.saveState(this.configDir, this.drumPads);
            }
        }
    }

    public String setDrumPadSample(int padIdx, String sampleId) {
        synchronized (this.engineLock) {
            if (padIdx >= 0 && padIdx < P61xOctapadHelper.MAX_PADS && this.drumPads != null && padIdx < this.drumPads.size()) {
                JSONObject samp = P61xOctapadHelper.findCatalogSample(this.drumCatalog, sampleId);
                if (samp != null) {
                    JSONObject pad = this.drumPads.get(padIdx);
                    try {
                        pad.put("sample_id", sampleId);
                        pad.put("name", samp.optString("name", sampleId));
                        pad.put("category", samp.optString("category", "Drum"));
                        pad.put("style", samp.optString("style", "Worship"));
                    } catch (Throwable ignored) {}
                    int sr = this.hwSampleRate > 8000 ? this.hwSampleRate : 48000;
                    P61xOctapadHelper.loadSlotIntoDsp(this.ctx, this.dspPtr, sr, padIdx, samp, pad);
                    P61xOctapadHelper.saveState(this.configDir, this.drumPads);
                }
            }
            return P61xOctapadHelper.getStateJson(this.configDir, this.drumPads, this.drumCatalog);
        }
    }

    public String importCustomDrumUri(int padIdx, Uri uri) {
        synchronized (this.engineLock) {
            int sr = this.hwSampleRate > 8000 ? this.hwSampleRate : 48000;
            return P61xOctapadHelper.importCustomDrumUri(
                    this.ctx, this.configDir, this.customDrumDir, this.dspPtr, sr,
                    this.drumCatalog, this.drumPads, padIdx, uri);
        }
    }

    public String setOctapadCount(int count) {
        synchronized (this.engineLock) {
            return P61xOctapadHelper.setOctapadCount(this.configDir, this.dspPtr, this.drumPads, count);
        }
    }

    public String setDrumPadPro(int padIdx, int chokeGroup, int triggerMode, int pan) {
        synchronized (this.engineLock) {
            return P61xOctapadHelper.setDrumPadPro(
                    this.configDir, this.dspPtr, this.drumPads, this.drumCatalog,
                    padIdx, chokeGroup, triggerMode, pan);
        }
    }

    public String saveDrumKit(String kitName) {
        synchronized (this.engineLock) {
            return P61xOctapadHelper.saveDrumKit(this.configDir, this.drumPads, this.drumCatalog, kitName);
        }
    }

    public String loadDrumKit(String kitName) {
        synchronized (this.engineLock) {
            int sr = this.hwSampleRate > 8000 ? this.hwSampleRate : 48000;
            return P61xOctapadHelper.loadDrumKit(
                    this.ctx, this.configDir, this.dspPtr, sr, this.drumPads, this.drumCatalog, kitName);
        }
    }

    public String getEngineHealthJson() {
        return P61xOctapadHelper.getEngineHealthJsonObj(this.dspPtr).toString();
    }

    private JSONArray listControllerProfilesArr() {
        JSONArray arr = new JSONArray();
        try {
            File dir = new File(this.configDir, "controller_profiles");
            File[] files = dir.listFiles();
            if (files != null) {
                Arrays.sort(files);
                for (File f : files) {
                    if (!f.getName().toLowerCase(Locale.US).endsWith(".json")) continue;
                    try {
                        String raw = readFileString(f);
                        if (raw == null || raw.trim().isEmpty()) continue;
                        JSONObject d = new JSONObject(raw);
                        JSONObject ui = d.optJSONObject("ui_mappings");
                        JSONObject row = new JSONObject();
                        String stem = f.getName().replaceAll("(?i)\\.json$", "");
                        row.put("name", d.optString("name", stem));
                        row.put("slug", stem);
                        row.put("description", d.optString("description", ""));
                        row.put("count", ui != null ? ui.length() : 0);
                        if (d.has("octapad_count") && !d.isNull("octapad_count")) {
                            row.put("octapad_count", Math.max(0, Math.min(16, d.optInt("octapad_count", 4))));
                        }
                        row.put("updated_at", d.optString("updated_at", ""));
                        arr.put(row);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    public String saveControllerProfile(String name, String jsonMappings) {
        return saveControllerProfileWithOctapad(name, jsonMappings, -1);
    }

    public String saveControllerProfileWithOctapad(String name, String jsonMappings, int octapadCount) {
        synchronized (this.engineLock) {
            try {
                saveUiMappings(jsonMappings);
                String clean = (name != null && !name.trim().isEmpty()) ? name.trim() : "Controlador";
                String slug = clean.replaceAll("[^A-Za-z0-9_.-]+", "_");
                int ocEff = octapadCount >= 0
                        ? Math.max(0, Math.min(16, octapadCount))
                        : P61xOctapadHelper.getOctapadCount();
                if (octapadCount >= 0) {
                    P61xOctapadHelper.setOctapadCount(this.configDir, this.dspPtr, this.drumPads, ocEff);
                }

                JSONObject payload = new JSONObject();
                payload.put("name", clean);
                payload.put("octapad_count", ocEff);
                payload.put("ui_mappings", this.uiMappings != null ? this.uiMappings : new JSONObject());
                File dir = new File(this.configDir, "controller_profiles");
                if (!dir.exists()) dir.mkdirs();
                writeFileString(new File(dir, slug + ".json"), payload.toString(2));
                this.activeControllerProfile = clean;
                saveAppState();

                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("active_profile", clean);
                res.put("octapad_count", ocEff);
                res.put("drum_pads", new JSONObject(P61xOctapadHelper.getStateJson(this.configDir, this.drumPads, this.drumCatalog)));
                res.put("profiles", listControllerProfilesArr());
                return res.toString();
            } catch (Throwable t) {
                return "{\"ok\":false,\"profiles\":[]}";
            }
        }
    }

    public String loadControllerProfile(String name) {
        synchronized (this.engineLock) {
            try {
                File dir = new File(this.configDir, "controller_profiles");
                File[] files = dir.listFiles();
                JSONObject matched = null;
                if (files != null) {
                    for (File f : files) {
                        if (!f.getName().toLowerCase(Locale.US).endsWith(".json")) continue;
                        String raw = readFileString(f);
                        if (raw == null || raw.trim().isEmpty()) continue;
                        JSONObject d = new JSONObject(raw);
                        String stem = f.getName().replaceAll("(?i)\\.json$", "");
                        if (name.equals(d.optString("name", "")) || name.equals(stem)) {
                            matched = d;
                            break;
                        }
                    }
                }
                if (matched == null) return "{\"ok\":false}";
                JSONObject ui = matched.optJSONObject("ui_mappings");
                if (ui == null) ui = new JSONObject();
                saveUiMappings(ui.toString());
                if (matched.has("octapad_count") && !matched.isNull("octapad_count")) {
                    int oc = Math.max(0, Math.min(16, matched.optInt("octapad_count", 4)));
                    P61xOctapadHelper.setOctapadCount(this.configDir, this.dspPtr, this.drumPads, oc);
                }
                this.activeControllerProfile = matched.optString("name", name);
                saveAppState();

                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("active_profile", this.activeControllerProfile);
                res.put("ui_mappings", this.uiMappings != null ? this.uiMappings : ui);
                res.put("octapad_count", P61xOctapadHelper.getOctapadCount());
                res.put("drum_pads", new JSONObject(P61xOctapadHelper.getStateJson(this.configDir, this.drumPads, this.drumCatalog)));
                res.put("profiles", listControllerProfilesArr());
                return res.toString();
            } catch (Throwable t) {
                return "{\"ok\":false}";
            }
        }
    }
}
