#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BUILD_DIR="$ROOT_DIR/build"
DIST_DIR="$ROOT_DIR/dist"
WIN_SRC="$ROOT_DIR/windows"
CACHE_DIR="$BUILD_DIR/mac_cache"
mkdir -p "$BUILD_DIR" "$DIST_DIR" "$CACHE_DIR"

VERSION_JSON="$ROOT_DIR/version.json"
VERSION_NAME="${VERSION_NAME:-$(python3 -c "import json; print(json.load(open('$VERSION_JSON'))['versionName'])")}"
VERSION_CODE="${VERSION_CODE:-$(python3 -c "import json; print(json.load(open('$VERSION_JSON'))['versionCode'])")}"

DMG_FILENAME="P61x_Console_macOS_v${VERSION_NAME}.dmg"
ZIP_FILENAME="P61x_Console_macOS_v${VERSION_NAME}.zip"
OUT_DMG="${1:-$DIST_DIR/$DMG_FILENAME}"
OUT_ZIP="${2:-$DIST_DIR/$ZIP_FILENAME}"

echo "=== Building P61x Console macOS (.app + .dmg + .zip) v${VERSION_NAME} (code=${VERSION_CODE}) ==="

for tool in clang pkg-config dylibbundler python3 unzip curl sips iconutil hdiutil ditto codesign otool nm shasum; do
  command -v "$tool" >/dev/null 2>&1 || { echo "[ERROR] Missing required macOS tool: $tool" >&2; exit 1; }
done

# 1. Reassemble & verify base_template.apk for core soundbank/pad/drum assets
BASE_APK="$BUILD_DIR/base_template.apk"
if [[ ! -f "$BASE_APK" ]]; then
  echo "[STEP] Reassembling base_template.apk from base_pack/..."
  cat "$ROOT_DIR"/base_pack/base_template.apk.part_* > "$BASE_APK"
fi
if [[ -f "$ROOT_DIR/base_pack/base_template.sha256" ]]; then
  EXPECTED_SHA="$(awk '{print $1}' "$ROOT_DIR/base_pack/base_template.sha256")"
  ACTUAL_SHA="$(shasum -a 256 "$BASE_APK" | awk '{print $1}')"
  if [[ "$EXPECTED_SHA" != "$ACTUAL_SHA" ]]; then
    cat "$ROOT_DIR"/base_pack/base_template.apk.part_* > "$BASE_APK"
    ACTUAL_SHA="$(shasum -a 256 "$BASE_APK" | awk '{print $1}')"
    [[ "$EXPECTED_SHA" == "$ACTUAL_SHA" ]] || { echo "[ERROR] base_template.apk SHA mismatch" >&2; exit 1; }
  fi
fi

# 2. Prepare .app bundle directory structure
STAGE_PARENT="$BUILD_DIR/macos_stage"
APP_NAME="P61x Console.app"
APP_DIR="$STAGE_PARENT/$APP_NAME"
APP_CONTENTS="$APP_DIR/Contents"
APP_MACOS="$APP_CONTENTS/MacOS"
APP_RES="$APP_CONTENTS/Resources"
APP_CODE="$APP_RES/app"
RUNTIME_DIR="$APP_RES/runtime"

rm -rf "$STAGE_PARENT"
mkdir -p "$APP_MACOS" "$APP_CODE"/{dsp/libs,ui,Libraries,config,drum_pads,pad_loops,soundbank,soundimages,soundfonts}

# 3. Compile native macOS C DSP engine (libstagerig_dsp.dylib) against FluidSynth + PortAudio (CoreAudio)
echo "[STEP] Compiling native libstagerig_dsp.dylib..."
BREW_PREFIX="$(brew --prefix)"
FLUID_PREFIX="$(brew --prefix fluid-synth)"
PA_PREFIX="$(brew --prefix portaudio)"
FLUID_CFLAGS="-I${FLUID_PREFIX}/include -I${PA_PREFIX}/include -I${BREW_PREFIX}/include"
FLUID_LIBS="-L${FLUID_PREFIX}/lib -L${PA_PREFIX}/lib -L${BREW_PREFIX}/lib -lfluidsynth -lportaudio"

