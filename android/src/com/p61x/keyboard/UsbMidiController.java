package com.p61x.keyboard;

import android.content.Context;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

public final class UsbMidiController {
    private Context ctx;
    private P61xEngine engine;
    private EventListener listener;
    private JSONObject uiMappings;

    public interface EventListener {
        void onMidiUiEvent(JSONObject ev);
        void onPortStatusChanged(String portName);
    }

    private synchronized void handleRawPacket(String sourceName, byte[] data, int offset, int count) {}

    private boolean isMappedTriggerNote(int note, int ch) { return false; }

    private Integer matchDrumPad(String type, int ch, int d1, int d2) { return null; }

    private void emitUiMidi(String source, int status, int ch, int d1, String type, int d2, Integer drumPadIdx) {}

    private void dispatchMessage(String sourceName, int status, int d1, int d2) {
        long ptr = this.engine != null ? this.engine.getDspPtr() : 0L;
        int cmd = status & 0xF0;
        int channel = (status & 0x0F) + 1;
        String msgType = "other";
        Integer dispatchedDrum = null;
        boolean drumReleaseHandled = false;

        if (cmd == 0x90) {
            if (d2 > 0) {
                msgType = "note";
                dispatchedDrum = P61xOctapadHelper.matchDrumPad(this.uiMappings, "note", channel, d1, d2);
                if (dispatchedDrum != null) {
                    int pIdx = dispatchedDrum.intValue();
                    if (pIdx >= 0 && pIdx < P61xOctapadHelper.getOctapadCount() && ptr != 0L) {
                        NativeDsp.nativeTriggerDrumPad(ptr, pIdx, d2, 0);
                    }
                    emitUiMidi(sourceName, cmd, channel, d1, msgType, d2, dispatchedDrum);
                    return;
                }
            } else {
                msgType = "note_off";
                Integer offDrum = P61xOctapadHelper.matchDrumPad(this.uiMappings, "note", channel, d1, 127);
                if (offDrum != null) {
                    int oIdx = offDrum.intValue();
                    if (oIdx >= 0 && oIdx < P61xOctapadHelper.getOctapadCount()
                            && P61xOctapadHelper.isGateMode(oIdx) && ptr != 0L) {
                        NativeDsp.nativeTriggerDrumPad(ptr, oIdx, 0, 1);
                    }
                    drumReleaseHandled = true;
                }
            }
        } else if (cmd == 0x80) {
            msgType = "note_off";
            Integer offDrum = P61xOctapadHelper.matchDrumPad(this.uiMappings, "note", channel, d1, 127);
            if (offDrum != null) {
                int oIdx = offDrum.intValue();
                if (oIdx >= 0 && oIdx < P61xOctapadHelper.getOctapadCount()
                        && P61xOctapadHelper.isGateMode(oIdx) && ptr != 0L) {
                    NativeDsp.nativeTriggerDrumPad(ptr, oIdx, 0, 1);
                }
                drumReleaseHandled = true;
            }
        } else if (cmd == 0xB0) {
            msgType = "cc";
        } else if (cmd == 0xC0) {
            msgType = "pc";
        } else if (cmd == 0xE0) {
            msgType = "pitchbend";
        }

        boolean allowSynth = (channel != 10) || P61xZoneManager.isAnyActiveZoneOnChannel10();
        if (allowSynth && ptr != 0L && !drumReleaseHandled) {
            if (cmd == 0x90) {
                if (!isMappedTriggerNote(d1, channel)) {
                    if (d2 > 0) {
                        NativeDsp.nativeNoteOnCh(ptr, channel, d1, d2);
                    } else {
                        NativeDsp.nativeNoteOffCh(ptr, channel, d1);
                    }
                }
            } else if (cmd == 0x80) {
                if (!isMappedTriggerNote(d1, channel)) {
                    NativeDsp.nativeNoteOffCh(ptr, channel, d1);
                }
            } else if (cmd == 0xE0) {
                int bend = ((d2 & 0x7F) << 7) | (d1 & 0x7F);
                NativeDsp.nativePitchBendCh(ptr, channel, bend);
            } else if (cmd == 0xB0) {
                if (d1 == 121) {
                    NativeDsp.nativeSendPerformanceCcCh(ptr, channel, 11, 127);
                    NativeDsp.nativeSendPerformanceCcCh(ptr, channel, 64, 0);
                    NativeDsp.nativeSendPerformanceCcCh(ptr, channel, 1, 0);
                } else if (d1 == 1 || d1 == 11 || d1 == 64 || d1 == 66 || d1 == 67) {
                    NativeDsp.nativeSendPerformanceCcCh(ptr, channel, d1, d2);
                }
            }
        }

        emitUiMidi(sourceName, status, channel, d1, msgType, d2, null);
    }

    void onEnhancedMidiBytes(String sourceName, byte[] data, int offset, int count) {
        handleRawPacket(sourceName, data, offset, count);
    }

    public void start() {
        try {
            UsbMidiEnhanced.start(this, this.ctx, this.listener);
        } catch (Throwable t) {
            Log.w("P61xConsole", "UsbMidiController.start failed", t);
        }
    }

    public void stop() {
        try {
            UsbMidiEnhanced.stop(this);
        } catch (Throwable t) {
            Log.w("P61xConsole", "UsbMidiController.stop failed", t);
        }
    }

    public String getActivePortName() {
        return UsbMidiEnhanced.getActivePortName(this);
    }

    public JSONArray listInputPortsJson() {
        return UsbMidiEnhanced.listInputPortsJson(this);
    }

    public void selectInputPort(String portId) {
        UsbMidiEnhanced.selectInputPort(this, portId);
    }

    public void setMappings(JSONObject m) {}
}
