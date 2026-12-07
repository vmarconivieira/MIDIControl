/*
 * JNI bridge: com.p61x.keyboard.NativeDsp  ->  stagerig_dsp.c public C API.
 * Method names/signatures mirror the NativeDsp class bundled in classes.dex (do not change them).
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

typedef struct StageRigDSP StageRigDSP;

extern StageRigDSP *stagerig_create(float sample_rate);
extern void stagerig_destroy(StageRigDSP *dsp);
extern int stagerig_start_stream(StageRigDSP *dsp, const char *device_name, double sample_rate,
                                 unsigned long block_size, double *out_latency_ms);
extern void stagerig_stop_stream(StageRigDSP *dsp);
extern void stagerig_get_stream_stats(StageRigDSP *dsp, int *active, int *aborted, uint64_t *cb_count,
                                      uint64_t *xruns, uint64_t *last_cb_ms_ago);
extern int stagerig_load_soundfont(StageRigDSP *dsp, const char *path);
extern int stagerig_unload_soundfont(StageRigDSP *dsp, int sfid);
extern int stagerig_set_zone_program(StageRigDSP *dsp, int zone_idx, int sfid, int bank, int prog);
extern void stagerig_set_zone_volume(StageRigDSP *dsp, int zone_idx, int vol_cc);
extern void stagerig_set_zone_mute(StageRigDSP *dsp, int zone_idx, int muted);
extern void stagerig_set_zone_solo(StageRigDSP *dsp, int zone_idx, int soloed);
extern void stagerig_set_zone_fx(StageRigDSP *dsp, int zone_idx, int is_delay, int val_cc);
extern void stagerig_set_zone_pan(StageRigDSP *dsp, int zone_idx, int pan_cc);
extern void stagerig_set_zone_tone(StageRigDSP *dsp, int zone_idx, int cutoff_cc);
extern void stagerig_set_zone_filter(StageRigDSP *dsp, int zone_idx, int cutoff_cc, int resonance_cc, int tone_cc);
extern void stagerig_set_zone_chorus(StageRigDSP *dsp, int zone_idx, int chorus_cc);
extern void stagerig_set_zone_envelope(StageRigDSP *dsp, int zone_idx, int attack_cc, int release_cc);
extern void stagerig_set_zone_eq(StageRigDSP *dsp, int zone_idx, float b0, float b1, float b2, float b3, float b4);
extern void stagerig_set_zone_params(StageRigDSP *dsp, int zone_idx, int transpose, int key_low, int key_hi,
                                     int vel_low, int vel_hi, int sustain_enable, int expr_enable);
extern void stagerig_set_bpm(StageRigDSP *dsp, float bpm);
extern void stagerig_set_master_fx(StageRigDSP *dsp, float rev_room, float rev_damp, float rev_level,
                                   float dly_feedback, float dly_level);
extern void stagerig_set_masters_state(StageRigDSP *dsp, int synth_vol, int synth_muted, int pad_vol, int pad_muted);
extern void stagerig_set_pad_layer(StageRigDSP *dsp, int layer_idx, const float *interleaved_lr, int frames);
extern void stagerig_set_pad_layers_ex(StageRigDSP *dsp, int playing, float rate, const int *vols,
                                       const int *mutes, int count);
extern void stagerig_set_drum_pad_sample(StageRigDSP *dsp, int pad_idx, const float *interleaved_lr, int frames);
extern void stagerig_set_drum_pad_params(StageRigDSP *dsp, int pad_idx, int vol_cc, int muted, int loop);
extern void stagerig_trigger_drum_pad(StageRigDSP *dsp, int pad_idx, int velocity, int stop_only);
extern void stagerig_note_on(StageRigDSP *dsp, int note, int velocity);
extern void stagerig_note_off(StageRigDSP *dsp, int note);
extern void stagerig_send_performance_cc(StageRigDSP *dsp, int cc_num, int val);
extern void stagerig_pitch_bend(StageRigDSP *dsp, int bend_val);
extern void stagerig_note_on_ch(StageRigDSP *dsp, int ch, int note, int velocity);
extern void stagerig_note_off_ch(StageRigDSP *dsp, int ch, int note);
extern void stagerig_send_performance_cc_ch(StageRigDSP *dsp, int ch, int cc_num, int val);
extern void stagerig_pitch_bend_ch(StageRigDSP *dsp, int ch, int bend_val);
extern void stagerig_set_zone_channel(StageRigDSP *dsp, int zone_idx, int channel);
extern void stagerig_set_zone_enabled(StageRigDSP *dsp, int zone_idx, int enabled);
extern void stagerig_set_zone_velocity_curve(StageRigDSP *dsp, int zone_idx, int curve);
extern void stagerig_set_patch_remain(StageRigDSP *dsp, int enabled);
extern void stagerig_begin_preset_switch(StageRigDSP *dsp);
extern void stagerig_release_held_notes(StageRigDSP *dsp);
extern int stagerig_is_sfid_in_use(StageRigDSP *dsp, int sfid);
extern void stagerig_panic(StageRigDSP *dsp);
extern void stagerig_get_telemetry_v2(StageRigDSP *dsp, float *out_zone_peaks, float *out_pad_peaks,
                                      float *out_drum_peaks, float *out_synth_master_peak,
                                      float *out_pad_master_peak, float *out_master_peak, int *out_voices);
extern void stagerig_get_telemetry_v3(StageRigDSP *dsp, float *out_zone_peaks, int zone_cap, float *out_pad_peaks,
                                      float *out_drum_peaks, float *out_synth_master_peak,
                                      float *out_pad_master_peak, float *out_master_peak, int *out_voices);

#define DSP(p) ((StageRigDSP *)(intptr_t)(p))
#define JNI_FN(name) JNIEXPORT __attribute__((visibility("default"))) Java_com_p61x_keyboard_NativeDsp_##name

JNIEXPORT jlong JNICALL Java_com_p61x_keyboard_NativeDsp_nativeCreate(JNIEnv *env, jclass c, jfloat sr) {
    (void)env; (void)c;
    return (jlong)(intptr_t)stagerig_create(sr);
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeDestroy(JNIEnv *env, jclass c, jlong p) {
    (void)env; (void)c;
    stagerig_destroy(DSP(p));
}

JNIEXPORT jdouble JNICALL Java_com_p61x_keyboard_NativeDsp_nativeStartStream(JNIEnv *env, jclass c, jlong p,
                                                                             jdouble sr, jint block) {
    (void)env; (void)c;
    double lat = 0.0;
    int rc = stagerig_start_stream(DSP(p), "default", sr, (unsigned long)(block > 0 ? block : 256), &lat);
    return rc == 0 ? (lat > 0.0 ? lat : 1.0) : -1.0;
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeStopStream(JNIEnv *env, jclass c, jlong p) {
    (void)env; (void)c;
    stagerig_stop_stream(DSP(p));
}

JNIEXPORT jint JNICALL Java_com_p61x_keyboard_NativeDsp_nativeLoadSoundfont(JNIEnv *env, jclass c, jlong p,
                                                                            jstring path) {
    (void)c;
    if (!path) return -1;
    const char *cs = (*env)->GetStringUTFChars(env, path, NULL);
    if (!cs) return -1;
    int rc = stagerig_load_soundfont(DSP(p), cs);
    (*env)->ReleaseStringUTFChars(env, path, cs);
    return rc;
}

JNIEXPORT jint JNICALL Java_com_p61x_keyboard_NativeDsp_nativeUnloadSoundfont(JNIEnv *env, jclass c, jlong p,
                                                                              jint sfid) {
    (void)env; (void)c;
    return stagerig_unload_soundfont(DSP(p), sfid);
}

JNIEXPORT jint JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneProgram(JNIEnv *env, jclass c, jlong p, jint z,
                                                                             jint sfid, jint bank, jint prog) {
    (void)env; (void)c;
    return stagerig_set_zone_program(DSP(p), z, sfid, bank, prog);
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneVolume(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_volume(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneMute(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_mute(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneSolo(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_solo(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneFx(JNIEnv *env, jclass c, jlong p, jint z, jint isDelay, jint v) {
    (void)env; (void)c; stagerig_set_zone_fx(DSP(p), z, isDelay, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZonePan(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_pan(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneTone(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_tone(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneFilter(JNIEnv *env, jclass c, jlong p, jint z,
                                                                            jint cutoff, jint res, jint tone) {
    (void)env; (void)c; stagerig_set_zone_filter(DSP(p), z, cutoff, res, tone);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneChorus(JNIEnv *env, jclass c, jlong p, jint z, jint v) {
    (void)env; (void)c; stagerig_set_zone_chorus(DSP(p), z, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneEnvelope(JNIEnv *env, jclass c, jlong p, jint z,
                                                                              jint atk, jint rel) {
    (void)env; (void)c; stagerig_set_zone_envelope(DSP(p), z, atk, rel);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneEq(JNIEnv *env, jclass c, jlong p, jint z,
                                                                        jfloat b0, jfloat b1, jfloat b2, jfloat b3, jfloat b4) {
    (void)env; (void)c; stagerig_set_zone_eq(DSP(p), z, b0, b1, b2, b3, b4);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneParams(JNIEnv *env, jclass c, jlong p, jint z,
                                                                            jint transpose, jint keyLow, jint keyHigh,
                                                                            jint velLow, jint velHigh, jint sustain,
                                                                            jint enabled) {
    (void)env; (void)c;
    stagerig_set_zone_params(DSP(p), z, transpose, keyLow, keyHigh, velLow, velHigh, sustain, enabled);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetBpm(JNIEnv *env, jclass c, jlong p, jfloat bpm) {
    (void)env; (void)c; stagerig_set_bpm(DSP(p), bpm);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetMasterFx(JNIEnv *env, jclass c, jlong p, jfloat room,
                                                                          jfloat damp, jfloat level, jfloat fb, jfloat dly) {
    (void)env; (void)c; stagerig_set_master_fx(DSP(p), room, damp, level, fb, dly);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetMastersState(JNIEnv *env, jclass c, jlong p, jint sv,
                                                                              jint sm, jint pv, jint pm) {
    (void)env; (void)c; stagerig_set_masters_state(DSP(p), sv, sm, pv, pm);
}

/* Large float arrays are copied inside the DSP (malloc+memcpy), so read them without an extra JNI copy. */
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetPadLayer(JNIEnv *env, jclass c, jlong p, jint layer,
                                                                          jfloatArray arr, jint frames) {
    (void)c;
    if (!arr || frames <= 0) return;
    jsize len = (*env)->GetArrayLength(env, arr);
    if ((jlong)len < (jlong)frames * 2) return;
    jfloat *data = (*env)->GetPrimitiveArrayCritical(env, arr, NULL);
    if (!data) return;
    stagerig_set_pad_layer(DSP(p), layer, data, frames);
    (*env)->ReleasePrimitiveArrayCritical(env, arr, data, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetPadLayersEx(JNIEnv *env, jclass c, jlong p, jint playing,
                                                                             jfloat rate, jintArray vols, jintArray mutes) {
    (void)c;
    int v[5] = {0, 0, 0, 0, 0};
    int m[5] = {0, 0, 0, 0, 0};
    int nv = 0, nm = 0;
    if (vols) {
        nv = (int)(*env)->GetArrayLength(env, vols); if (nv > 5) nv = 5;
        if (nv > 0) (*env)->GetIntArrayRegion(env, vols, 0, nv, (jint *)v);
    }
    if (mutes) {
        nm = (int)(*env)->GetArrayLength(env, mutes); if (nm > 5) nm = 5;
        if (nm > 0) (*env)->GetIntArrayRegion(env, mutes, 0, nm, (jint *)m);
    }
    stagerig_set_pad_layers_ex(DSP(p), playing, rate, nv > 0 ? v : NULL, nm > 0 ? m : NULL, 5);
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetDrumPadSample(JNIEnv *env, jclass c, jlong p, jint pad,
                                                                               jfloatArray arr, jint frames) {
    (void)c;
    if (!arr || frames <= 0) {
        stagerig_set_drum_pad_sample(DSP(p), pad, NULL, 0);
        return;
    }
    jsize len = (*env)->GetArrayLength(env, arr);
    if ((jlong)len < (jlong)frames * 2) return;
    jfloat *data = (*env)->GetPrimitiveArrayCritical(env, arr, NULL);
    if (!data) return;
    stagerig_set_drum_pad_sample(DSP(p), pad, data, frames);
    (*env)->ReleasePrimitiveArrayCritical(env, arr, data, JNI_ABORT);
}

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetDrumPadParams(JNIEnv *env, jclass c, jlong p, jint pad,
                                                                               jint vol, jint muted, jint loop) {
    (void)env; (void)c; stagerig_set_drum_pad_params(DSP(p), pad, vol, muted, loop);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeTriggerDrumPad(JNIEnv *env, jclass c, jlong p, jint pad,
                                                                             jint vel, jint stopOnly) {
    (void)env; (void)c; stagerig_trigger_drum_pad(DSP(p), pad, vel, stopOnly);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeNoteOn(JNIEnv *env, jclass c, jlong p, jint note, jint vel) {
    (void)env; (void)c; stagerig_note_on(DSP(p), note, vel);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeNoteOff(JNIEnv *env, jclass c, jlong p, jint note) {
    (void)env; (void)c; stagerig_note_off(DSP(p), note);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSendPerformanceCc(JNIEnv *env, jclass c, jlong p, jint cc, jint v) {
    (void)env; (void)c; stagerig_send_performance_cc(DSP(p), cc, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativePitchBend(JNIEnv *env, jclass c, jlong p, jint bend) {
    (void)env; (void)c; stagerig_pitch_bend(DSP(p), bend);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeNoteOnCh(JNIEnv *env, jclass c, jlong p, jint ch, jint note, jint vel) {
    (void)env; (void)c; stagerig_note_on_ch(DSP(p), ch, note, vel);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeNoteOffCh(JNIEnv *env, jclass c, jlong p, jint ch, jint note) {
    (void)env; (void)c; stagerig_note_off_ch(DSP(p), ch, note);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSendPerformanceCcCh(JNIEnv *env, jclass c, jlong p, jint ch, jint cc, jint v) {
    (void)env; (void)c; stagerig_send_performance_cc_ch(DSP(p), ch, cc, v);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativePitchBendCh(JNIEnv *env, jclass c, jlong p, jint ch, jint bend) {
    (void)env; (void)c; stagerig_pitch_bend_ch(DSP(p), ch, bend);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneChannel(JNIEnv *env, jclass c, jlong p, jint z, jint ch) {
    (void)env; (void)c; stagerig_set_zone_channel(DSP(p), z, ch);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneEnabled(JNIEnv *env, jclass c, jlong p, jint z, jint en) {
    (void)env; (void)c; stagerig_set_zone_enabled(DSP(p), z, en);
}
JNIEXPORT jdouble JNICALL Java_com_p61x_keyboard_NativeDsp_nativeStartStreamDevice(
        JNIEnv *env, jclass c, jlong p, jstring devId, jdouble sr, jint block) {
    (void)c;
    const char *cs = devId ? (*env)->GetStringUTFChars(env, devId, NULL) : NULL;
    double lat = 0.0;
    int rc = stagerig_start_stream(DSP(p), cs ? cs : "default", sr, (unsigned long)(block > 0 ? block : 256), &lat);
    if (devId && cs) (*env)->ReleaseStringUTFChars(env, devId, cs);
    return rc == 0 ? (lat > 0.0 ? lat : 1.0) : -1.0;
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneVelocityCurve(JNIEnv *env, jclass c, jlong p, jint z, jint curve) {
    (void)env; (void)c; stagerig_set_zone_velocity_curve(DSP(p), z, curve);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetPatchRemain(JNIEnv *env, jclass c, jlong p, jint en) {
    (void)env; (void)c; stagerig_set_patch_remain(DSP(p), en);
}
extern int stagerig_load_sfz(StageRigDSP *dsp, const char *path);
extern void stagerig_set_zone_gain_trim(StageRigDSP *dsp, int zone_idx, float db_trim);
extern void stagerig_set_drum_pad_pro(StageRigDSP *dsp, int pad_idx, int choke_group, int trigger_mode, int pan_cc);
extern void stagerig_get_telemetry_v4(StageRigDSP *dsp, float *out_zone_peaks, int zone_cap,
                                      float *out_pad_peaks, float *out_drum_peaks, int drum_cap,
                                      float *out_synth_master_peak, float *out_pad_master_peak,
                                      float *out_master_peak, int *out_voices);
extern void stagerig_get_engine_health(StageRigDSP *dsp, int *out_sf2_voices, int *out_sfz_voices,
                                       int *out_sfz_insts, long long *out_sfz_preload_kb,
                                       uint64_t *out_sfz_underruns, float *out_cpu_load_pct);

JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeBeginPresetSwitch(JNIEnv *env, jclass c, jlong p) {
    (void)env; (void)c; stagerig_begin_preset_switch(DSP(p));
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeReleaseHeldNotes(JNIEnv *env, jclass c, jlong p) {
    (void)env; (void)c; stagerig_release_held_notes(DSP(p));
}
JNIEXPORT jint JNICALL Java_com_p61x_keyboard_NativeDsp_nativeIsSfidInUse(JNIEnv *env, jclass c, jlong p, jint sfid) {
    (void)env; (void)c; return (jint)stagerig_is_sfid_in_use(DSP(p), sfid);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativePanic(JNIEnv *env, jclass c, jlong p) {
    (void)env; (void)c; stagerig_panic(DSP(p));
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetZoneGainTrim(JNIEnv *env, jclass c, jlong p,
                                                                            jint z, jfloat dbTrim) {
    (void)env; (void)c; stagerig_set_zone_gain_trim(DSP(p), (int)z, (float)dbTrim);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeSetDrumPadPro(JNIEnv *env, jclass c, jlong p,
                                                                          jint pad, jint chokeGroup,
                                                                          jint triggerMode, jint panCc) {
    (void)env; (void)c; stagerig_set_drum_pad_pro(DSP(p), (int)pad, (int)chokeGroup, (int)triggerMode, (int)panCc);
}
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeGetEngineHealth(JNIEnv *env, jclass c, jlong p,
                                                                              jfloatArray outHealth) {
    (void)c;
    StageRigDSP *dsp = DSP(p);
    if (!dsp || !outHealth) return;
    int sf2v = 0, sfzv = 0, sfzi = 0;
    long long sfzKb = 0;
    uint64_t sfzUr = 0;
    float cpuPct = 0.0f;
    stagerig_get_engine_health(dsp, &sf2v, &sfzv, &sfzi, &sfzKb, &sfzUr, &cpuPct);
    float h[6];
    h[0] = (float)sf2v;
    h[1] = (float)sfzv;
    h[2] = (float)sfzi;
    h[3] = (float)sfzKb;
    h[4] = (float)sfzUr;
    h[5] = cpuPct;
    int cap = (int)(*env)->GetArrayLength(env, outHealth);
    if (cap > 6) cap = 6;
    if (cap > 0) (*env)->SetFloatArrayRegion(env, outHealth, 0, cap, h);
}

/*
 * nativeGetTelemetry(ptr, zone[4 or 8], pad[5], drum[4..16], misc[6])
 * misc = { synthMasterPeak, padMasterPeak, masterPeak, activeVoices, streamActive(0/1), xrunCount }
 */
JNIEXPORT void JNICALL Java_com_p61x_keyboard_NativeDsp_nativeGetTelemetry(JNIEnv *env, jclass c, jlong p,
                                                                           jfloatArray zone, jfloatArray pad,
                                                                           jfloatArray drum, jfloatArray misc) {
    (void)c;
    StageRigDSP *dsp = DSP(p);
    if (!dsp) return;
    float zp[8] = {0}, pp[5] = {0}, dp[16] = {0};
    int zcap = zone ? (int)(*env)->GetArrayLength(env, zone) : 0;
    if (zcap < 0) zcap = 0;
    if (zcap > 8) zcap = 8;
    int dcap = drum ? (int)(*env)->GetArrayLength(env, drum) : 0;
    if (dcap < 0) dcap = 0;
    if (dcap > 16) dcap = 16;
    float smp = 0.0f, pmp = 0.0f, mp = 0.0f;
    int voices = 0;
    stagerig_get_telemetry_v4(dsp, zp, zcap > 0 ? zcap : 4, pp, dp, dcap > 0 ? dcap : 4, &smp, &pmp, &mp, &voices);

    int active = 0, aborted = 0;
    uint64_t cbs = 0, xr = 0, ago = 0;
    stagerig_get_stream_stats(dsp, &active, &aborted, &cbs, &xr, &ago);

    if (zone && zcap > 0) (*env)->SetFloatArrayRegion(env, zone, 0, zcap, zp);
    if (pad) {
        int pcap = (int)(*env)->GetArrayLength(env, pad);
        if (pcap > 5) pcap = 5;
        if (pcap > 0) (*env)->SetFloatArrayRegion(env, pad, 0, pcap, pp);
    }
    if (drum && dcap > 0) (*env)->SetFloatArrayRegion(env, drum, 0, dcap, dp);
    if (misc) {
        float m[6];
        m[0] = smp;
        m[1] = pmp;
        m[2] = mp;
        m[3] = (float)voices;
        m[4] = (active && !aborted) ? 1.0f : 0.0f;
        m[5] = (float)xr;
        int mcap = (int)(*env)->GetArrayLength(env, misc);
        if (mcap > 6) mcap = 6;
        if (mcap > 0) (*env)->SetFloatArrayRegion(env, misc, 0, mcap, m);
    }
}
