#!/usr/bin/env python3
"""
P61x Console - Independent Real-Time Stage Piano, Synth, 5-Layer Worship Pad & Drum Pad Workstation
(main.py — v1.3.3 Windows & Linux Standalone)

Powered by PySide6 + QWebEngineView + QWebChannel with an integrated Native C 4-Zone FluidSynth +
5-Band EQ + Stereo Chorus + Cathedral Reverb + BPM Ping-Pong Delay + 5-Layer Continuous Worship Pad +
4-Slot Stereo Drum Pad audio engine.
"""

from __future__ import annotations

import argparse
import collections
import ctypes
from datetime import datetime
import faulthandler
import http.server
import json
import os
import re
import signal
import subprocess
import sys
import threading
import traceback
import urllib.parse
import urllib.request
import webbrowser
from typing import Optional

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
PARENT_DIR = os.path.dirname(BASE_DIR)
if BASE_DIR not in sys.path:
    sys.path.insert(0, BASE_DIR)
_RUNTIME_LOG_HANDLE = None


def _early_windows_log_setup() -> str:
    global _RUNTIME_LOG_HANDLE
    if os.environ.get("P61X_RUNTIME_LOG") and _RUNTIME_LOG_HANDLE is not None:
        return os.environ["P61X_RUNTIME_LOG"]
    if ".app/Contents/" in BASE_DIR.replace("\\", "/") or BASE_DIR.startswith("/Applications/"):
        log_dir = os.path.expanduser("~/Library/Logs/P61xConsole")
    else:
        log_dir = os.path.join(BASE_DIR, "logs")
    try:
        os.makedirs(log_dir, exist_ok=True)
        probe = os.path.join(log_dir, ".write_test")
        with open(probe, "w", encoding="utf-8") as pf:
            pf.write("ok")
        os.remove(probe)
    except Exception:
        if sys.platform == "darwin":
            log_dir = os.path.expanduser("~/Library/Logs/P61xConsole")
        else:
            local_app = os.environ.get("LOCALAPPDATA") or os.path.expanduser("~")
            log_dir = os.path.join(local_app, "P61x Console", "logs")
        os.makedirs(log_dir, exist_ok=True)
    log_path = os.path.join(log_dir, "p61x_runtime.log")
    os.environ["P61X_RUNTIME_LOG"] = log_path
    try:
        log_file = open(log_path, "a", encoding="utf-8", buffering=1)
        _RUNTIME_LOG_HANDLE = log_file
        if sys.stdout is None:
            sys.stdout = log_file
        if sys.stderr is None:
            sys.stderr = log_file
        faulthandler.enable(file=log_file, all_threads=True)
    except Exception:
        pass
    return log_path


def _fatal_pre_qt_error(msg: str) -> None:
    try:
        log_dir = os.path.dirname(os.environ.get("P61X_RUNTIME_LOG") or os.path.join(BASE_DIR, "logs", "p61x_runtime.log"))
        os.makedirs(log_dir, exist_ok=True)
        err_path = os.path.join(log_dir, "p61x_startup_error.log")
        with open(err_path, "w", encoding="utf-8") as f:
            f.write(msg)
    except Exception:
        err_path = "logs/p61x_startup_error.log"
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.user32.MessageBoxW(
                None,
                f"Falha ao carregar módulos do P61x Console:\n\n{msg[:900]}\n\nDetalhes em: {err_path}",
                "P61x Console — Erro ao Iniciar",
                0x10,
            )
        except Exception:
            pass


_early_windows_log_setup()

if sys.platform == "win32":
    if hasattr(os, "add_dll_directory"):
        for _dll_dir in (
            BASE_DIR,
            os.path.join(BASE_DIR, "runtime"),
            os.path.join(BASE_DIR, "dsp"),
            os.path.join(BASE_DIR, "bin"),
        ):
            if os.path.isdir(_dll_dir):
                try:
                    os.add_dll_directory(_dll_dir)
                except Exception:
                    pass
    os.environ.setdefault("QTWEBENGINE_DISABLE_SANDBOX", "1")
    os.environ.setdefault(
        "QTWEBENGINE_CHROMIUM_FLAGS",
        "--disable-features=WebMidi,WebHID,WebUSB,HardwareMediaKeyHandling",
    )
else:
    os.environ.setdefault("QTWEBENGINE_DISABLE_SANDBOX", "1")
    os.environ.setdefault(
        "QTWEBENGINE_CHROMIUM_FLAGS",
        "--disable-features=WebMidi,WebHID,WebUSB,HardwareMediaKeyHandling",
    )

# =========================================================================
# MODO ESTUDO — Busca Rica no YouTube, Sugestões & Player Direto
# =========================================================================
_STUDY_YT_URL_RE = re.compile(
    r"(?:youtube\.com/(?:watch\?(?:.*&)?v=|embed/|shorts/)|youtu\.be/)([A-Za-z0-9_-]{11})"
)
_STUDY_YT_RAW_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
_STUDY_MOBILE_UA = (
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
)


def _extract_study_video_id(query: str) -> Optional[str]:
    m = _STUDY_YT_URL_RE.search(query or "")
    if m:
        return m.group(1)
    q = (query or "").strip()
    if _STUDY_YT_RAW_RE.match(q):
        return q
    return None


def _extract_balanced_json(html: str, marker: str = "ytInitialData") -> Optional[str]:
    idx = html.find(marker)
    if idx < 0:
        return None
    start = html.find("{", idx)
    if start < 0:
        return None
    depth = 0
    in_str = False
    esc = False
    for i in range(start, len(html)):
        ch = html[i]
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return html[start : i + 1]
    return None


def _read_yt_runs(obj) -> str:
    if not isinstance(obj, dict):
        return ""
    if obj.get("simpleText"):
        return str(obj["simpleText"])
    runs = obj.get("runs")
    if isinstance(runs, list):
        return "".join(str(r.get("text", "")) for r in runs if isinstance(r, dict))
    return ""


def _http_get_utf8(url: str, timeout: float = 10.0, with_yt_cookies: bool = False) -> str:
    headers = {
        "User-Agent": (
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
        ),
        "Accept-Language": "pt-BR,pt;q=0.9",
    }
    if with_yt_cookies:
        headers["Cookie"] = "CONSENT=YES+cb.20210328-17-p0.pt+FX+999; SOCS=CAI"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read(2_600_000).decode("utf-8", errors="replace")


def _suggest_youtube_queries(query: str, limit: int = 6) -> dict:
    q = str(query or "").strip()
    if len(q) < 2 or _extract_study_video_id(q):
        return {"query": q, "suggestions": []}
    url = (
        "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&hl=pt-BR&q="
        + urllib.parse.quote(q)
    )
    raw = _http_get_utf8(url, timeout=2.5, with_yt_cookies=False)
    arr = json.loads(raw)
    cand = arr[1] if isinstance(arr, list) and len(arr) > 1 and isinstance(arr[1], list) else []
    suggs = [str(s).strip() for s in cand if str(s).strip()][:limit]
    return {"query": q, "suggestions": suggs}


def _search_youtube_videos(query: str, limit: int = 20) -> dict:
    q = str(query or "").strip()
    if not q:
        return {"ok": False, "query": q, "items": [], "error": "Digite o nome da música ou cole o link do YouTube."}
    direct_id = _extract_study_video_id(q)
    if direct_id:
        title = f"Vídeo do YouTube ({direct_id})"
        author = "Link direto"
        try:
            oe = _http_get_utf8(
                f"https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v={direct_id}&format=json",
                timeout=3.0,
            )
            od = json.loads(oe)
            if od.get("title"):
                title = str(od["title"])
            if od.get("author_name"):
                author = str(od["author_name"])
        except Exception:
            pass
        return {
            "ok": True,
            "query": q,
            "items": [{
                "videoId": direct_id,
                "title": title,
                "channel": author,
                "duration": "YT",
                "views": "",
                "thumb": f"https://i.ytimg.com/vi/{direct_id}/mqdefault.jpg",
            }],
        }
    url = "https://www.youtube.com/results?search_query=" + urllib.parse.quote(q) + "&hl=pt&gl=BR"
    html = _http_get_utf8(url, timeout=11.0, with_yt_cookies=True)
    raw_json = _extract_balanced_json(html, "ytInitialData")
    items = []
    seen = set()
    if raw_json:
        data = json.loads(raw_json)
        stack = [data]
        while stack and len(items) < limit:
            node = stack.pop()
            if isinstance(node, dict):
                vr = node.get("videoRenderer") or node.get("compactVideoRenderer")
                if isinstance(vr, dict):
                    vid = str(vr.get("videoId") or "").strip()
                    if vid and vid not in seen:
                        title = _read_yt_runs(vr.get("title")).strip()
                        if title:
                            seen.add(vid)
                            ch = (
                                _read_yt_runs(vr.get("ownerText"))
                                or _read_yt_runs(vr.get("longBylineText"))
                                or _read_yt_runs(vr.get("shortBylineText"))
                            ).strip()
                            items.append({
                                "videoId": vid,
                                "title": title,
                                "channel": ch,
                                "duration": _read_yt_runs(vr.get("lengthText")).strip() or "AO VIVO",
                                "views": _read_yt_runs(vr.get("shortViewCountText")).strip(),
                                "thumb": f"https://i.ytimg.com/vi/{vid}/mqdefault.jpg",
                            })
                for v in reversed(list(node.values())):
                    if isinstance(v, (dict, list)):
                        stack.append(v)
            elif isinstance(node, list):
                for it in reversed(node):
                    if isinstance(it, (dict, list)):
                        stack.append(it)
    return {
        "ok": len(items) > 0,
        "query": q,
        "items": items,
        "error": "" if items else "Nenhum resultado encontrado. Tente outro termo ou cole o link.",
    }