clang -O3 -shared -fPIC -fno-math-errno -std=gnu11 -mmacosx-version-min=15.0 \
  -Wall -Wno-unused-function -Wno-unused-variable \
  "$ROOT_DIR/native/stagerig_dsp.c" \
  -o "$APP_CODE/dsp/libstagerig_dsp.dylib" \
  -Wl,-install_name,@rpath/libstagerig_dsp.dylib \
  $FLUID_CFLAGS $FLUID_LIBS -framework CoreAudio -lpthread -lm

NM_DEF="$(nm -gU "$APP_CODE/dsp/libstagerig_dsp.dylib")"
for sym in stagerig_create stagerig_render_block stagerig_note_on_ch stagerig_set_zone_channel stagerig_set_zone_enabled stagerig_get_telemetry_v3 stagerig_panic stagerig_pa_refresh stagerig_audio_hardware_signature stagerig_set_zone_velocity_curve stagerig_set_patch_remain stagerig_begin_preset_switch stagerig_release_held_notes stagerig_is_sfid_in_use stagerig_load_sfz stagerig_set_zone_gain_trim stagerig_set_drum_pad_pro stagerig_get_telemetry_v4 stagerig_get_engine_health; do
  grep -q "$sym" <<< "$NM_DEF" || { echo "[ERROR] Missing exported symbol $sym in libstagerig_dsp.dylib" >&2; exit 1; }
done
nm -u "$APP_CODE/dsp/libstagerig_dsp.dylib" | grep -q "fluid_synth_sfcount" || { echo "[ERROR] Missing imported fluid_synth_sfcount in libstagerig_dsp.dylib" >&2; exit 1; }

echo "[STEP] Bundling Homebrew audio/synth dylibs inside .app via dylibbundler..."
dylibbundler -of -b \
  -x "$APP_CODE/dsp/libstagerig_dsp.dylib" \
  -d "$APP_CODE/dsp/libs" \
  -p "@loader_path/libs"

# Fix nested dylibbundler install_name references inside dsp/libs/*.dylib (@loader_path/libs/foo -> @loader_path/foo)
python3 - "$APP_CODE/dsp/libs" << 'PY'
import glob, os, subprocess, sys
libs_dir = sys.argv[1]
for dl in sorted(glob.glob(os.path.join(libs_dir, "*.dylib"))):
    base = os.path.basename(dl)
    subprocess.run(["install_name_tool", "-id", f"@loader_path/{base}", dl], check=True)
    out = subprocess.check_output(["otool", "-L", dl], text=True)
    for line in out.splitlines()[1:]:
        dep = line.strip().split(" (", 1)[0]
        if dep.startswith("@loader_path/libs/"):
            sib = dep.split("@loader_path/libs/", 1)[1]
            subprocess.run(["install_name_tool", "-change", dep, f"@loader_path/{sib}", dl], check=True)
PY

for dl in "$APP_CODE/dsp/libstagerig_dsp.dylib" "$APP_CODE/dsp/libs/"*.dylib; do
  [[ -e "$dl" ]] || continue
  if otool -L "$dl" | grep -qE "/opt/homebrew/|/usr/local/"; then
    echo "[ERROR] Non-portable Homebrew/usr-local path left in $dl:" >&2
    otool -L "$dl" >&2
    exit 1
  fi
done
echo "[OK] Native libstagerig_dsp.dylib and transitive dylibs self-contained"

