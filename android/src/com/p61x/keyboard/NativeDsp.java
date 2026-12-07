package com.p61x.keyboard;

public final class NativeDsp {
    private NativeDsp() {}

    public static native long nativeCreate(float sampleRate);
    public static native void nativeDestroy(long ptr);
    public static native void nativeGetTelemetry(long ptr, float[] zone, float[] pad, float[] drum, float[] misc);
    public static native int nativeLoadSoundfont(long ptr, String path);
    public static native int nativeUnloadSoundfont(long ptr, int sfid);
    public static native int nativeSetZoneProgram(long ptr, int z, int sfid, int bank, int prog);
    public static native void nativeSetZoneVolume(long ptr, int z, int v);
    public static native void nativeSetZoneMute(long ptr, int z, int m);
    public static native void nativeSetZoneSolo(long ptr, int z, int s);
    public static native void nativeSetZoneFx(long ptr, int z, int isDelay, int v);
    public static native void nativeSetZonePan(long ptr, int z, int v);
    public static native void nativeSetZoneTone(long ptr, int z, int v);
    public static native void nativeSetZoneFilter(long ptr, int z, int cutoff, int res, int tone);
    public static native void nativeSetZoneChorus(long ptr, int z, int v);
    public static native void nativeSetZoneEnvelope(long ptr, int z, int atk, int rel);
    public static native void nativeSetZoneEq(long ptr, int z, float b0, float b1, float b2, float b3, float b4);
    public static native void nativeSetBpm(long ptr, float bpm);
    public static native void nativeSetMasterFx(long ptr, float room, float damp, float level, float fb, float dly);
    public static native void nativeNoteOn(long ptr, int note, int vel);
    public static native void nativeNoteOff(long ptr, int note);
    public static native void nativeSendPerformanceCc(long ptr, int cc, int val);
    public static native void nativeTriggerDrumPad(long ptr, int pad, int vel, int stopOnly);
    public static native void nativeSetDrumPadSample(long ptr, int pad, float[] interleavedLr, int frames);
    public static native void nativeSetDrumPadParams(long ptr, int pad, int volume, int muted, int loop);

    public static native void nativeSetZoneParams(
            long ptr, int zone, int transpose, int keyLow, int keyHigh,
            int velLow, int velHigh, int sustain, int enabled);

    public static native double nativeStartStream(long ptr, double sampleRate, int blockSize);

    public static native void nativeStopStream(long ptr);

    public static native void nativeSetPadLayer(long ptr, int layerIdx, float[] interleavedLr, int frames);

    public static native void nativePitchBend(long ptr, int bend14);

    public static native void nativeNoteOnCh(long ptr, int ch, int note, int vel);

    public static native void nativeNoteOffCh(long ptr, int ch, int note);

    public static native void nativeSendPerformanceCcCh(long ptr, int ch, int cc, int val);

    public static native void nativePitchBendCh(long ptr, int ch, int bend14);

    public static native void nativeSetZoneChannel(long ptr, int zone, int channel);

    public static native void nativeSetZoneEnabled(long ptr, int zone, int enabled);

    public static native double nativeStartStreamDevice(long ptr, String deviceId, double sampleRate, int blockSize);

    public static native void nativeSetZoneVelocityCurve(long ptr, int zone, int curve);

    public static native void nativeSetPatchRemain(long ptr, int enabled);

    public static native void nativeBeginPresetSwitch(long ptr);

    public static native void nativeReleaseHeldNotes(long ptr);

    public static native int nativeIsSfidInUse(long ptr, int sfid);

    public static native void nativeSetZoneGainTrim(long ptr, int zone, float dbTrim);

    public static native void nativeSetDrumPadPro(long ptr, int pad, int chokeGroup, int triggerMode, int panCc);

    public static native void nativeGetEngineHealth(long ptr, float[] outHealth);
}