try:
    from PySide6.QtCore import QObject, QTimer, QUrl, Signal, Slot
    from PySide6.QtGui import QColor, QIcon
    from PySide6.QtWebChannel import QWebChannel
    from PySide6.QtWebEngineCore import QWebEnginePage, QWebEngineProfile, QWebEngineSettings
    from PySide6.QtWebEngineWidgets import QWebEngineView
    from PySide6.QtWidgets import QApplication, QFileDialog, QMainWindow

    from standalone_midi_engine import StandaloneMidiEngine, UI_MAPPINGS_FILE
    from standalone_timbre_catalog import CONFIG_DIR
except Exception:
    _tb = traceback.format_exc()
    print(_tb, file=sys.stderr, flush=True)
    _fatal_pre_qt_error(_tb)
    sys.exit(1)

_LOCAL_UI = os.path.join(BASE_DIR, "ui", "index.html")
UI_HTML_PATH = _LOCAL_UI if os.path.isfile(_LOCAL_UI) else os.path.join(PARENT_DIR, "ui", "index.html")
VERSION_JSON_PATH = os.path.join(BASE_DIR, "version.json") if os.path.isfile(os.path.join(BASE_DIR, "version.json")) else os.path.join(PARENT_DIR, "version.json")
_NEW_ICON = next(
    (p for p in (
        os.path.join(BASE_DIR, "ui", "p61x-keyboard.png"),
        os.path.join(BASE_DIR, "ui_assets", "p61x-keyboard.png"),
    ) if os.path.isfile(p)),
    os.path.join(BASE_DIR, "ui", "standalone-rig.png"),
)
APP_ICON_PATH = _NEW_ICON if os.path.isfile(_NEW_ICON) else os.path.join(BASE_DIR, "ui_assets", "standalone-rig.png")
STUDIO_OPTIMIZER_SCRIPT = "/home/marconi/otimiza_estudio.sh"
_PARENT_BIN_DIR = os.path.join(PARENT_DIR, "bin")
LOCAL_BIN_DIR = _PARENT_BIN_DIR if os.path.isdir(_PARENT_BIN_DIR) else "/home/marconi/Documentos/ControladorNumaPlayer/bin"

def _load_local_version() -> tuple[str, int]:
    here = os.path.dirname(os.path.abspath(__file__))
    for cand in (os.path.join(here, "version.json"), os.path.join(os.path.dirname(here), "version.json")):
        if os.path.isfile(cand):
            try:
                with open(cand, "r", encoding="utf-8") as f:
                    data = json.load(f)
                return str(data.get("versionName", "1.7.1")), int(data.get("versionCode", 23))
            except Exception:
                pass
    return "1.7.1", 23


APP_VERSION_NAME, APP_VERSION_CODE = _load_local_version()
GITHUB_REPO = "vmarconivieira/MIDIControl"
GITHUB_RELEASES_URL = f"https://github.com/{GITHUB_REPO}/releases"
GITHUB_VERSION_JSON_URL = f"https://raw.githubusercontent.com/{GITHUB_REPO}/main/version.json"
_PLATFORM_UA = "macOS" if sys.platform == "darwin" else ("Windows" if sys.platform == "win32" else "Linux")


def run_studio_optimizer(profile: int) -> bool:
    """
    On Windows, activates Windows High Performance or Balanced power scheme.
    On Linux, executes otimiza_estudio.sh if present.
    """
    if sys.platform == "win32":
        try:
            cflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            if int(profile) == 1:
                subprocess.run(
                    ["powercfg", "/setactive", "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c"],
                    capture_output=True,
                    creationflags=cflags,
                )
            else:
                subprocess.run(
                    ["powercfg", "/setactive", "381b4222-f694-41f0-9685-ff5bb260df2e"],
                    capture_output=True,
                    creationflags=cflags,
                )
            return True
        except Exception:
            return True

    if sys.platform == "darwin":
        return True

    if not os.path.isfile(STUDIO_OPTIMIZER_SCRIPT):
        return False

    choice = "1" if int(profile) == 1 else "2"
    env = os.environ.copy()
    if os.path.isdir(LOCAL_BIN_DIR):
        env["PATH"] = f"{LOCAL_BIN_DIR}:{env.get('PATH', '')}"
        env["SUDO_ASKPASS"] = os.path.join(LOCAL_BIN_DIR, "askpass_gui.sh")

    try:
        res = subprocess.run(
            ["/bin/bash", STUDIO_OPTIMIZER_SCRIPT],
            input=f"{choice}\n",
            text=True,
            capture_output=True,
            env=env,
            timeout=30.0,
        )
        return res.returncode == 0
    except Exception as e:
        print(f"[StudioOptimizer] Erro ao executar perfil {choice}: {e}")
        return False