# 4. Copy application scripts, shared assets, and non-destructive default configs
cp "$WIN_SRC"/*.py "$WIN_SRC/requirements-windows.txt" "$APP_CODE/"
cp "$ROOT_DIR/version.json" "$ROOT_DIR/soundpacks.json" "$APP_CODE/"
cp "$ROOT_DIR/android/mobile_catalog.json" "$APP_CODE/"
cp -r "$WIN_SRC"/Libraries/* "$APP_CODE/Libraries/"
cp -r "$WIN_SRC"/config/* "$APP_CODE/config/"
cp -r "$WIN_SRC"/ui_assets/* "$APP_CODE/ui/"
cp "$ROOT_DIR/ui/index.html" "$APP_CODE/ui/index.html"
cp -r "$ROOT_DIR/android/soundimages/"* "$APP_CODE/soundimages/"
find "$APP_CODE" -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true

echo "[STEP] Extracting core shared audio assets from base_template.apk..."
python3 - "$BASE_APK" "$ROOT_DIR/soundpacks.json" "$APP_CODE" << 'PY'
import json, os, sys, zipfile

base_apk, manifest_path, stage_dir = sys.argv[1:4]
core_assets = set("assets/" + p for p in json.load(open(manifest_path, encoding="utf-8"))["coreAssetFiles"])
ALLOWED_PADS = {f"assets/pad_loops/pad_layer_{i}.ogg" for i in range(4)}

with zipfile.ZipFile(base_apk, "r") as zf:
    for info in zf.infolist():
        fn = info.filename
        if fn.endswith("/"):
            continue
        rel = None
        if fn.startswith("assets/drum_pads/"):
            rel = fn[len("assets/"):]
        elif fn in ALLOWED_PADS:
            rel = fn[len("assets/"):]
        elif fn in core_assets and fn.startswith("assets/soundbank/"):
            rel = fn[len("assets/"):]
        if rel:
            out_path = os.path.join(stage_dir, rel)
            os.makedirs(os.path.dirname(out_path), exist_ok=True)
            with open(out_path, "wb") as f:
                f.write(zf.read(fn))
PY

# 5. Bundle standalone Python 3.12 (arm64-apple-darwin) + PySide6 + numpy + python-rtmidi
PY_TARBALL="$CACHE_DIR/python-3.12-macos-arm64.tar.gz"
if [[ ! -f "$PY_TARBALL" ]]; then
  echo "[STEP] Downloading standalone Python 3.12 runtime (aarch64-apple-darwin)..."
  PINNED_URL="https://github.com/astral-sh/python-build-standalone/releases/download/20261124/cpython-3.12.16%2B20261124-aarch64-apple-darwin-install_only.tar.gz"
  if ! curl -fsSL -L "$PINNED_URL" -o "$PY_TARBALL"; then
    RESOLVED_URL="$(python3 - << 'PY'
import json, urllib.request
req = urllib.request.Request(
    "https://api.github.com/repos/astral-sh/python-build-standalone/releases/latest",
    headers={"User-Agent": "P61x-Console-Build"},
)
with urllib.request.urlopen(req, timeout=30) as r:
    rel = json.load(r)
for a in rel.get("assets", []):
    n = a.get("name", "")
    if n.startswith("cpython-3.12.") and n.endswith("aarch64-apple-darwin-install_only.tar.gz"):
        print(a["browser_download_url"])
        break
PY
)"
    [[ -n "$RESOLVED_URL" ]] || { echo "[ERROR] Could not locate Python 3.12 macOS standalone release" >&2; exit 1; }
    curl -fsSL -L "$RESOLVED_URL" -o "$PY_TARBALL"
  fi
fi

rm -rf "$APP_RES/python" "$RUNTIME_DIR"
tar -xzf "$PY_TARBALL" -C "$APP_RES"
mv "$APP_RES/python" "$RUNTIME_DIR"

echo "[STEP] Installing PySide6, numpy, python-rtmidi into bundled macOS runtime..."
"$RUNTIME_DIR/bin/python3" -m pip install --no-cache-dir --upgrade pip >/dev/null
"$RUNTIME_DIR/bin/python3" -m pip install --no-cache-dir \
  "PySide6>=6.7,<6.9" "numpy>=1.26,<2.2" "python-rtmidi>=1.5.0"

# Clean unused Qt tools, broken external sqldrivers & bytecode caches to keep bundle self-contained and clean
PYSIDE_DIR="$RUNTIME_DIR/lib/python3.12/site-packages/PySide6"
rm -rf "$RUNTIME_DIR/include" "$RUNTIME_DIR/share/doc" "$RUNTIME_DIR/share/man" \
       "$PYSIDE_DIR/Assistant.app" "$PYSIDE_DIR/Designer.app" "$PYSIDE_DIR/Linguist.app" \
       "$PYSIDE_DIR/examples" "$PYSIDE_DIR/doc" "$PYSIDE_DIR/include" "$PYSIDE_DIR/typesystems" \
       "$PYSIDE_DIR/metatypes" "$PYSIDE_DIR/glue" "$PYSIDE_DIR/Qt/qml" \
       "$PYSIDE_DIR/Qt/plugins/sqldrivers" 2>/dev/null || true
rm -f "$PYSIDE_DIR/"{balsam,balsamui,lupdate,lrelease,qmllint,qmlformat,svgtoqml} 2>/dev/null || true
find "$RUNTIME_DIR" -type f -name "*.pyi" -delete 2>/dev/null || true
find "$RUNTIME_DIR" -type d -name "__pycache__" -exec rm -rf {} + 2>/dev/null || true

# Restore canonical macOS .framework symlink structure stripped by PyPI .whl packaging so codesign succeeds cleanly
echo "[STEP] Restoring macOS Qt .framework symlinks..."
python3 - "$PYSIDE_DIR/Qt/lib" << 'PY'
import os, shutil, sys
qt_lib = sys.argv[1]
count = 0
for entry in sorted(os.listdir(qt_lib)):
    if not entry.endswith(".framework"):
        continue
    fw = os.path.join(qt_lib, entry)
    fw_name = entry[:-len(".framework")]
    ver_a = os.path.join(fw, "Versions", "A")
    if not os.path.isdir(ver_a):
        continue
    cur_link = os.path.join(fw, "Versions", "Current")
    if os.path.islink(cur_link) or os.path.exists(cur_link):
        if os.path.islink(cur_link):
            os.unlink(cur_link)
        else:
            shutil.rmtree(cur_link)
    os.symlink("A", cur_link)

    for sub in ("Resources", "Helpers"):
        va_sub = os.path.join(ver_a, sub)
        top_sub = os.path.join(fw, sub)
        if os.path.exists(va_sub):
            if os.path.islink(top_sub):
                os.unlink(top_sub)
            elif os.path.isdir(top_sub):
                shutil.rmtree(top_sub)
            os.symlink(f"Versions/Current/{sub}", top_sub)

    va_bin = os.path.join(ver_a, fw_name)
    top_bin = os.path.join(fw, fw_name)
    if os.path.exists(va_bin):
        if os.path.islink(top_bin) or os.path.isfile(top_bin):
            os.unlink(top_bin)
        os.symlink(f"Versions/Current/{fw_name}", top_bin)
    count += 1
print(f"[OK] Normalized {count} Qt .framework bundles")
PY

# 6. Build macOS .icns AppIcon + Info.plist + native Mach-O launcher
echo "[STEP] Generating AppIcon.icns and Info.plist..."
ICON_PNG="$WIN_SRC/ui_assets/p61x-keyboard.png"
ICONSET_DIR="$BUILD_DIR/AppIcon.iconset"
rm -rf "$ICONSET_DIR"
mkdir -p "$ICONSET_DIR"
sips -z 16 16     "$ICON_PNG" --out "$ICONSET_DIR/icon_16x16.png" >/dev/null
sips -z 32 32     "$ICON_PNG" --out "$ICONSET_DIR/icon_16x16@2x.png" >/dev/null
sips -z 32 32     "$ICON_PNG" --out "$ICONSET_DIR/icon_32x32.png" >/dev/null
sips -z 64 64     "$ICON_PNG" --out "$ICONSET_DIR/icon_32x32@2x.png" >/dev/null
sips -z 128 128   "$ICON_PNG" --out "$ICONSET_DIR/icon_128x128.png" >/dev/null
sips -z 256 256   "$ICON_PNG" --out "$ICONSET_DIR/icon_128x128@2x.png" >/dev/null
sips -z 256 256   "$ICON_PNG" --out "$ICONSET_DIR/icon_256x256.png" >/dev/null
sips -z 512 512   "$ICON_PNG" --out "$ICONSET_DIR/icon_256x256@2x.png" >/dev/null
sips -z 512 512   "$ICON_PNG" --out "$ICONSET_DIR/icon_512x512.png" >/dev/null
sips -z 1024 1024 "$ICON_PNG" --out "$ICONSET_DIR/icon_512x512@2x.png" >/dev/null 2>&1 || cp "$ICON_PNG" "$ICONSET_DIR/icon_512x512@2x.png"
iconutil -c icns "$ICONSET_DIR" -o "$APP_RES/AppIcon.icns"

cat > "$APP_CONTENTS/Info.plist" << PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>P61x Console</string>
  <key>CFBundleDisplayName</key>
  <string>P61x Console</string>
  <key>CFBundleIdentifier</key>
  <string>com.p61x.console</string>
  <key>CFBundleVersion</key>
  <string>${VERSION_CODE}</string>
  <key>CFBundleShortVersionString</key>
  <string>${VERSION_NAME}</string>
  <key>CFBundleExecutable</key>
  <string>P61x Console</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>LSMinimumSystemVersion</key>
  <string>15.0</string>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSMicrophoneUsageDescription</key>
  <string>P61x Console utiliza dispositivos de áudio CoreAudio para reprodução em baixa latência.</string>
  <key>NSBluetoothAlwaysUsageDescription</key>
  <string>P61x Console utiliza Bluetooth Low Energy para conexão sem fio com controladores MIDI.</string>
</dict>
</plist>
PLIST

echo "[STEP] Compiling native Mach-O launcher Contents/MacOS/P61x Console..."
clang -O2 -mmacosx-version-min=15.0 -Wall -Wextra \
  "$WIN_SRC/installer/p61x_mac_launcher.c" \
  -o "$APP_MACOS/P61x Console"
chmod 755 "$APP_MACOS/P61x Console"

# 7. Sign ALL nested Mach-O binaries bottom-up: loose .dylib/.so/bins -> QtWebEngineProcess.app (with entitlements) -> .framework bundles -> outer .app
echo "[STEP] Ad-hoc signing all Mach-O binaries & nested bundles..."
xattr -cr "$APP_DIR"
chmod -R u+w "$APP_DIR"

python3 - "$APP_CONTENTS" "$APP_MACOS/P61x Console" << 'PY'
import os, subprocess, sys
contents_dir, main_exe = sys.argv[1:3]
targets = []
for root, dirs, files in os.walk(contents_dir):
    # Skip .framework and nested .app trees here; they are signed cleanly as bundles below
    dirs[:] = [d for d in dirs if not d.endswith(".framework") and not d.endswith(".app")]
    for fn in files:
        p = os.path.join(root, fn)
        if os.path.islink(p):
            continue
        if os.path.abspath(p) == os.path.abspath(main_exe):
            continue
        try:
            with open(p, "rb") as f:
                hdr = f.read(4)
        except Exception:
            continue
        if hdr in (b"\xcf\xfa\xed\xfe", b"\xfe\xed\xfa\xcf", b"\xca\xfe\xba\xbe", b"\xbe\xba\xfe\xca"):
            targets.append(p)

print(f"[INFO] Signing {len(targets)} standalone Mach-O files...")
for p in targets:
    subprocess.run(["codesign", "--force", "--sign", "-", "--timestamp=none", p], check=True)
PY

while IFS= read -r -d '' helper; do
  ent="$helper/Contents/Resources/QtWebEngineProcess.entitlements"
  if [[ -f "$ent" ]]; then
    codesign --force --sign - --timestamp=none --entitlements "$ent" "$helper"
  else
    codesign --force --sign - --timestamp=none "$helper"
  fi
  codesign --verify --deep --strict "$helper"
done < <(find "$APP_CONTENTS" -type d -name "QtWebEngineProcess.app" -print0)

while IFS= read -r -d '' fw; do
  codesign --force --sign - --timestamp=none "$fw"
done < <(find "$PYSIDE_DIR/Qt/lib" -maxdepth 1 -type d -name "*.framework" -print0)

codesign --force --sign - --timestamp=none "$APP_MACOS/P61x Console"
codesign --force --sign - --timestamp=none "$APP_DIR"
codesign --verify --deep --strict "$APP_DIR"

python3 - "$APP_DIR" << 'PY'
import os, struct, sys
app_dir = sys.argv[1]
unsigned = []
bad_deps = []
for root, _, files in os.walk(app_dir):
    for fn in files:
        p = os.path.join(root, fn)
        if os.path.islink(p):
            continue
        try:
            with open(p, "rb") as f:
                data = f.read()
        except Exception:
            continue
        if len(data) < 32:
            continue
        magic = struct.unpack("<I", data[:4])[0]
        off = 0
        if magic in (0xcafebabe, 0xbebafeca):
            nfat = struct.unpack(">I", data[4:8])[0]
            if nfat > 0 and len(data) >= 28:
                _, _, off, _, _ = struct.unpack(">IIIII", data[8:28])
        if len(data) < off + 32:
            continue
        m64, _, _, _, ncmds, _, _, _ = struct.unpack("<8I", data[off:off+32])
        if m64 != 0xfeedfacf:
            continue
        pos = off + 32
        has_sig = False
        deps = []
        for _ in range(ncmds):
            if pos + 8 > len(data):
                break
            cmd, cmdsize = struct.unpack("<II", data[pos:pos+8])
            if cmd == 0x1d:
                has_sig = True
            elif cmd in (0x0c, 0x18, 0x80000018, 0x8000001f):
                stroff = struct.unpack("<I", data[pos+8:pos+12])[0]
                s = data[pos+stroff:pos+cmdsize].split(b"\x00", 1)[0].decode("utf-8", "replace")
                if not s.startswith(("/usr/lib/", "/System/", "@")):
                    deps.append(s)
            pos += cmdsize
        rel = os.path.relpath(p, app_dir)
        if not has_sig:
            unsigned.append(rel)
        if deps:
            bad_deps.append((rel, deps))
assert not unsigned, f"Unsigned Mach-O binaries remain: {unsigned[:10]}"
assert not bad_deps, f"External non-portable dylib refs remain: {bad_deps[:10]}"
print("[OK] 100% of Mach-O binaries signed & self-contained (0 unsigned, 0 broken external deps)")
PY

echo "[STEP] Running bundled macOS runtime + DSP smoke test..."
TMP_HOME="$BUILD_DIR/mac_smoke_home"
rm -rf "$TMP_HOME"
mkdir -p "$TMP_HOME/Library/Application Support/P61xConsole" "$TMP_HOME/Library/Logs/P61xConsole"

# Pre-seed a user mapping to prove bundle initialization preserves existing user config
cat > "$TMP_HOME/Library/Application Support/P61xConsole/ui_mappings.json" << 'JSON'
{"custom_preserve_test": {"channel": 1, "cc": 74, "type": "cc"}}
JSON

CHECK_OUT="$(HOME="$TMP_HOME" QT_QPA_PLATFORM=offscreen "$APP_MACOS/P61x Console" --check)"
echo "$CHECK_OUT"
EXPECT_TIMBRES="$(python3 -c "import json; print(len(json.load(open('$ROOT_DIR/android/mobile_catalog.json'))['timbre_catalog']))")"
grep -q "Timbres Catalogados: ${EXPECT_TIMBRES}" <<< "$CHECK_OUT"
grep -q "Pad 5 Camadas Ready: True" <<< "$CHECK_OUT"

HOME="$TMP_HOME" QT_QPA_PLATFORM=offscreen PYTHONPATH="$APP_CODE" \
"$RUNTIME_DIR/bin/python3" - "$APP_CODE" "$TMP_HOME" << 'PY'
import ctypes, json, os, sys
import numpy as np
import rtmidi
from PySide6 import QtWidgets, QtWebEngineWidgets  # noqa: F401

app_dir, tmp_home = sys.argv[1:3]
from standalone_timbre_catalog import BASE_WRITABLE, CONFIG_DIR
from standalone_audio_engine import _get_sndfile_lib

assert BASE_WRITABLE is False, f"Expected BASE_WRITABLE=False inside .app bundle, got {BASE_WRITABLE}"
expected_cfg = os.path.join(tmp_home, "Library", "Application Support", "P61xConsole")
assert os.path.abspath(CONFIG_DIR) == os.path.abspath(expected_cfg), (CONFIG_DIR, expected_cfg)
assert _get_sndfile_lib(), "Bundled libsndfile dylib not loaded!"

with open(os.path.join(CONFIG_DIR, "ui_mappings.json"), "r", encoding="utf-8") as f:
    preserved = json.load(f)
assert "custom_preserve_test" in preserved, "Existing user ui_mappings.json was overwritten!"

with open(os.path.join(CONFIG_DIR, "audio_config.json"), "r", encoding="utf-8") as f:
    acfg = json.load(f)
assert acfg.get("max_zones") == 6, acfg
assert abs(float(acfg["master_fx"]["dly_feedback"]) - 0.22) < 1e-6, acfg
assert abs(float(acfg["master_fx"]["dly_level"]) - 0.27) < 1e-6, acfg

dsp_path = os.path.join(app_dir, "dsp", "libstagerig_dsp.dylib")
lib = ctypes.CDLL(dsp_path)
lib.stagerig_create.argtypes = [ctypes.c_float]
lib.stagerig_create.restype = ctypes.c_void_p
lib.stagerig_destroy.argtypes = [ctypes.c_void_p]
lib.stagerig_set_zone_channel.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
lib.stagerig_set_zone_enabled.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]

dsp = lib.stagerig_create(44100.0)
assert dsp, "stagerig_create failed"
lib.stagerig_set_zone_channel(dsp, 0, 1)
lib.stagerig_set_zone_enabled(dsp, 0, 1)
lib.stagerig_destroy(dsp)

mi = rtmidi.MidiIn()
_ = mi.get_ports()
print("[OK] macOS bundle Mach-O launcher, PySide6 WebEngine, libsndfile pads, rtmidi CoreMIDI & config preservation verified!")
PY
rm -rf "$TMP_HOME"

# 8. Create distributable .zip and .dmg (with /Applications drop target)
mkdir -p "$(dirname "$OUT_ZIP")" "$(dirname "$OUT_DMG")"
rm -f "$OUT_ZIP" "$OUT_DMG"

echo "[STEP] Creating macOS ZIP archive: $OUT_ZIP..."
ditto -c -k --keepParent "$APP_DIR" "$OUT_ZIP"

echo "[STEP] Creating macOS DMG image: $OUT_DMG..."
DMG_STAGE="$BUILD_DIR/macos_dmg_stage"
rm -rf "$DMG_STAGE"
mkdir -p "$DMG_STAGE"
ditto "$APP_DIR" "$DMG_STAGE/$APP_NAME"
ln -s /Applications "$DMG_STAGE/Applications"

DMG_CREATED=0
for attempt in 1 2 3; do
  if hdiutil create \
    -volname "P61x Console v${VERSION_NAME}" \
    -srcfolder "$DMG_STAGE" \
    -fs HFS+ \
    -ov \
    -format UDZO \
    "$OUT_DMG" >/dev/null; then
    DMG_CREATED=1
    break
  fi
  echo "[WARN] hdiutil create attempt $attempt failed, retrying..."
  sleep 2
done
[[ "$DMG_CREATED" == "1" ]] || { echo "[ERROR] hdiutil create failed after 3 attempts" >&2; exit 1; }

rm -rf "$DMG_STAGE"

echo "[DONE] macOS DMG: $OUT_DMG ($(du -h "$OUT_DMG" | awk '{print $1}'))"
echo "[DONE] macOS ZIP: $OUT_ZIP ($(du -h "$OUT_ZIP" | awk '{print $1}'))"
