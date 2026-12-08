package com.p61x.keyboard;

import android.app.Activity;
import android.content.Intent;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.LinearLayout;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private P61xEngine engine;
    private LinearLayout splashOverlay;
    private WebView webView;

    private void enterImmersiveMode() {
        P61xPatch.enterImmersiveModeSafe(this);
    }

    private void lambda$onCreate$0() {
        P61xPatch.registerActivity(this);
        try {
            P61xSoundPackManager.migrateSavedPresetsIfNeeded(this);
            P61xEngine eng = this.engine;
            if (eng != null) {
                eng.initialize();
                P61xPatch.markEngineReady(eng);
            }
            if (!isFinishing() && !isDestroyed()) {
                runOnUiThread(new MainActivity$$ExternalSyntheticLambda8(this));
            }
        } catch (Throwable t) {
            P61xPatch.handleInitError(this, this.splashOverlay, t);
        }
    }

    void dispatchPatchEvent(JSONObject ev) {
        P61xPatch.dispatchEventOnWebView(this, this.webView, ev);
    }

    @Override
    protected void onResume() {
        super.onResume();
        P61xPatch.registerActivity(this);
        P61xPatch.enterImmersiveModeSafe(this);
        P61xPatch.safeOnResume(this.engine);
    }

    @Override
    protected void onDestroy() {
        P61xPatch.clearActivity(this);
        P61xEngine eng = this.engine;
        P61xPatch.clearEngineReady(eng);
        if (eng != null) {
            try {
                eng.shutdown();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    private void onActivityResult$orig(int requestCode, int resultCode, Intent data) {}

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        P61xEngine eng = this.engine != null ? this.engine : P61xPatch.getReadyEngine();
        if (P61xBackupHelper.handleActivityResult(this, eng, requestCode, resultCode, data)) {
            return;
        }
        onActivityResult$orig(requestCode, resultCode, data);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            P61xPatch.enterImmersiveModeSafe(this);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        BleMidiHelper.onPermissionsResult(this, requestCode, permissions, grantResults);
    }

    public final class MobileBridge {
        @JavascriptInterface
        public String getAppVersion() {
            return P61xUpdater.getAppVersionJson(MainActivity.this);
        }

        @JavascriptInterface
        public void checkGithubUpdate() {
            P61xUpdater.checkGithubUpdateAsync(MainActivity.this);
        }

        @JavascriptInterface
        public void downloadAndInstallUpdate(String apkUrl) {
            P61xUpdater.downloadAndInstallUpdateAsync(MainActivity.this, apkUrl);
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            P61xUpdater.openExternalUrl(MainActivity.this, url);
        }

        @JavascriptInterface
        public String rescanMidiDevices() {
            return UsbMidiEnhanced.rescanActiveJson();
        }

        @JavascriptInterface
        public int setGlobalTranspose(int semitones) {
            return P61xAudioHelper.setGlobalTranspose(semitones);
        }

        @JavascriptInterface
        public int getGlobalTranspose() {
            return P61xAudioHelper.getGlobalTranspose();
        }

        @JavascriptInterface
        public void startBleMidiScan(boolean includeAllBle) {
            BleMidiHelper.startScan(MainActivity.this, includeAllBle);
        }

        @JavascriptInterface
        public void stopBleMidiScan() {
            BleMidiHelper.stopScan();
        }

        @JavascriptInterface
        public void connectBleMidiDevice(String address) {
            BleMidiHelper.connectDevice(MainActivity.this, address);
        }

        @JavascriptInterface
        public void disconnectBleMidiDevice(String address) {
            BleMidiHelper.disconnectDevice(address);
        }

        @JavascriptInterface
        public String getSoundPacksStatus() {
            return P61xSoundPackManager.getStatusJson(MainActivity.this);
        }

        @JavascriptInterface
        public void downloadSoundPack(String packId) {
            P61xSoundPackManager.downloadPackAsync(MainActivity.this, packId);
        }

        @JavascriptInterface
        public String removeSoundPack(String packId) {
            return P61xSoundPackManager.removePack(MainActivity.this, packId);
        }

        @JavascriptInterface
        public String getAudioRouteStatus() {
            return P61xAudioHelper.getAudioRouteStatusJson(MainActivity.this, P61xPatch.getReadyEngine());
        }

        @JavascriptInterface
        public String setZoneChannel(int zoneIdx, int channel) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setZoneChannel(zoneIdx, channel) : "{}";
        }

        @JavascriptInterface
        public String setActiveZoneCount(int count) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setActiveZoneCount(count) : "{}";
        }

        @JavascriptInterface
        public String setMaxZonesSetting(int maxZones) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setMaxZonesSetting(maxZones) : "{}";
        }

        @JavascriptInterface
        public String setZoneVelocityCurve(int zoneIdx, int curve) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setZoneVelocityCurve(zoneIdx, curve) : "{}";
        }

        @JavascriptInterface
        public String setPatchRemain(boolean enabled) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setPatchRemain(enabled) : "{}";
        }

        @JavascriptInterface
        public void exportBackupZipDialog() {
            P61xBackupHelper.startExportDialog(MainActivity.this);
        }

        @JavascriptInterface
        public void importBackupZipDialog() {
            P61xBackupHelper.startImportDialog(MainActivity.this);
        }

        @JavascriptInterface
        public String setOctapadCount(int count) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setOctapadCount(count) : "{}";
        }

        @JavascriptInterface
        public String setDrumPadPro(int padIdx, int chokeGroup, int triggerMode, int pan) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.setDrumPadPro(padIdx, chokeGroup, triggerMode, pan) : "{}";
        }

        @JavascriptInterface
        public String saveDrumKit(String kitName) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.saveDrumKit(kitName) : "{}";
        }

        @JavascriptInterface
        public String loadDrumKit(String kitName) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.loadDrumKit(kitName) : "{}";
        }

        @JavascriptInterface
        public String saveControllerProfileWithOctapad(String profileName, String jsonMappings, int octapadCount) {
            P61xEngine eng = P61xPatch.getReadyEngine();
            return eng != null ? eng.saveControllerProfileWithOctapad(profileName, jsonMappings, octapadCount) : "{}";
        }

        @JavascriptInterface
        public String setStudyModeEnabled(boolean enabled) {
            return P61xStudyHelper.setStudyModeEnabled(MainActivity.this, MainActivity.this.webView, enabled);
        }

        @JavascriptInterface
        public void searchStudyYoutube(String query) {
            P61xStudyHelper.searchYoutubeAsync(query);
        }

        @JavascriptInterface
        public void suggestStudyYoutube(String query) {
            P61xStudyHelper.suggestYoutubeAsync(query);
        }

        @JavascriptInterface
        public void studyLoadVideo(String videoId) {
            P61xStudyHelper.loadVideo(MainActivity.this, MainActivity.this.webView, videoId);
        }

        @JavascriptInterface
        public void studyControl(String cmd, double val) {
            P61xStudyHelper.control(MainActivity.this, MainActivity.this.webView, cmd, val);
        }

        @JavascriptInterface
        public void studySetVideoLayout(boolean visible, double x, double y, double w, double h) {
            P61xStudyHelper.setVideoLayout(MainActivity.this, MainActivity.this.webView, visible, x, y, w, h);
        }
    }
}