class StandaloneBackend(QObject):
    """QWebChannel bridge exposing P61x Console Synth, 93-Timbre Catalog, SoundPacks, Pads, Drums & MIDI to the UI."""

    bridgeEvent = Signal(str)
    _requestQuit = Signal()

    def __init__(self, midi_engine: StandaloneMidiEngine, main_window: Optional[QMainWindow] = None) -> None:
        super().__init__()
        self.engine = midi_engine
        self.main_window = main_window
        self._event_queue = collections.deque(maxlen=2048)
        self._requestQuit.connect(self._perform_update_quit)
        self.engine.event_callback = self._on_bridge_event

    @Slot()
    def _perform_update_quit(self) -> None:
        def _do_quit() -> None:
            try:
                if self.main_window is not None:
                    self.main_window.close()
            except Exception:
                pass
            try:
                self.engine.shutdown()
            except Exception:
                pass
            app = QApplication.instance()
            if app is not None:
                app.quit()

        QTimer.singleShot(350, _do_quit)

    def _on_bridge_event(self, payload: dict) -> None:
        try:
            self._event_queue.append(json.dumps(payload, ensure_ascii=False))
        except Exception:
            pass

    def flush_pending_events(self) -> None:
        """Must run exclusively on Qt main GUI thread."""
        n = min(128, len(self._event_queue))
        for _ in range(n):
            try:
                msg = self._event_queue.popleft()
            except IndexError:
                break
            try:
                self.bridgeEvent.emit(msg)
            except Exception:
                pass

    def _build_initial_state_dict(self) -> dict:
        ui_maps = {}
        if os.path.isfile(UI_MAPPINGS_FILE):
            try:
                with open(UI_MAPPINGS_FILE, "r", encoding="utf-8") as f:
                    ui_maps = json.load(f)
            except Exception:
                ui_maps = {}

        return {
            "banks": self.engine.get_banks_metadata(),
            "current_bank": self.engine.current_bank_name,
            "current_preset_index": self.engine.current_preset_index,
            "timbre_catalog": self.engine.catalog.get_catalog_for_ui(),
            "favorites": self.engine.catalog.favorites,
            "input_ports": self.engine.list_input_ports(),
            "output_ports": self.engine.list_output_ports(),
            "connected_input": self.engine.connected_input_name,
            "selected_output": self.engine.selected_output_port,
            "numa_status": self.engine.get_engine_status(),
            "audio_config": self.engine.audio.get_audio_config(),
            "pad_state": self.engine.audio.get_pad_state(),
            "drum_pads": self.engine.audio.get_drum_pads_state(),
            "masters_state": self.engine.audio.get_masters_state(),
            "master_state": {
                "volume": self.engine.audio.synth_master_vol,
                "muted": self.engine.audio.synth_master_muted,
                "target": self.engine.audio.master_target,
            },
            "max_zones": self.engine.audio.max_zones,
            "active_zones": int(self.engine.zone_state.get("zone_count", 4)),
            "midi_channels": list(self.engine.zone_state.get("channels", [1] * 8)),
            "velocity_curves": list(self.engine.zone_state.get("velocity_curves", [0] * 8)),
            "octapad_count": int(self.engine.audio.drum_pad_count),
            "patch_remain": bool(self.engine.audio.patch_remain),
            "ui_mappings": ui_maps,
            "active_controller_profile": self.engine.active_controller_profile,
            "controller_profiles": self.engine.list_controller_profiles(),
            "ui_theme": self.engine.ui_theme,
        }

    @Slot(result=str)
    def getInitialState(self) -> str:
        return json.dumps(self._build_initial_state_dict(), ensure_ascii=False)

    @Slot(str, int)
    def selectBankAndPreset(self, bank_name: str, preset_index: int) -> None:
        self.engine.select_bank_and_preset(bank_name, int(preset_index))

    @Slot(result=str)
    def reloadTimbreCatalog(self) -> str:
        items = self.engine.reload_timbre_catalog()
        return json.dumps(items, ensure_ascii=False)

    @Slot(int, str, result=str)
    def setZoneTimbre(self, zone_idx: int, lib_id: str) -> str:
        res = self.engine.set_zone_timbre(int(zone_idx), str(lib_id))
        return json.dumps(res or {}, ensure_ascii=False)

    @Slot(str, result=str)
    def toggleFavoriteTimbre(self, lib_id: str) -> str:
        favs = self.engine.catalog.toggle_favorite(str(lib_id))
        return json.dumps(favs, ensure_ascii=False)

    @Slot(int, int, int, int, int, int, int, int, bool, result=str)
    def setZoneParams(
        self,
        zone_idx: int,
        transpose: int,
        key_low: int,
        key_hi: int,
        pan: int,
        cutoff: int,
        resonance: int,
        tone: int,
        sustain_enable: bool,
    ) -> str:
        res = self.engine.set_zone_params(
            int(zone_idx),
            int(transpose),
            int(key_low),
            int(key_hi),
            int(pan),
            int(cutoff),
            int(resonance),
            int(tone),
            bool(sustain_enable),
        )
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, float, float, float, float, float, result=str)
    def setZoneEq(
        self,
        zone_idx: int,
        low_db: float,
        low_mid_db: float,
        mid_db: float,
        high_mid_db: float,
        high_db: float,
    ) -> str:
        bands = self.engine.set_zone_eq(
            int(zone_idx),
            float(low_db),
            float(low_mid_db),
            float(mid_db),
            float(high_mid_db),
            float(high_db),
        )
        return json.dumps({"zone_idx": int(zone_idx), "eq": bands}, ensure_ascii=False)

    @Slot(int, int)
    def setZoneVolume(self, zone_idx: int, value: int) -> None:
        self.engine.set_zone_volume(int(zone_idx), int(value))

    @Slot(int, bool)
    def setZoneMute(self, zone_idx: int, muted: bool) -> None:
        self.engine.set_zone_mute(int(zone_idx), bool(muted))

    @Slot(int, bool)
    def setZoneSolo(self, zone_idx: int, soloed: bool) -> None:
        self.engine.set_zone_solo(int(zone_idx), bool(soloed))

    @Slot(int, str, int)
    def setZoneFx(self, zone_idx: int, fx_type: str, value: int) -> None:
        self.engine.set_zone_fx(int(zone_idx), str(fx_type), int(value))

    @Slot(int, int)
    def setZoneChorus(self, zone_idx: int, value: int) -> None:
        self.engine.set_zone_chorus(int(zone_idx), int(value))

    @Slot(int, int, int)
    def setZoneEnvelope(self, zone_idx: int, attack: int, release: int) -> None:
        self.engine.set_zone_envelope(int(zone_idx), int(attack), int(release))

    @Slot(int, int, result=str)
    def setZoneChannel(self, zone_idx: int, channel: int) -> str:
        res = self.engine.set_zone_channel(int(zone_idx), int(channel))
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, result=str)
    def setActiveZoneCount(self, count: int) -> str:
        res = self.engine.set_active_zone_count(int(count))
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, result=str)
    def setMaxZonesSetting(self, max_zones: int) -> str:
        res = self.engine.set_max_zones_setting(int(max_zones))
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, int, result=str)
    def setZoneVelocityCurve(self, zone_idx: int, curve: int) -> str:
        res = self.engine.set_zone_velocity_curve(int(zone_idx), int(curve))
        return json.dumps(res, ensure_ascii=False)

    @Slot(bool, result=str)
    def setPatchRemain(self, enabled: bool) -> str:
        res = self.engine.audio.set_patch_remain(bool(enabled))
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, result=str)
    def setLowLatencyMode(self, mode: int) -> str:
        res = self.engine.audio.set_low_latency_mode(int(mode))
        self._on_bridge_event({"event": "numa_status", **self.engine.get_engine_status()})
        if isinstance(res.get("route"), dict):
            self._on_bridge_event({"event": "audio_route_status", **res["route"]})
        return json.dumps(res, ensure_ascii=False)

    @Slot(result=str)
    def exportBackupZip(self) -> str:
        default_name = f"P61x_Backup_{datetime.now():%Y%m%d_%H%M}.zip"
        fpath, _ = QFileDialog.getSaveFileName(
            self.main_window,
            "Exportar Backup Completo (.zip)",
            os.path.join(os.path.expanduser("~"), default_name),
            "Backup P61x (*.zip)",
        )
        if not fpath:
            res = {"ok": False, "action": "export", "cancelled": True, "message": "Exportação cancelada."}
            return json.dumps(res, ensure_ascii=False)
        if not fpath.lower().endswith(".zip"):
            fpath += ".zip"
        try:
            res = self.engine.export_backup_zip(fpath)
        except Exception as e:
            res = {"ok": False, "action": "export", "message": f"Erro ao exportar: {e}"}
        self._on_bridge_event({"event": "backup_result", **res})
        return json.dumps(res, ensure_ascii=False)

    @Slot(result=str)
    def importBackupZip(self) -> str:
        fpath, _ = QFileDialog.getOpenFileName(
            self.main_window,
            "Importar Backup Completo (.zip)",
            os.path.expanduser("~"),
            "Backup P61x (*.zip)",
        )
        if not fpath:
            res = {"ok": False, "action": "import", "cancelled": True, "message": "Importação cancelada."}
            return json.dumps(res, ensure_ascii=False)
        try:
            res = self.engine.import_backup_zip(fpath)
        except Exception as e:
            res = {"ok": False, "action": "import", "message": f"Erro ao importar: {e}"}
        if res.get("ok"):
            state_dict = self._build_initial_state_dict()
            res["state"] = state_dict
            self._on_bridge_event({"event": "backup_restored", "state": state_dict, "imported_count": res.get("count", 0)})
            self._on_bridge_event({"event": "audio_route_status", **self.engine.audio.get_audio_route_status()})
        self._on_bridge_event({"event": "backup_result", "ok": bool(res.get("ok")), "action": "import", "message": res.get("message", "")})
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, result=int)
    def setGlobalTranspose(self, semitones: int) -> int:
        return self.engine.set_global_transpose(int(semitones))

    @Slot(result=int)
    def getGlobalTranspose(self) -> int:
        return self.engine.get_global_transpose()

    @Slot(int, result=int)
    def setBpm(self, bpm: int) -> int:
        return self.engine.set_bpm(float(bpm))

    @Slot(float, float, float, float, float, bool, result=str)
    def setMasterFx(
        self,
        rev_room: float,
        rev_damp: float,
        rev_level: float,
        dly_feedback: float,
        dly_level: float,
        save: bool,
    ) -> str:
        res = self.engine.audio.set_master_fx(
            rev_room=float(rev_room),
            rev_damp=float(rev_damp),
            rev_level=float(rev_level),
            dly_feedback=float(dly_feedback),
            dly_level=float(dly_level),
            save=bool(save),
        )
        return json.dumps(res, ensure_ascii=False)

    @Slot(str, result=str)
    def saveCurrentPreset(self, custom_name: str) -> str:
        saved = self.engine.save_current_preset(custom_name)
        return json.dumps(
            {
                "preset": saved,
                "banks": self.engine.get_banks_metadata(),
                "current_bank": self.engine.current_bank_name,
                "current_preset_index": self.engine.current_preset_index,
            },
            ensure_ascii=False,
        )

    @Slot(str, str, result=str)
    def createNewPreset(self, name: str, bank_name: str) -> str:
        created = self.engine.create_new_preset(name, bank_name or None)
        return json.dumps(
            {
                "preset": created,
                "banks": self.engine.get_banks_metadata(),
                "current_bank": self.engine.current_bank_name,
                "current_preset_index": self.engine.current_preset_index,
            },
            ensure_ascii=False,
        )

    @Slot(int, int)
    def sendNoteOn(self, note: int, velocity: int) -> None:
        self.engine.send_note_on(int(note), int(velocity), channel=1)

    @Slot(int)
    def sendNoteOff(self, note: int) -> None:
        self.engine.send_note_off(int(note), channel=1)

    @Slot(str)
    def sendRawMidi(self, json_bytes: str) -> None:
        try:
            data = json.loads(json_bytes)
            if isinstance(data, list):
                self.engine.send_raw_midi([int(b) for b in data])
        except Exception:
            pass

    @Slot()
    def triggerPanic(self) -> None:
        self.engine.trigger_panic()

    # -------------------------------------------------------------------------
    # Continuous 5-Layer Worship Pad & Dual Master Slots
    # -------------------------------------------------------------------------
    @Slot(bool, result=str)
    def setPadPlaying(self, playing: bool) -> str:
        st = self.engine.audio.set_pad_playing(bool(playing))
        return json.dumps(st, ensure_ascii=False)

    @Slot(result=str)
    def togglePadPlaying(self) -> str:
        st = self.engine.audio.toggle_pad_playing()
        return json.dumps(st, ensure_ascii=False)

    @Slot(int, result=str)
    def setPadKey(self, key_id: int) -> str:
        st = self.engine.audio.set_pad_key(int(key_id))
        return json.dumps(st, ensure_ascii=False)

    @Slot(int, result=str)
    def setPadOctave(self, octave: int) -> str:
        st = self.engine.audio.set_pad_octave(int(octave))
        return json.dumps(st, ensure_ascii=False)

    @Slot(int, int)
    def setPadLayerVolume(self, layer_idx: int, value: int) -> None:
        self.engine.audio.set_pad_layer_volume(int(layer_idx), int(value))

    @Slot(int, bool)
    def setPadLayerMute(self, layer_idx: int, muted: bool) -> None:
        self.engine.audio.set_pad_layer_mute(int(layer_idx), bool(muted))

    @Slot(int)
    def setSynthMasterVolume(self, value: int) -> None:
        self.engine.audio.set_synth_master_volume(int(value))

    @Slot(bool)
    def setSynthMasterMute(self, muted: bool) -> None:
        self.engine.audio.set_synth_master_mute(bool(muted))

    @Slot(int)
    def setPadMasterVolume(self, value: int) -> None:
        self.engine.audio.set_pad_master_volume(int(value))

    @Slot(bool)
    def setPadMasterMute(self, muted: bool) -> None:
        self.engine.audio.set_pad_master_mute(bool(muted))

    @Slot(int, str)
    def setMasterVolume(self, value: int, target: str) -> None:
        self.engine.set_master_volume(int(value), str(target))

    @Slot(bool, str)
    def setMasterMute(self, muted: bool, target: str) -> None:
        self.engine.set_master_mute(bool(muted), str(target))

    # -------------------------------------------------------------------------
    # 4-Slot Stereo Drum Pads & File Import Dialogs
    # -------------------------------------------------------------------------
    @Slot(int, int)
    def triggerDrumPad(self, pad_idx: int, velocity: int) -> None:
        self.engine.audio.trigger_drum_pad(int(pad_idx), int(velocity))

    @Slot(int)
    def stopDrumPad(self, pad_idx: int) -> None:
        self.engine.audio.stop_drum_pad(int(pad_idx))

    @Slot(int, int)
    def setDrumPadVolume(self, pad_idx: int, value: int) -> None:
        self.engine.audio.set_drum_pad_volume(int(pad_idx), int(value))

    @Slot(int, bool)
    def setDrumPadMute(self, pad_idx: int, muted: bool) -> None:
        self.engine.audio.set_drum_pad_mute(int(pad_idx), bool(muted))

    @Slot(int, bool)
    def setDrumPadLoop(self, pad_idx: int, loop: bool) -> None:
        self.engine.audio.set_drum_pad_loop(int(pad_idx), bool(loop))

    @Slot(int, str, result=str)
    def setDrumPadSample(self, pad_idx: int, sample_id: str) -> str:
        st = self.engine.audio.set_drum_pad_sample(int(pad_idx), str(sample_id))
        return json.dumps(st, ensure_ascii=False)

    @Slot(int, result=str)
    def setOctapadCount(self, count: int) -> str:
        st = self.engine.audio.set_drum_pad_count(int(count))
        return json.dumps(st, ensure_ascii=False)

    @Slot(int, int, int, int, result=str)
    def setDrumPadPro(self, pad_idx: int, choke_group: int, trigger_mode: int, pan: int) -> str:
        st = self.engine.audio.set_drum_pad_pro(int(pad_idx), int(choke_group), int(trigger_mode), int(pan))
        return json.dumps(st, ensure_ascii=False)

    @Slot(str, result=str)
    def saveDrumKit(self, kit_name: str) -> str:
        res = self.engine.audio.save_drum_kit(str(kit_name))
        return json.dumps(res, ensure_ascii=False)

    @Slot(str, result=str)
    def loadDrumKit(self, kit_name: str) -> str:
        res = self.engine.audio.load_drum_kit(str(kit_name))
        return json.dumps(res, ensure_ascii=False)

    @Slot(result=str)
    def importOctapadFolderDialog(self) -> str:
        default_dir = os.path.expanduser(os.path.join("~", "Music", "P61x_Biblioteca_Octapad"))
        if not os.path.isdir(default_dir):
            default_dir = os.path.expanduser("~")
        folder = QFileDialog.getExistingDirectory(
            self.main_window,
            "Selecionar Pasta de Samples Octapad (.wav/.flac/.ogg)",
            default_dir,
        )
        if not folder:
            return json.dumps({"imported": False}, ensure_ascii=False)
        res = self.engine.audio.import_octapad_folder(folder)
        return json.dumps(res, ensure_ascii=False)

    @Slot(int, result=str)
    def importDrumPadSampleDialog(self, pad_idx: int) -> str:
        default_dir = os.path.expanduser(os.path.join("~", "Music", "P61x_Biblioteca_Octapad"))
        if not os.path.isdir(default_dir):
            default_dir = os.path.expanduser("~")
        fpath, _ = QFileDialog.getOpenFileName(
            self.main_window,
            f"Importar Sample para Drum Pad {int(pad_idx) + 1}",
            default_dir,
            "Audio Samples (*.wav *.ogg *.flac)",
        )
        if not fpath:
            return json.dumps({"imported": False}, ensure_ascii=False)
        res = self.engine.audio.import_custom_drum_sample(int(pad_idx), fpath)
        return json.dumps(res, ensure_ascii=False)

    @Slot(result=str)
    def importSoundfontDialog(self) -> str:
        fpath, _ = QFileDialog.getOpenFileName(
            self.main_window,
            "Importar SoundFont (.sf2)",
            os.path.expanduser("~"),
            "SoundFont 2 (*.sf2 *.SF2)",
        )
        if not fpath:
            return json.dumps({"imported": False}, ensure_ascii=False)
        res = self.engine.import_custom_soundfont(fpath)
        return json.dumps(res, ensure_ascii=False)

    # -------------------------------------------------------------------------
    # Modular Sound Packs (18 Packs, 98 Timbres)
    # -------------------------------------------------------------------------
    @Slot(result=str)
    def getSoundPacksStatus(self) -> str:
        return json.dumps(self.engine.soundpacks.get_status_dict(), ensure_ascii=False)

    @Slot(str)
    def downloadSoundPack(self, pack_id: str) -> None:
        self.engine.soundpacks.download_pack(str(pack_id))

    @Slot(str, result=str)
    def removeSoundPack(self, pack_id: str) -> str:
        st = self.engine.soundpacks.remove_pack(str(pack_id))
        return json.dumps(st, ensure_ascii=False)

    # -------------------------------------------------------------------------
    # MIDI Learn Mappings & Controller Profiles
    # -------------------------------------------------------------------------
    def _sync_canonical_mappings(self, ui_maps: dict) -> None:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(UI_MAPPINGS_FILE, "w", encoding="utf-8") as f:
            json.dump(ui_maps, f, indent=2, ensure_ascii=False)

        key_translation = {
            "vol_z1": "z0_vol",
            "vol_z2": "z1_vol",
            "vol_z3": "z2_vol",
            "vol_z4": "z3_vol",
            "vol_z5": "z4_vol",
            "vol_z6": "z5_vol",
            "vol_z7": "z6_vol",
            "vol_z8": "z7_vol",
            "mute_z1": "z0_mute",
            "mute_z2": "z1_mute",
            "mute_z3": "z2_mute",
            "mute_z4": "z3_mute",
            "mute_z5": "z4_mute",
            "mute_z6": "z5_mute",
            "mute_z7": "z6_mute",
            "mute_z8": "z7_mute",
            "solo_z1": "z0_solo",
            "solo_z2": "z1_solo",
            "solo_z3": "z2_solo",
            "solo_z4": "z3_solo",
            "solo_z5": "z4_solo",
            "solo_z6": "z5_solo",
            "solo_z7": "z6_solo",
            "solo_z8": "z7_solo",
            "rev_z1": "z0_rev",
            "dly_z1": "z0_dly",
            "rev_z2": "z1_rev",
            "dly_z2": "z1_dly",
            "rev_z3": "z2_rev",
            "dly_z3": "z2_dly",
            "rev_z4": "z3_rev",
            "dly_z4": "z3_dly",
            "rev_z5": "z4_rev",
            "dly_z5": "z4_dly",
            "rev_z6": "z5_rev",
            "dly_z6": "z5_dly",
            "rev_z7": "z6_rev",
            "dly_z7": "z6_dly",
            "rev_z8": "z7_rev",
            "dly_z8": "z7_dly",
            "btn_panic": "master_panic",
            "vol_pad1": "pad0_vol",
            "vol_pad2": "pad1_vol",
            "vol_pad3": "pad2_vol",
            "vol_pad4": "pad3_vol",
            "vol_pad5": "pad4_vol",
            "mute_pad1": "pad0_mute",
            "mute_pad2": "pad1_mute",
            "mute_pad3": "pad2_mute",
            "mute_pad4": "pad3_mute",
            "mute_pad5": "pad4_mute",
            "pad_toggle": "pad_toggle",
            "vol_master": "master_vol",
            "mute_master": "master_mute",
        }
        canonical = {}
        for ui_key, entry in ui_maps.items():
            if not isinstance(entry, dict):
                continue
            target_key = key_translation.get(ui_key, ui_key)
            if ui_key.startswith("patch_"):
                target_key = f"setlist_{ui_key.split('_')[1]}"
            ch_raw = entry.get("channel", "all")
            ch_num = 0 if ch_raw in ("all", 0, "0") else int(ch_raw)
            canonical[target_key] = {
                "type": str(entry.get("type", "cc")).lower(),
                "channel": ch_num,
                "number": int(entry.get("number", 0)),
                "invert": bool(entry.get("invert", False)),
                "label": str(entry.get("label", "")),
            }
        self.engine.save_mappings(canonical, ui_maps=ui_maps)

    @Slot(str)
    def saveUiMappings(self, json_mappings: str) -> None:
        try:
            ui_maps = json.loads(json_mappings)
            if isinstance(ui_maps, dict):
                self._sync_canonical_mappings(ui_maps)
        except Exception:
            pass

    @Slot(str, str, result=str)
    def saveControllerProfile(self, profile_name: str, json_mappings: str) -> str:
        return self.saveControllerProfileWithOctapad(profile_name, json_mappings, -1)

    @Slot(str, str, int, result=str)
    def saveControllerProfileWithOctapad(self, profile_name: str, json_mappings: str, octapad_count: int = -1) -> str:
        try:
            ui_maps = json.loads(json_mappings)
            if not isinstance(ui_maps, dict):
                ui_maps = {}
            self._sync_canonical_mappings(ui_maps)
            oc = int(octapad_count) if int(octapad_count) >= 0 else None
            res = self.engine.save_controller_profile(profile_name, ui_maps, octapad_count=oc)
            return json.dumps(res, ensure_ascii=False)
        except Exception:
            return json.dumps({"active_profile": "", "profiles": []})

    @Slot(str, result=str)
    def loadControllerProfile(self, profile_name: str) -> str:
        res = self.engine.load_controller_profile(profile_name)
        if res.get("ok"):
            self._sync_canonical_mappings(res.get("ui_mappings", {}))
        return json.dumps(res, ensure_ascii=False)

    @Slot(str, result=str)
    def deleteControllerProfile(self, profile_name: str) -> str:
        res = self.engine.delete_controller_profile(profile_name)
        return json.dumps(res, ensure_ascii=False)

    @Slot(result=str)
    def clearAllMappings(self) -> str:
        res = self.engine.clear_all_mappings()
        return json.dumps(res, ensure_ascii=False)

    @Slot(str, result=str)
    def setUiTheme(self, theme_name: str) -> str:
        return self.engine.set_ui_theme(str(theme_name))

    # -------------------------------------------------------------------------
    # MIDI Rescan, BLE MIDI & Audio Route Configuration
    # -------------------------------------------------------------------------
    @Slot(str)
    def selectInputPort(self, port_id: str) -> None:
        self.engine.select_input_port(port_id)

    @Slot(result=str)
    def rescanMidiDevices(self) -> str:
        return json.dumps(self.engine.rescan_midi_devices(), ensure_ascii=False)

    @Slot(bool)
    def startBleMidiScan(self, include_all: bool) -> None:
        ports = [p for p in self.engine.list_input_ports() if p.get("transport") == "ble"]
        if sys.platform == "darwin":
            hint = "No macOS, pareie o dispositivo BLE MIDI no app 'Configuração de Áudio e MIDI' (Janela > Mostrar Estúdio MIDI > Bluetooth) e clique em USB para atualizar."
        else:
            hint = "No Windows, pareie o dispositivo BLE MIDI nas Configurações de Bluetooth do Windows e clique em USB para atualizar."
        msg = f"{len(ports)} dispositivo(s) BLE MIDI pareado(s) no sistema." if ports else hint
        self._on_bridge_event(
            {
                "event": "ble_scan_result",
                "scanning": False,
                "devices": [
                    {"name": p["name"], "address": p["id"], "connected": True, "hasMidiUuid": True} for p in ports
                ],
                "message": msg,
            }
        )

    @Slot()
    def stopBleMidiScan(self) -> None:
        self._on_bridge_event({"event": "ble_scan_result", "scanning": False, "devices": []})

    @Slot(str)
    def connectBleMidiDevice(self, address: str) -> None:
        self.engine.select_input_port(address)

    @Slot(str)
    def disconnectBleMidiDevice(self, address: str) -> None:
        self.engine.select_input_port("virtual-p61x")

    @Slot(result=str)
    def getAudioRouteStatus(self) -> str:
        return json.dumps(self.engine.audio.get_audio_route_status(), ensure_ascii=False)

    @Slot(str, int, result=str)
    def selectAudioConfig(self, output_device: str, block_size: int) -> str:
        cfg = self.engine.audio.set_audio_config(str(output_device), int(block_size))
        self._on_bridge_event({"event": "numa_status", **self.engine.get_engine_status()})
        self._on_bridge_event({"event": "audio_route_status", **self.engine.audio.get_audio_route_status()})
        return json.dumps(cfg, ensure_ascii=False)

    @Slot(result=str)
    def restartAudioEngine(self) -> str:
        st = self.engine.restart_audio_engine()
        self._on_bridge_event({"event": "audio_route_status", **self.engine.audio.get_audio_route_status()})
        return json.dumps(st, ensure_ascii=False)

    @Slot()
    def toggleFullscreen(self) -> None:
        if self.main_window is not None:
            if self.main_window.isFullScreen():
                self.main_window.showNormal()
            else:
                self.main_window.showFullScreen()

    # -------------------------------------------------------------------------
    # App Version & GitHub Auto-Update Checker
    # -------------------------------------------------------------------------
    @Slot(result=str)
    def getAppVersion(self) -> str:
        return json.dumps(
            {
                "versionName": APP_VERSION_NAME,
                "versionCode": APP_VERSION_CODE,
                "repo": GITHUB_REPO,
                "releasesUrl": GITHUB_RELEASES_URL,
            },
            ensure_ascii=False,
        )

    @Slot()
    def checkGithubUpdate(self) -> None:
        def _worker() -> None:
            try:
                req = urllib.request.Request(
                    GITHUB_VERSION_JSON_URL + f"?t={int(__import__('time').time())}",
                    headers={"User-Agent": f"P61xConsole-{_PLATFORM_UA}/{APP_VERSION_NAME}"},
                )
                with urllib.request.urlopen(req, timeout=12) as resp:
                    remote = json.loads(resp.read().decode("utf-8"))
                r_code = int(remote.get("versionCode", APP_VERSION_CODE))
                r_name = str(remote.get("versionName", APP_VERSION_NAME))
                notes = remote.get("notes", [])
                notes_str = "\n".join(f"• {n}" for n in notes) if isinstance(notes, list) else str(notes)
                rel_url = str(remote.get("releaseUrl", GITHUB_RELEASES_URL))
                if sys.platform == "win32":
                    dl_url = str(remote.get("windowsSetupUrl") or rel_url)
                    dl_size = int(remote.get("windowsSetupSizeBytes", 0) or 0)
                elif sys.platform == "darwin":
                    dl_url = str(remote.get("macDmgUrl") or remote.get("macZipUrl") or rel_url)
                    dl_size = int(remote.get("macDmgSizeBytes") or remote.get("macZipSizeBytes") or 0)
                else:
                    dl_url = str(remote.get("apkUrl") or rel_url)
                    dl_size = int(remote.get("apkSizeBytes", 0) or 0)
                if dl_size <= 0 and dl_url.lower().endswith((".exe", ".zip", ".apk", ".dmg")):
                    try:
                        hreq = urllib.request.Request(
                            dl_url,
                            method="HEAD",
                            headers={"User-Agent": f"P61xConsole-Windows/{APP_VERSION_NAME}"},
                        )
                        with urllib.request.urlopen(hreq, timeout=6) as hresp:
                            dl_size = int(hresp.headers.get("Content-Length") or 0)
                            asset_ready = True
                    except Exception:
                        asset_ready = False
                else:
                    asset_ready = False
                    if dl_url.lower().endswith((".exe", ".zip", ".apk", ".dmg")):
                        try:
                            hreq = urllib.request.Request(
                                dl_url,
                                method="HEAD",
                                headers={"User-Agent": f"P61xConsole-Windows/{APP_VERSION_NAME}"},
                            )
                            with urllib.request.urlopen(hreq, timeout=6) as hresp:
                                if int(getattr(hresp, "status", 200)) < 400:
                                    asset_ready = True
                        except Exception:
                            asset_ready = False
                is_newer = r_code > APP_VERSION_CODE
                if is_newer and not asset_ready and dl_url.lower().endswith((".exe", ".zip", ".apk", ".dmg")):
                    notes_str = (
                        notes_str + ("\n" if notes_str else "") +
                        "• ⏳ Instalador oficial em compilação no GitHub Actions — tente novamente em ~2 min."
                    )
                self._on_bridge_event(
                    {
                        "event": "update_status",
                        "ok": True,
                        "installedVersionName": APP_VERSION_NAME,
                        "installedVersionCode": APP_VERSION_CODE,
                        "remoteVersionName": r_name,
                        "remoteVersionCode": r_code,
                        "remoteTag": str(remote.get("tag", f"v{r_name}")),
                        "hasUpdate": is_newer,
                        "hasApkAsset": asset_ready,
                        "assetPending": bool(is_newer and not asset_ready),
                        "apkUrl": dl_url if asset_ready else rel_url,
                        "apkSizeBytes": dl_size,
                        "releaseUrl": rel_url,
                        "repo": GITHUB_REPO,
                        "notes": notes_str,
                    }
                )
            except Exception as e:
                self._on_bridge_event(
                    {
                        "event": "update_status",
                        "ok": False,
                        "installedVersionName": APP_VERSION_NAME,
                        "installedVersionCode": APP_VERSION_CODE,
                        "releaseUrl": GITHUB_RELEASES_URL,
                        "repo": GITHUB_REPO,
                        "error": f"Erro ao consultar GitHub: {e}",
                    }
                )

        threading.Thread(target=_worker, daemon=True).start()

    @Slot(str)
    def downloadAndInstallUpdate(self, url: str) -> None:
        clean_url = (url or "").strip() or GITHUB_RELEASES_URL
        if sys.platform != "win32" or not clean_url.lower().endswith(".exe"):
            self.openExternalUrl(clean_url)
            return

        def _dl_worker() -> None:
            import tempfile

            dest = os.path.join(tempfile.gettempdir(), "P61x_Console_Setup_update.exe")
            try:
                self._on_bridge_event(
                    {
                        "event": "update_progress",
                        "status": "downloading",
                        "pct": 0,
                        "message": "Conectando ao GitHub...",
                    }
                )
                req = urllib.request.Request(
                    clean_url,
                    headers={"User-Agent": f"P61xConsole-Windows/{APP_VERSION_NAME}"},
                )
                with urllib.request.urlopen(req, timeout=60) as resp:
                    total = int(resp.headers.get("Content-Length") or 0)
                    done = 0
                    last_pct = -1
                    with open(dest, "wb") as out_f:
                        while True:
                            chunk = resp.read(131072)
                            if not chunk:
                                break
                            out_f.write(chunk)
                            done += len(chunk)
                            pct = int((done * 100) / total) if total > 0 else 50
                            pct = min(99, max(1, pct))
                            if pct != last_pct:
                                last_pct = pct
                                mb_done = done / 1048576.0
                                mb_tot = f" / {total / 1048576.0:.1f} MB" if total > 0 else ""
                                self._on_bridge_event(
                                    {
                                        "event": "update_progress",
                                        "status": "downloading",
                                        "pct": pct,
                                        "message": f"Baixando instalador ({mb_done:.1f} MB{mb_tot})...",
                                    }
                                )
                with open(dest, "rb") as chk_f:
                    if chk_f.read(2) != b"MZ":
                        raise RuntimeError("Arquivo baixado não é um instalador Windows válido (.exe).")
                self._on_bridge_event(
                    {
                        "event": "update_progress",
                        "status": "installed",
                        "pct": 100,
                        "message": "Iniciando instalador P61x Console...",
                    }
                )
                popen_kwargs: dict = {"close_fds": True, "cwd": os.path.dirname(dest)}
                if sys.platform == "win32":
                    popen_kwargs["creationflags"] = (
                        getattr(subprocess, "DETACHED_PROCESS", 0x00000008)
                        | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x00000200)
                        | getattr(subprocess, "CREATE_BREAKAWAY_FROM_JOB", 0x01000000)
                    )
                try:
                    subprocess.Popen([dest], **popen_kwargs)
                except OSError:
                    if sys.platform == "win32":
                        popen_kwargs["creationflags"] = (
                            getattr(subprocess, "DETACHED_PROCESS", 0x00000008)
                            | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x00000200)
                        )
                    subprocess.Popen([dest], **popen_kwargs)
                self._requestQuit.emit()
            except Exception as e:
                self._on_bridge_event(
                    {
                        "event": "update_progress",
                        "status": "error",
                        "pct": 0,
                        "message": f"Falha ao baixar atualização: {e}",
                    }
                )
                self.openExternalUrl(GITHUB_RELEASES_URL)

        threading.Thread(target=_dl_worker, daemon=True).start()

    @Slot(str)
    def openExternalUrl(self, url: str) -> None:
        if url:
            try:
                webbrowser.open(str(url))
            except Exception:
                pass

    @Slot(int)
    def runStudioOptimizer(self, profile: int) -> None:
        p = 1 if int(profile) == 1 else 2

        def _worker() -> None:
            ok = run_studio_optimizer(p)
            self._on_bridge_event(
                {
                    "event": "optimizer_status",
                    "profile": p,
                    "success": ok,
                }
            )

        threading.Thread(target=_worker, daemon=True).start()

    @Slot(bool, result=str)
    def setStudyModeEnabled(self, enabled: bool) -> str:
        try:
            en = bool(enabled)
            if not en and self.main_window is not None:
                self.main_window.stop_study_player()
            return json.dumps({"ok": True, "enabled": en, "engine": "native_webview"}, ensure_ascii=False)
        except Exception as e:
            return json.dumps({"ok": False, "enabled": False, "error": str(e)}, ensure_ascii=False)

    @Slot(str)
    def searchStudyYoutube(self, query: str) -> None:
        q = str(query or "")

        def _worker() -> None:
            try:
                res = _search_youtube_videos(q)
            except Exception as e:
                res = {"ok": False, "query": q, "items": [], "error": f"Erro na busca do YouTube: {e}"}
            self._on_bridge_event({"event": "study_search_result", **res})

        threading.Thread(target=_worker, daemon=True).start()

    @Slot(str)
    def suggestStudyYoutube(self, query: str) -> None:
        q = str(query or "")

        def _worker() -> None:
            try:
                res = _suggest_youtube_queries(q)
                self._on_bridge_event({"event": "study_suggest_result", **res})
            except Exception:
                pass

        threading.Thread(target=_worker, daemon=True).start()

    @Slot(str)
    def studyLoadVideo(self, video_id: str) -> None:
        if self.main_window is not None:
            self.main_window.study_load_video(str(video_id or ""))

    @Slot(str, float)
    def studyControl(self, cmd: str, val: float) -> None:
        if self.main_window is not None:
            self.main_window.study_control(str(cmd or ""), float(val))

    @Slot(bool, float, float, float, float)
    def studySetVideoLayout(self, visible: bool, x: float, y: float, w: float, h: float) -> None:
        if self.main_window is not None:
            self.main_window.study_set_video_layout(bool(visible), float(x), float(y), float(w), float(h))


class _StudyWebPage(QWebEnginePage):
    """Isolated YouTube watch page blocking external popups and noisy logs."""

    def createWindow(self, _type):
        return None

    def javaScriptConsoleMessage(self, level, message, lineNumber, sourceID) -> None:
        pass


class StandaloneRigWindow(QMainWindow):
    """Main desktop P61x Console window."""

    def __init__(self, midi_engine: StandaloneMidiEngine, auto_optimize: bool = True) -> None:
        super().__init__()
        self.engine = midi_engine
        self.auto_optimize = auto_optimize
        self._optimizer_restored = False
        self._last_vu_nonzero = False
        self._study_profile: Optional[QWebEngineProfile] = None
        self._study_page: Optional[_StudyWebPage] = None
        self._study_wv: Optional[QWebEngineView] = None
        self._study_video_id: str = ""
        self._study_target_vol: float = 0.70
        self._study_muted: bool = False
        self._study_want_play: bool = True
        self._study_loop: bool = False
        self._study_vid_visible: bool = False
        self._study_vid_rect = (0.0, 0.0, 0.0, 0.0)

        self.setWindowTitle(f"P61x Console v{APP_VERSION_NAME} - By: Vinícius")
        if os.path.isfile(APP_ICON_PATH):
            self.setWindowIcon(QIcon(APP_ICON_PATH))
        self.resize(1460, 880)
        self.setMinimumSize(1024, 680)
        self.setStyleSheet("background-color: #0b0d12;")

        self.webview = QWebEngineView(self)
        self.webview.page().setBackgroundColor(QColor("#0b0d12"))
        settings = self.webview.settings()
        settings.setAttribute(QWebEngineSettings.WebAttribute.LocalContentCanAccessRemoteUrls, True)
        settings.setAttribute(QWebEngineSettings.WebAttribute.LocalContentCanAccessFileUrls, True)
        settings.setAttribute(QWebEngineSettings.WebAttribute.PlaybackRequiresUserGesture, False)

        self.channel = QWebChannel(self.webview.page())
        self.backend = StandaloneBackend(self.engine, self)
        self.channel.registerObject("numaBackend", self.backend)
        self.webview.page().setWebChannel(self.channel)

        self.webview.setUrl(QUrl.fromLocalFile(UI_HTML_PATH))
        self.setCentralWidget(self.webview)

        self.event_flush_timer = QTimer(self)
        self.event_flush_timer.timeout.connect(self.backend.flush_pending_events)
        self.event_flush_timer.start(16)

        self.vu_timer = QTimer(self)
        self.vu_timer.timeout.connect(self._broadcast_vu_telemetry)
        self.vu_timer.start(50)

        self.status_timer = QTimer(self)
        self.status_timer.timeout.connect(self._broadcast_status)
        self.status_timer.start(1800)

        self._hw_rescan_timer = QTimer(self)
        self._hw_rescan_timer.setSingleShot(True)
        self._hw_rescan_timer.timeout.connect(self._trigger_hw_rescan_async)

        self._hw_settle_timer = QTimer(self)
        self._hw_settle_timer.setSingleShot(True)
        self._hw_settle_timer.timeout.connect(self._trigger_hw_rescan_async)

        self._study_poll_timer = QTimer(self)
        self._study_poll_timer.timeout.connect(self._poll_study_player)

        if self.auto_optimize:
            QTimer.singleShot(450, lambda: self.backend.runStudioOptimizer(1))

    def _ensure_study_webview(self) -> None:
        if self._study_wv is not None:
            return
        if self._study_profile is None:
            prof = QWebEngineProfile(self)
            prof.setHttpUserAgent(_STUDY_MOBILE_UA)
            self._study_profile = prof
        wv = QWebEngineView(self)
        pg = _StudyWebPage(self._study_profile, wv)
        wv.setPage(pg)
        wv.settings().setAttribute(QWebEngineSettings.WebAttribute.PlaybackRequiresUserGesture, False)
        wv.loadFinished.connect(lambda _ok: self._poll_study_player())
        self._study_wv = wv
        self._study_page = pg
        self._apply_study_video_geometry()
        wv.show()

    def _apply_study_video_geometry(self) -> None:
        wv = self._study_wv
        if wv is None:
            return
        x, y, w, h = self._study_vid_rect
        if self._study_vid_visible and w > 0.02 and h > 0.02:
            mw = max(1, self.webview.width())
            mh = max(1, self.webview.height())
            px = max(0, int(round(x * mw)))
            py = max(0, int(round(y * mh)))
            pw = max(140, int(round(w * mw)))
            ph = max(90, int(round(h * mh)))
            wv.setGeometry(px, py, pw, ph)
            wv.raise_()
        else:
            wv.setGeometry(4, 4, 2, 2)
            wv.lower()

    def study_load_video(self, video_id: str) -> None:
        vid = str(video_id or "").strip()
        if not vid:
            return
        self._study_video_id = vid
        self._study_want_play = True
        self._ensure_study_webview()
        self.backend._on_bridge_event({
            "event": "study_player_state",
            "videoId": vid,
            "state": "loading",
            "current": 0.0,
            "duration": 0.0,
        })
        if self._study_wv is not None:
            self._study_wv.setUrl(QUrl("https://m.youtube.com/watch?v=" + urllib.parse.quote(vid)))
        self._study_poll_timer.start(650)

    def study_control(self, cmd: str, val: float) -> None:
        if cmd == "stop":
            self.stop_study_player()
            self.backend._on_bridge_event({
                "event": "study_player_state",
                "videoId": "",
                "state": "stopped",
                "current": 0.0,
                "duration": 0.0,
            })
            return
        if cmd == "setVolume":
            self._study_target_vol = max(0.0, min(1.0, float(val) / 100.0))
        elif cmd == "setMuted":
            self._study_muted = float(val) > 0.5
        elif cmd == "play":
            self._study_want_play = True
        elif cmd == "pause":
            self._study_want_play = False
        elif cmd == "setLoop":
            self._study_loop = float(val) > 0.5

        pg = self._study_page
        if pg is None:
            return
        if cmd == "play":
            pg.runJavaScript("(() => { const v=document.querySelector('video'); if(v) v.play().catch(()=>{}); })()")
        elif cmd == "pause":
            pg.runJavaScript("(() => { const v=document.querySelector('video'); if(v) v.pause(); })()")
        elif cmd in ("setVolume", "setMuted"):
            m_js = "true" if self._study_muted else "false"
            pg.runJavaScript(
                f"(() => {{ const v=document.querySelector('video'); if(v){{ const m={m_js}; "
                f"if(!m && v.muted){{ const ub=document.querySelector('button.ytp-unmute'); if(ub) ub.click(); }} "
                f"v.muted=m; v.volume=m?0:{self._study_target_vol:.3f}; }} }})()"
            )
        elif cmd == "seekBy":
            pg.runJavaScript(
                f"(() => {{ const v=document.querySelector('video'); if(v && !isNaN(v.duration)){{ "
                f"v.currentTime=Math.max(0, Math.min(v.duration-0.5, v.currentTime+({float(val):.2f}))); }} }})()"
            )
        elif cmd == "seekTo":
            pg.runJavaScript(
                f"(() => {{ const v=document.querySelector('video'); if(v && !isNaN(v.duration)){{ "
                f"v.currentTime=Math.max(0, Math.min(v.duration-0.5, {float(val):.2f})); }} }})()"
            )

    def study_set_video_layout(self, visible: bool, x: float, y: float, w: float, h: float) -> None:
        self._study_vid_visible = bool(visible)
        self._study_vid_rect = (float(x), float(y), float(w), float(h))
        self._apply_study_video_geometry()

    def _on_study_poll_js(self, raw) -> None:
        if not raw or not self._study_video_id:
            return
        try:
            d = json.loads(raw) if isinstance(raw, str) else raw
            if not isinstance(d, dict) or not d.get("hasVideo"):
                return
            ended = bool(d.get("ended"))
            paused = bool(d.get("paused"))
            if ended and not self._study_loop:
                self._study_want_play = False
            st = "ended" if (ended and not self._study_loop) else ("paused" if paused else "playing")
            self.backend._on_bridge_event({
                "event": "study_player_state",
                "videoId": self._study_video_id,
                "state": st,
                "current": float(d.get("cur") or 0.0),
                "duration": float(d.get("dur") or 0.0),
            })
        except Exception:
            pass

    def _poll_study_player(self) -> None:
        pg = self._study_page
        if pg is None or not self._study_video_id:
            return
        want_p = "true" if self._study_want_play else "false"
        m_js = "true" if self._study_muted else "false"
        lp_js = "true" if self._study_loop else "false"
        js = (
            "(() => {"
            "if(!document.getElementById('p61xCleanCss')){"
            "const st=document.createElement('style');st.id='p61xCleanCss';"
            "st.textContent='ytm-mobile-topbar-renderer,.watch-below-the-player,ytm-single-column-watch-next-results-renderer,#header-bar,ytm-engagement-panel-section-list-renderer{display:none!important}body,ytm-watch{overflow:hidden!important;background:#000!important}.player-container,#player-container-id,.html5-video-player,video.html5-main-video{position:fixed!important;inset:0!important;width:100vw!important;height:100vh!important;max-height:100vh!important;left:0!important;top:0!important;z-index:9999!important}button.ytp-unmute{display:none!important}';"
            "(document.head||document.documentElement).appendChild(st);}"
            "const v=document.querySelector('video');if(!v)return JSON.stringify({hasVideo:false});"
            f"const wantP={want_p};const m={m_js};const vol={self._study_target_vol:.3f};const lp={lp_js};"
            "if(wantP&&v.paused&&!v.ended&&v.readyState>=2){v.play().catch(()=>{});}"
            "if(!m&&v.muted){const ub=document.querySelector('button.ytp-unmute');if(ub)ub.click();v.muted=false;}"
            "v.muted=m;v.volume=m?0:vol;"
            "if(v.ended&&lp){v.currentTime=0;v.play().catch(()=>{});}"
            "return JSON.stringify({hasVideo:true,paused:v.paused,ended:v.ended,cur:Number(v.currentTime||0),dur:Number(v.duration||0)});"
            "})()"
        )
        try:
            pg.runJavaScript(js, self._on_study_poll_js)
        except Exception:
            pass

    def stop_study_player(self) -> None:
        self._study_poll_timer.stop()
        self._study_video_id = ""
        self._study_want_play = False
        wv = self._study_wv
        self._study_wv = None
        self._study_page = None
        if wv is not None:
            try:
                wv.setUrl(QUrl("about:blank"))
                wv.hide()
                wv.deleteLater()
            except Exception:
                pass

    def resizeEvent(self, event) -> None:
        super().resizeEvent(event)
        self._apply_study_video_geometry()

    def _trigger_hw_rescan_async(self) -> None:
        threading.Thread(target=self.engine.force_hardware_rescan, daemon=True).start()

    def nativeEvent(self, eventType, message):
        if sys.platform == "win32":
            try:
                if eventType in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
                    class _WIN32_MSG(ctypes.Structure):
                        _fields_ = [
                            ("hwnd", ctypes.c_void_p),
                            ("message", ctypes.c_uint),
                            ("wParam", ctypes.c_size_t),
                            ("lParam", ctypes.c_ssize_t),
                            ("time", ctypes.c_uint32),
                            ("pt_x", ctypes.c_long),
                            ("pt_y", ctypes.c_long),
                        ]
                    ptr = int(message)
                    msg = ctypes.cast(ptr, ctypes.POINTER(_WIN32_MSG)).contents
                    if msg.message == 0x0219:  # WM_DEVICECHANGE
                        self._hw_rescan_timer.start(360)
                        self._hw_settle_timer.start(1250)
            except Exception:
                pass
        return super().nativeEvent(eventType, message)

    def _broadcast_vu_telemetry(self) -> None:
        tel = self.engine.audio.get_telemetry()
        has_signal = (
            tel["master_vu"] > 0.008
            or any(v > 0.008 for v in tel["zone_vu"])
            or any(v > 0.008 for v in tel["pad_vu"])
            or any(v > 0.008 for v in tel.get("drum_vu", []))
            or tel["active_voices"] > 0
        )
        if has_signal or self._last_vu_nonzero:
            self._last_vu_nonzero = has_signal
            self.backend._on_bridge_event({"event": "vu_telemetry", **tel})

    def _broadcast_status(self) -> None:
        status = self.engine.get_engine_status()
        status["drum_pad_count"] = int(self.engine.audio.drum_pad_count)
        self.backend._on_bridge_event({"event": "numa_status", **status})

    def restore_everyday_mode(self) -> None:
        if self.auto_optimize and not self._optimizer_restored:
            self._optimizer_restored = True
            run_studio_optimizer(2)

    def closeEvent(self, event) -> None:
        self.stop_study_player()
        self.engine.shutdown()
        self.restore_everyday_mode()
        super().closeEvent(event)


def run_cli_check() -> int:
    """Runs a quick non-GUI diagnostic check of the Standalone Synth, Timbre Catalog, 4-Layer Pad & 4 Drum Pads."""
    import time

    engine = StandaloneMidiEngine()
    engine.send_note_on(60, 100)
    engine.send_note_on(64, 100)
    engine.send_note_on(67, 100)
    time.sleep(0.25)
    status = engine.get_engine_status()
    tel = engine.audio.get_telemetry()
    sp = engine.soundpacks.get_status_dict()
    engine.send_note_off(60)
    engine.send_note_off(64)
    engine.send_note_off(67)

    print(f"=== P61x Console v{APP_VERSION_NAME} (Build {APP_VERSION_CODE}) :: Diagnostic Check ===")
    print(f"Audio Stream Ativo : {status['running']}")
    print(f"Latência DSP       : {status['pipewire_latency']}")
    print(f"Timbres Catalogados: {status['total_timbres']} (Pacotes: {len(sp['packs'])})")
    print(f"Preset Inicial     : {engine.get_current_preset()['name']} -> Zona 4: {engine.get_current_preset()['libs'][3]}")
    print(f"SoundFonts Ativas  : {status['loaded_soundfonts']}")
    print(f"Vozes Ativas Teste : {tel['active_voices']} (Master VU: {tel['master_vu']})")
    print(f"Pad 5 Camadas Ready: {engine.audio.pad_ready}")
    print(f"Drum Pads Catalog  : {len(engine.audio.drum_catalog)} samples")
    print(f"Entrada MIDI       : {status['input_port']}")
    print(f"Bancos Carregados  : {list(engine.get_banks_metadata().keys())}")
    engine.shutdown()
    return 0


def _get_windows_pid_file() -> str:
    log_dir = os.path.dirname(os.environ.get("P61X_RUNTIME_LOG") or os.path.join(BASE_DIR, "logs", "p61x_runtime.log"))
    os.makedirs(log_dir, exist_ok=True)
    return os.path.join(log_dir, "p61x_instance.pid")


def _cleanup_previous_instances() -> None:
    if sys.platform == "win32":
        import time
        import ctypes

        pid_file = _get_windows_pid_file()
        my_pid = os.getpid()
        if os.path.isfile(pid_file):
            try:
                old_pid = int(open(pid_file, "r", encoding="utf-8").read().strip() or "0")
            except Exception:
                old_pid = 0
            if old_pid > 0 and old_pid != my_pid:
                try:
                    PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
                    PROCESS_TERMINATE = 0x0001
                    SYNCHRONIZE = 0x00100000
                    h = ctypes.windll.kernel32.OpenProcess(
                        PROCESS_QUERY_LIMITED_INFORMATION | PROCESS_TERMINATE | SYNCHRONIZE,
                        False,
                        old_pid,
                    )
                    if h:
                        try:
                            buf = ctypes.create_unicode_buffer(1024)
                            sz = ctypes.c_uint32(1024)
                            ok = ctypes.windll.kernel32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(sz))
                            img_path = buf.value.lower() if ok else ""
                            if "p61x" in img_path and "setup" not in os.path.basename(img_path):
                                ctypes.windll.kernel32.TerminateProcess(h, 0)
                                ctypes.windll.kernel32.WaitForSingleObject(h, 1500)
                                time.sleep(0.15)
                        finally:
                            ctypes.windll.kernel32.CloseHandle(h)
                except Exception:
                    pass
        try:
            with open(pid_file, "w", encoding="utf-8") as f:
                f.write(str(my_pid))
        except Exception:
            pass
        return


def _setup_windows_runtime_stdio() -> str:
    return _early_windows_log_setup()


def _show_fatal_startup_error(msg: str) -> None:
    try:
        log_dir = os.path.dirname(os.environ.get("P61X_RUNTIME_LOG") or os.path.join(BASE_DIR, "logs", "p61x_runtime.log"))
        os.makedirs(log_dir, exist_ok=True)
        err_path = os.path.join(log_dir, "p61x_startup_error.log")
        with open(err_path, "w", encoding="utf-8") as f:
            f.write(msg)
    except Exception:
        err_path = "logs/p61x_startup_error.log"
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.user32.MessageBoxW(
                None,
                f"Falha ao iniciar o P61x Console v{APP_VERSION_NAME}:\n\n{msg[:900]}\n\nDetalhes em: {err_path}",
                f"P61x Console v{APP_VERSION_NAME} — Erro",
                0x10,
            )
        except Exception:
            pass


def main() -> int:
    _setup_windows_runtime_stdio()
    parser = argparse.ArgumentParser(description=f"P61x Console v{APP_VERSION_NAME} (Standalone 4-Zone Synth + 4-Layer Pad + Drum Pads)")
    parser.add_argument("--check", action="store_true", help="Executa diagnóstico de áudio + timbres + MIDI e sai")
    parser.add_argument("--no-optimize", action="store_true", help="Não altera plano de energia automaticamente")
    args, qt_args = parser.parse_known_args()

    print(f"[Boot 1/5] P61x Console v{APP_VERSION_NAME} iniciando (pid={os.getpid()})...", flush=True)
    if args.check:
        return run_cli_check()

    _cleanup_previous_instances()

    os.environ.setdefault("QTWEBENGINE_DISABLE_SANDBOX", "1")
    if sys.platform == "win32":
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(f"P61xAudio.P61xConsole.{APP_VERSION_NAME}")
        except Exception:
            pass

    try:
        print("[Boot 2/5] Criando QApplication...", flush=True)
        app = QApplication([sys.argv[0]] + qt_args)
        app.setApplicationName(f"P61x Console v{APP_VERSION_NAME}")
        app.setDesktopFileName("p61x-keyboard")
        app.setOrganizationName("ViniciusAudio")
        if os.path.isfile(APP_ICON_PATH):
            app.setWindowIcon(QIcon(APP_ICON_PATH))

        print("[Boot 3/5] Inicializando StandaloneMidiEngine + Audio DSP...", flush=True)
        midi_engine = StandaloneMidiEngine()
        print("[Boot 4/5] Criando janela principal QtWebEngine...", flush=True)
        window = StandaloneRigWindow(midi_engine, auto_optimize=not args.no_optimize)
        window.show()
        window.raise_()
        window.activateWindow()
        print("[Boot 5/5] Janela exibida; iniciando event loop.", flush=True)
        if sys.platform == "win32":
            midi_engine.audio.install_crash_handler(rearm_only=True)

        signal.signal(signal.SIGINT, lambda *_: app.quit())
        signal.signal(signal.SIGTERM, lambda *_: app.quit())
        rc = app.exec()
        if sys.platform == "win32":
            try:
                pf = _get_windows_pid_file()
                if os.path.isfile(pf) and open(pf, encoding="utf-8").read().strip() == str(os.getpid()):
                    os.remove(pf)
            except Exception:
                pass
        return rc
    except Exception:
        import traceback
        tb = traceback.format_exc()
        print(tb, file=sys.stderr, flush=True)
        _show_fatal_startup_error(tb)
        return 1


if __name__ == "__main__":
    sys.exit(main())
