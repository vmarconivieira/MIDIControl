#!/usr/bin/env python3
"""
P61x Console (Windows & Linux Standalone) - Real-Time MIDI Router & 4-Zone Synth Controller
(standalone_midi_engine.py — v1.3.4)
"""

from __future__ import annotations

import copy
import ctypes
import json
import os
import re
import shutil
import sys
import threading
import time
import zipfile
from typing import Any, Callable, Dict, List, Optional, Tuple

try:
    import rtmidi
    HAS_RTMIDI = True
except ImportError:
    rtmidi = None
    HAS_RTMIDI = False


class _NullMidiIn:
    def __init__(self, name: str = "") -> None:
        self._open = False

    def get_ports(self) -> List[str]:
        return []

    def open_port(self, idx: int) -> None:
        raise RuntimeError("MIDI backend indisponível")

    def open_virtual_port(self, name: str) -> None:
        pass

    def close_port(self) -> None:
        self._open = False

    def is_port_open(self) -> bool:
        return self._open

    def ignore_types(self, sysex: bool = False, timing: bool = True, active_sense: bool = True) -> None:
        pass

    def set_callback(self, cb, data=None) -> None:
        pass


class _NullMidiOut:
    def __init__(self, name: str = "") -> None:
        self._open = False

    def get_ports(self) -> List[str]:
        return []

    def open_port(self, idx: int) -> None:
        pass

    def open_virtual_port(self, name: str) -> None:
        pass

    def close_port(self) -> None:
        self._open = False

    def is_port_open(self) -> bool:
        return False

    def send_message(self, msg: List[int]) -> None:
        pass


_WINMM_C_LIB = None


class _CWinMMMidiIn:
    """Thread-safe polled WinMM MIDI Input backed by stagerig_dsp.dll's C ring buffer."""

    def __init__(self, lib, name: str = "") -> None:
        self._lib = lib
        self._open = False
        self._stop_poll = False
        self._callback = None
        self._cb_data = None
        self._poll_thread: Optional[threading.Thread] = None
        self._ignore_timing = True
        self._ignore_active_sense = True

    def get_ports(self) -> List[str]:
        ports: List[str] = []
        try:
            count = int(self._lib.stagerig_winmm_in_count())
            buf = ctypes.create_string_buffer(256)
            for idx in range(max(0, count)):
                rc = int(self._lib.stagerig_winmm_in_name_utf8(idx, buf, 256))
                if rc >= 0:
                    nm = buf.value.decode("utf-8", errors="replace").strip()
                else:
                    nm = ""
                ports.append(nm or f"MIDI In {idx}")
        except Exception:
            pass
        return ports

    def open_port(self, idx: int) -> None:
        self.open_ports([int(idx)])

    def open_ports(self, indices: List[int]) -> List[int]:
        self.close_port()
        opened: List[int] = []
        has_add = hasattr(self._lib, "stagerig_winmm_in_add")
        for idx in indices:
            if has_add:
                rc = int(self._lib.stagerig_winmm_in_add(int(idx)))
                if rc == 0:
                    opened.append(int(idx))
            elif not opened:
                rc = int(self._lib.stagerig_winmm_in_open(int(idx)))
                if rc == 0:
                    opened.append(int(idx))
                    break
        if not opened:
            raise RuntimeError(f"WinMM C midiInOpen({indices}) falhou")
        self._open = True
        self._stop_poll = False
        self._poll_thread = threading.Thread(
            target=self._poll_loop,
            name="P61x-WinMM-Poll",
            daemon=True,
        )
        self._poll_thread.start()
        return opened

    def open_port_count(self) -> int:
        if not self._open:
            return 0
        if hasattr(self._lib, "stagerig_winmm_in_open_count"):
            try:
                return int(self._lib.stagerig_winmm_in_open_count())
            except Exception:
                pass
        return 1 if self.is_port_open() else 0

    def open_virtual_port(self, name: str) -> None:
        pass

    def close_port(self) -> None:
        was_open = self._open
        self._stop_poll = True
        self._open = False
        th = self._poll_thread
        self._poll_thread = None
        if th is not None and th.is_alive() and th is not threading.current_thread():
            th.join(timeout=0.35)
        if was_open:
            try:
                self._lib.stagerig_winmm_in_close()
            except Exception:
                pass

    def is_port_open(self) -> bool:
        if not self._open:
            return False
        try:
            return bool(self._lib.stagerig_winmm_in_is_open())
        except Exception:
            return self._open

    def ignore_types(self, sysex: bool = False, timing: bool = True, active_sense: bool = True) -> None:
        self._ignore_timing = bool(timing)
        self._ignore_active_sense = bool(active_sense)

    def set_callback(self, cb, data=None) -> None:
        self._callback = cb
        self._cb_data = data

    def _poll_loop(self) -> None:
        buf = (ctypes.c_uint32 * 64)()
        while self._open and not self._stop_poll:
            try:
                n = int(self._lib.stagerig_winmm_in_poll(buf, 64))
            except Exception:
                n = 0
            if n > 0:
                cb = self._callback
                cb_data = self._cb_data
                for i in range(n):
                    raw = int(buf[i])
                    status = raw & 0xFF
                    if self._ignore_timing and status == 0xF8:
                        continue
                    if self._ignore_active_sense and status == 0xFE:
                        continue
                    d1 = (raw >> 8) & 0xFF
                    d2 = (raw >> 16) & 0xFF
                    cmd = status & 0xF0
                    if cmd in (0xC0, 0xD0) or status in (0xF1, 0xF3):
                        msg = [status, d1]
                    elif status in (0xF0, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8, 0xFA, 0xFB, 0xFC, 0xFE, 0xFF):
                        msg = [status]
                    else:
                        msg = [status, d1, d2]
                    if cb is not None:
                        try:
                            cb((msg, 0.0), cb_data)
                        except Exception:
                            pass
            else:
                time.sleep(0.002)


if sys.platform == "win32":
    class _MIDIINCAPSW(ctypes.Structure):
        _pack_ = 1
        _fields_ = [
            ("wMid", ctypes.c_uint16),
            ("wPid", ctypes.c_uint16),
            ("vDriverVersion", ctypes.c_uint32),
            ("szPname", ctypes.c_wchar * 32),
            ("dwSupport", ctypes.c_uint32),
        ]

    class _MIDIOUTCAPSW(ctypes.Structure):
        _pack_ = 1
        _fields_ = [
            ("wMid", ctypes.c_uint16),
            ("wPid", ctypes.c_uint16),
            ("vDriverVersion", ctypes.c_uint32),
            ("szPname", ctypes.c_wchar * 32),
            ("wTechnology", ctypes.c_uint16),
            ("wVoices", ctypes.c_uint16),
            ("wNotes", ctypes.c_uint16),
            ("wChannelMask", ctypes.c_uint16),
            ("dwSupport", ctypes.c_uint32),
        ]

    _WINMM = ctypes.windll.winmm
    _MIDIINPROC = ctypes.WINFUNCTYPE(
        None,
        ctypes.c_void_p,
        ctypes.c_uint,
        ctypes.c_size_t,
        ctypes.c_size_t,
        ctypes.c_size_t,
    )
    _WINMM.midiInGetNumDevs.restype = ctypes.c_uint
    _WINMM.midiInGetDevCapsW.argtypes = [ctypes.c_size_t, ctypes.POINTER(_MIDIINCAPSW), ctypes.c_uint]
    _WINMM.midiInGetDevCapsW.restype = ctypes.c_uint
    _WINMM.midiInOpen.argtypes = [
        ctypes.POINTER(ctypes.c_void_p),
        ctypes.c_uint,
        ctypes.c_void_p,
        ctypes.c_size_t,
        ctypes.c_uint32,
    ]
    _WINMM.midiInOpen.restype = ctypes.c_uint
    _WINMM.midiInStart.argtypes = [ctypes.c_void_p]
    _WINMM.midiInStop.argtypes = [ctypes.c_void_p]
    _WINMM.midiInReset.argtypes = [ctypes.c_void_p]
    _WINMM.midiInClose.argtypes = [ctypes.c_void_p]
    _WINMM.midiOutGetNumDevs.restype = ctypes.c_uint
    _WINMM.midiOutGetDevCapsW.argtypes = [ctypes.c_size_t, ctypes.POINTER(_MIDIOUTCAPSW), ctypes.c_uint]
    _WINMM.midiOutGetDevCapsW.restype = ctypes.c_uint
    _WINMM.midiOutOpen.argtypes = [
        ctypes.POINTER(ctypes.c_void_p),
        ctypes.c_uint,
        ctypes.c_size_t,
        ctypes.c_size_t,
        ctypes.c_uint32,
    ]
    _WINMM.midiOutOpen.restype = ctypes.c_uint
    _WINMM.midiOutShortMsg.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
    _WINMM.midiOutClose.argtypes = [ctypes.c_void_p]

    class _WinMMMidiIn:
        def __init__(self, name: str = "") -> None:
            self._handle: Optional[ctypes.c_void_p] = None
            self._callback = None
            self._cb_data = None
            self._ignore_timing = True
            self._ignore_active_sense = True
            self._closing = False
            self._lock = threading.RLock()

            def _proc(hmi, wmsg, dw_inst, dw_p1, dw_p2):
                if self._closing or wmsg != 0x3C3 or not self._callback:  # MIM_DATA
                    return
                status = dw_p1 & 0xFF
                if status == 0xF8 and self._ignore_timing:
                    return
                if status == 0xFE and self._ignore_active_sense:
                    return
                d1 = (dw_p1 >> 8) & 0xFF
                d2 = (dw_p1 >> 16) & 0xFF
                hi = status & 0xF0
                if hi in (0xC0, 0xD0) or status in (0xF1, 0xF3):
                    msg = [status, d1]
                elif status >= 0xF4:
                    msg = [status]
                else:
                    msg = [status, d1, d2]
                try:
                    cb = self._callback
                    if cb and not self._closing:
                        cb((msg, 0.0), self._cb_data)
                except Exception:
                    pass

            self._cb_ref = _MIDIINPROC(_proc)

        def get_ports(self) -> List[str]:
            n = int(_WINMM.midiInGetNumDevs())
            ports: List[str] = []
            for idx in range(n):
                caps = _MIDIINCAPSW()
                rc = _WINMM.midiInGetDevCapsW(idx, ctypes.byref(caps), ctypes.sizeof(caps))
                if rc == 0:
                    ports.append(caps.szPname or f"MIDI In {idx}")
                else:
                    ports.append(f"MIDI In {idx}")
            return ports

        def open_port(self, idx: int) -> None:
            with self._lock:
                self.close_port()
                self._closing = False
                handle = ctypes.c_void_p()
                rc = _WINMM.midiInOpen(
                    ctypes.byref(handle),
                    int(idx),
                    ctypes.cast(self._cb_ref, ctypes.c_void_p),
                    0,
                    0x30000,  # CALLBACK_FUNCTION
                )
                if rc != 0 or not handle.value:
                    raise RuntimeError(f"WinMM midiInOpen({idx}) erro {rc}")
                self._handle = handle
                _WINMM.midiInStart(handle)

        def open_virtual_port(self, name: str) -> None:
            pass

        def close_port(self) -> None:
            with self._lock:
                self._closing = True
                h = self._handle
                self._handle = None
            if h is not None:
                try:
                    _WINMM.midiInStop(h)
                except Exception:
                    pass
                try:
                    _WINMM.midiInReset(h)
                except Exception:
                    pass
                try:
                    _WINMM.midiInClose(h)
                except Exception:
                    pass

        def is_port_open(self) -> bool:
            with self._lock:
                return self._handle is not None and not self._closing

        def ignore_types(self, sysex: bool = False, timing: bool = True, active_sense: bool = True) -> None:
            self._ignore_timing = bool(timing)
            self._ignore_active_sense = bool(active_sense)

        def set_callback(self, cb, data=None) -> None:
            self._callback = cb
            self._cb_data = data

    class _WinMMMidiOut(_NullMidiOut):
        def __init__(self, name: str = "") -> None:
            super().__init__(name)
            self._handle: Optional[ctypes.c_void_p] = None

        def get_ports(self) -> List[str]:
            n = int(_WINMM.midiOutGetNumDevs())
            ports: List[str] = []
            for idx in range(n):
                caps = _MIDIOUTCAPSW()
                if _WINMM.midiOutGetDevCapsW(idx, ctypes.byref(caps), ctypes.sizeof(caps)) == 0:
                    ports.append(caps.szPname or f"MIDI Out {idx}")
                else:
                    ports.append(f"MIDI Out {idx}")
            return ports

        def open_port(self, idx: int) -> None:
            self.close_port()
            handle = ctypes.c_void_p()
            if _WINMM.midiOutOpen(ctypes.byref(handle), int(idx), 0, 0, 0) == 0 and handle.value:
                self._handle = handle
                self._open = True

        def close_port(self) -> None:
            h = self._handle
            self._handle = None
            self._open = False
            if h is not None:
                try:
                    _WINMM.midiOutClose(h)
                except Exception:
                    pass

        def send_message(self, msg: List[int]) -> None:
            if not self._handle or not msg:
                return
            b0 = msg[0] & 0xFF
            b1 = (msg[1] & 0xFF) if len(msg) > 1 else 0
            b2 = (msg[2] & 0xFF) if len(msg) > 2 else 0
            packed = b0 | (b1 << 8) | (b2 << 16)
            _WINMM.midiOutShortMsg(self._handle, packed)


def _create_midi_in(name: str = "", audio_lib=None):
    global _WINMM_C_LIB
    if audio_lib is not None:
        _WINMM_C_LIB = audio_lib
    if sys.platform == "win32" and os.environ.get("P61X_USE_RTMIDI") != "1":
        c_lib = audio_lib or _WINMM_C_LIB
        if c_lib is not None and hasattr(c_lib, "stagerig_winmm_in_poll"):
            return _CWinMMMidiIn(c_lib, name=name)
        return _WinMMMidiIn(name=name)
    if HAS_RTMIDI and rtmidi is not None:
        return rtmidi.MidiIn(name=name)
    if sys.platform == "win32":
        c_lib = audio_lib or _WINMM_C_LIB
        if c_lib is not None and hasattr(c_lib, "stagerig_winmm_in_poll"):
            return _CWinMMMidiIn(c_lib, name=name)
        return _WinMMMidiIn(name=name)
    return _NullMidiIn(name=name)


def _create_midi_out(name: str):
    if sys.platform == "win32" and os.environ.get("P61X_USE_RTMIDI") != "1":
        return _WinMMMidiOut(name=name)
    if HAS_RTMIDI and rtmidi is not None:
        return rtmidi.MidiOut(name=name)
    if sys.platform == "win32":
        return _WinMMMidiOut(name=name)
    return _NullMidiOut(name=name)

from standalone_audio_engine import StandaloneAudioEngine
from standalone_timbre_catalog import (
    CONFIG_DIR,
    LIVE_RIG_BANK_NAME,
    LOCAL_SOUNDFONTS_DIR,
    SoundPackManager,
    TimbreCatalog,
    ensure_default_configs,
    load_all_standalone_banks,
    save_standalone_banks,
)

BASE_DIR = os.path.dirname(os.path.abspath(__file__))

MAPPINGS_FILE = os.path.join(CONFIG_DIR, "midi_mappings.json")
UI_MAPPINGS_FILE = os.path.join(CONFIG_DIR, "ui_mappings.json")
CONTROLLER_PROFILES_DIR = os.path.join(CONFIG_DIR, "controller_profiles")
CONTROLLER_STATE_FILE = os.path.join(CONFIG_DIR, "controller_state.json")

VIRTUAL_CLIENT_NAME = "P61x Console"
VIRTUAL_IN_PORT_NAME = "P61x Console In"
VIRTUAL_OUT_PORT_NAME = "P61x Console Thru Out"

HW_INPUT_KEYWORDS = [
    "amw",
    "p61x",
    "origin",
    "midiplus",
    "keystation",
    "oxygen",
    "arturia",
    "launchkey",
    "komplete",
    "roland",
    "yamaha",
    "korg",
    "casio",
    "nord",
    "studiologic",
    "numa",
    "m-vave",
    "widi",
    "usb",
]


class StandaloneMidiEngine:
    """
    Core Standalone P61x Console Engine (v1.3.3):
    Manages TimbreCatalog (98 timbres), SoundPackManager (18 packs), StandaloneAudioEngine,
    Setlist Banks, 4-Zone State, 5-Layer Worship Pad, 4-Slot Drum Pads, Controller Profiles,
    and Windows/ALSA MIDI I/O.
    """

    def __init__(self, event_callback: Optional[Callable[[dict], None]] = None) -> None:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        os.makedirs(CONTROLLER_PROFILES_DIR, exist_ok=True)

        self.event_callback = event_callback
        self._lock = threading.RLock()
        self._running = True

        self.active_controller_profile: str = ""
        self.ui_theme: str = "modern"
        self._load_controller_state()

        # 1. Initialize Timbre Catalog (98 timbres), Banks & Modular SoundPack Manager
        self.catalog = TimbreCatalog()
        self.banks: Dict[str, List[dict]] = load_all_standalone_banks(self.catalog)
        self.current_bank_name: str = (
            LIVE_RIG_BANK_NAME if LIVE_RIG_BANK_NAME in self.banks else next(iter(self.banks))
        )
        self.current_preset_index: int = 0
        self.soundpacks = SoundPackManager(
            self.catalog,
            emit_callback=self._emit_event,
            on_pack_installed=self._on_soundpack_installed,
        )

        # 2. Initialize Unified Standalone Audio Engine
        self.audio = StandaloneAudioEngine(self.catalog)

        # 3. Load persistent MIDI mappings
        self.mappings: Dict[str, dict] = self._load_mappings()
        self.ui_mappings: Dict[str, dict] = self._load_ui_mappings()

        # 4. Initialize current Multi-Zone (up to 8) state & apply active preset to DSP
        self.zone_state = {
            "libs": [
                "1 - A_PIANO/1 - Model D 1983",
                "2 - E_PIANO/1 - EP-Mark I",
                "Fantasia Bells.sf2/FantasiaBells - TIMB",
                "Nord Red Ambient Pad.sf2/Red Ambient Pad",
                "", "", "", "",
            ],
            "zone_names": ["Acoustic Piano", "Electric Piano", "Keys / Bells", "Nord Ambient Pad", "Zona Livre", "Zona Livre", "Zona Livre", "Zona Livre"],
            "zone_models": ["Model D 1983", "EP-Mark I Vintage", "Fantasia Bells", "Nord Red Ambient Pad", "", "", "", ""],
            "volumes": [105, 70, 45, 95, 90, 90, 90, 90],
            "mutes": [False] * 8,
            "solos": [False] * 8,
            "rev": [65, 70, 80, 90, 50, 50, 50, 50],
            "dly": [20, 18, 38, 25, 18, 18, 18, 18],
            "chorus": [0] * 8,
            "attacks": [64] * 8,
            "releases": [64] * 8,
            "transposes": [0] * 8,
            "key_lows": [21] * 8,
            "key_his": [108] * 8,
            "pans": [64] * 8,
            "cutoffs": [127] * 8,
            "resonances": [0] * 8,
            "tones": [64] * 8,
            "eqs": [[0.0, 0.0, 0.0, 0.0, 0.0] for _ in range(8)],
            "sustain_enables": [True] * 8,
            "channels": [1] * 8,
            "velocity_curves": [0] * 8,
            "trim_dbs": [0.0] * 8,
            "zone_count": 4,
        }
        initial_preset = self.get_current_preset()
        self._apply_preset_dict_to_zone_state(initial_preset)
        self.audio.apply_preset(initial_preset)
        self.audio.prewarm_presets_background(self.banks.get(self.current_bank_name, []))

        # 5. Setup Windows WinMM / CoreAudio / ALSA MIDI Input & Output
        self.virtual_out = _create_midi_out(name=VIRTUAL_CLIENT_NAME)
        if sys.platform != "win32":
            try:
                self.virtual_out.open_virtual_port(VIRTUAL_OUT_PORT_NAME)
            except Exception:
                pass
        self.selected_output_port: str = "internal:Standalone C DSP Engine"

        self.hw_in = _create_midi_in(
            name=VIRTUAL_CLIENT_NAME,
            audio_lib=getattr(self.audio, "_lib", None),
        )
        self.hw_in.ignore_types(sysex=False, timing=True, active_sense=True)
        self.hw_in.set_callback(self._on_midi_in_callback, data="hw")
        self._extra_hw_ins: List[Any] = []
        self._opened_hw_names: List[str] = []
        self.selected_input_port: str = "auto"
        self.connected_input_name: str = "Nenhum"

        self.virtual_in = _create_midi_in(
            name=VIRTUAL_CLIENT_NAME,
            audio_lib=getattr(self.audio, "_lib", None),
        )
        self.virtual_in.ignore_types(sysex=False, timing=True, active_sense=True)
        if sys.platform != "win32":
            try:
                self.virtual_in.open_virtual_port(VIRTUAL_IN_PORT_NAME)
                self.virtual_in.set_callback(self._on_midi_in_callback, data="virtual")
            except Exception:
                pass

        self.auto_connect_input()

        # 6. Background watchdog for USB MIDI hot-plug and audio stream health
        self._watchdog_thread = threading.Thread(target=self._watchdog_loop, daemon=True)
        self._watchdog_thread.start()

    def _on_soundpack_installed(self, pack_id: str) -> None:
        """Re-applies current preset when a pack finishes downloading so locked zones activate live."""
        try:
            preset = copy.deepcopy(self.get_current_preset())
            seq = self.audio.bump_preset_generation()
            self.audio.apply_preset(preset, target_seq=seq)
        except Exception:
            pass

    # -------------------------------------------------------------------------
    # Configuration, Controller Profiles, Theme & Mappings Persistence
    # -------------------------------------------------------------------------
    def _load_controller_state(self) -> None:
        if os.path.isfile(CONTROLLER_STATE_FILE):
            try:
                with open(CONTROLLER_STATE_FILE, "r", encoding="utf-8") as f:
                    st = json.load(f)
                if isinstance(st, dict):
                    self.active_controller_profile = str(st.get("active_profile", ""))
                    theme = str(st.get("theme", "modern"))
                    if theme in ("modern", "retro", "studio", "midnight"):
                        self.ui_theme = theme
            except Exception:
                pass

    def _save_controller_state(self) -> None:
        try:
            os.makedirs(CONFIG_DIR, exist_ok=True)
            with open(CONTROLLER_STATE_FILE, "w", encoding="utf-8") as f:
                json.dump(
                    {
                        "active_profile": self.active_controller_profile,
                        "theme": self.ui_theme,
                    },
                    f,
                    indent=2,
                    ensure_ascii=False,
                )
        except Exception:
            pass

    def set_ui_theme(self, theme: str) -> str:
        if theme in ("modern", "retro", "studio", "midnight"):
            self.ui_theme = theme
            self._save_controller_state()
        return self.ui_theme

    def _load_mappings(self) -> Dict[str, dict]:
        if os.path.isfile(MAPPINGS_FILE):
            try:
                with open(MAPPINGS_FILE, "r", encoding="utf-8") as f:
                    loaded = json.load(f)
                if isinstance(loaded, dict):
                    return loaded
            except Exception:
                pass
        return {}

    def _load_ui_mappings(self) -> Dict[str, dict]:
        if os.path.isfile(UI_MAPPINGS_FILE):
            try:
                with open(UI_MAPPINGS_FILE, "r", encoding="utf-8") as f:
                    loaded = json.load(f)
                if isinstance(loaded, dict):
                    return loaded
            except Exception:
                pass
        return {}

    def _save_mappings_dict(self, data: Dict[str, dict]) -> bool:
        try:
            os.makedirs(CONFIG_DIR, exist_ok=True)
            with open(MAPPINGS_FILE, "w", encoding="utf-8") as f:
                json.dump(data, f, indent=2, ensure_ascii=False)
            return True
        except Exception:
            return False

    def save_mappings(self, new_mappings: Dict[str, dict], ui_maps: Optional[Dict[str, dict]] = None) -> bool:
        with self._lock:
            self.mappings = new_mappings
            if ui_maps is not None:
                self.ui_mappings = dict(ui_maps)
                try:
                    os.makedirs(CONFIG_DIR, exist_ok=True)
                    with open(UI_MAPPINGS_FILE, "w", encoding="utf-8") as f:
                        json.dump(self.ui_mappings, f, indent=2, ensure_ascii=False)
                except Exception:
                    pass
            return self._save_mappings_dict(self.mappings)

    def _profile_slug(self, name: str) -> str:
        slug = re.sub(r"[^A-Za-z0-9_.-]+", "_", name.strip()).strip("_")
        return slug or "controller"

    def list_controller_profiles(self) -> List[dict]:
        os.makedirs(CONTROLLER_PROFILES_DIR, exist_ok=True)
        profiles: List[dict] = []
        for fname in sorted(os.listdir(CONTROLLER_PROFILES_DIR)):
            if not fname.endswith(".json"):
                continue
            fpath = os.path.join(CONTROLLER_PROFILES_DIR, fname)
            try:
                with open(fpath, "r", encoding="utf-8") as f:
                    data = json.load(f)
                ui_maps = data.get("ui_mappings", {})
                oc_raw = data.get("octapad_count")
                oc_val = max(0, min(16, int(oc_raw))) if isinstance(oc_raw, (int, float)) else None
                profiles.append(
                    {
                        "name": str(data.get("name", os.path.splitext(fname)[0])),
                        "slug": os.path.splitext(fname)[0],
                        "description": str(data.get("description", "")).strip(),
                        "count": len(ui_maps) if isinstance(ui_maps, dict) else 0,
                        "octapad_count": oc_val,
                        "updated_at": data.get("updated_at", ""),
                    }
                )
            except Exception:
                pass
        return profiles

    def save_controller_profile(
        self, profile_name: str, ui_mappings: dict, octapad_count: Optional[int] = None
    ) -> dict:
        clean_name = (profile_name or "").strip() or "Meu Controlador"
        slug = self._profile_slug(clean_name)
        os.makedirs(CONTROLLER_PROFILES_DIR, exist_ok=True)
        fpath = os.path.join(CONTROLLER_PROFILES_DIR, f"{slug}.json")
        if octapad_count is not None and int(octapad_count) >= 0:
            oc_eff = max(0, min(16, int(octapad_count)))
            self.audio.set_drum_pad_count(oc_eff)
        else:
            oc_eff = int(self.audio.drum_pad_count)
        payload = {
            "name": clean_name,
            "updated_at": time.strftime("%Y-%m-%d %H:%M:%S"),
            "octapad_count": oc_eff,
            "ui_mappings": ui_mappings if isinstance(ui_mappings, dict) else {},
        }
        with open(fpath, "w", encoding="utf-8") as f:
            json.dump(payload, f, indent=2, ensure_ascii=False)

        with self._lock:
            self.active_controller_profile = clean_name
            self.ui_mappings = dict(payload["ui_mappings"])
            self._save_controller_state()

        return {
            "ok": True,
            "active_profile": self.active_controller_profile,
            "octapad_count": oc_eff,
            "drum_pads": self.audio.get_drum_pads_state(),
            "profiles": self.list_controller_profiles(),
        }

    def load_controller_profile(self, profile_name: str) -> dict:
        os.makedirs(CONTROLLER_PROFILES_DIR, exist_ok=True)
        target_data = None
        for fname in os.listdir(CONTROLLER_PROFILES_DIR):
            if not fname.endswith(".json"):
                continue
            fpath = os.path.join(CONTROLLER_PROFILES_DIR, fname)
            try:
                with open(fpath, "r", encoding="utf-8") as f:
                    d = json.load(f)
                if d.get("name") == profile_name or os.path.splitext(fname)[0] == profile_name:
                    target_data = d
                    break
            except Exception:
                pass
        if not target_data:
            return {"ok": False, "ui_mappings": {}, "active_profile": self.active_controller_profile}

        ui_maps = target_data.get("ui_mappings", {})
        if not isinstance(ui_maps, dict):
            ui_maps = {}
        with open(UI_MAPPINGS_FILE, "w", encoding="utf-8") as f:
            json.dump(ui_maps, f, indent=2, ensure_ascii=False)

        oc_raw = target_data.get("octapad_count")
        if isinstance(oc_raw, (int, float)):
            self.audio.set_drum_pad_count(max(0, min(16, int(oc_raw))))

        with self._lock:
            self.active_controller_profile = str(target_data.get("name", profile_name))
            self.ui_mappings = dict(ui_maps)
            self._save_controller_state()

        return {
            "ok": True,
            "active_profile": self.active_controller_profile,
            "ui_mappings": ui_maps,
            "octapad_count": int(self.audio.drum_pad_count),
            "drum_pads": self.audio.get_drum_pads_state(),
            "profiles": self.list_controller_profiles(),
        }

    def delete_controller_profile(self, profile_name: str) -> dict:
        os.makedirs(CONTROLLER_PROFILES_DIR, exist_ok=True)
        for fname in list(os.listdir(CONTROLLER_PROFILES_DIR)):
            if not fname.endswith(".json"):
                continue
            fpath = os.path.join(CONTROLLER_PROFILES_DIR, fname)
            try:
                with open(fpath, "r", encoding="utf-8") as f:
                    d = json.load(f)
                if d.get("name") == profile_name or os.path.splitext(fname)[0] == profile_name:
                    os.remove(fpath)
                    break
            except Exception:
                pass
        if self.active_controller_profile == profile_name:
            self.active_controller_profile = ""
            self._save_controller_state()
        return {
            "ok": True,
            "active_profile": self.active_controller_profile,
            "profiles": self.list_controller_profiles(),
        }

    def clear_all_mappings(self) -> dict:
        with self._lock:
            self.mappings = {}
            self.ui_mappings = {}
            self._save_mappings_dict({})
            with open(UI_MAPPINGS_FILE, "w", encoding="utf-8") as f:
                json.dump({}, f)
            self.active_controller_profile = ""
            self._save_controller_state()
        return {"ok": True, "active_profile": "", "ui_mappings": {}, "profiles": self.list_controller_profiles()}

    # -------------------------------------------------------------------------
    # MIDI Port Discovery, Hotplug & Rescan
    # -------------------------------------------------------------------------
    def list_input_ports(self) -> List[dict]:
        ports: List[dict] = []
        try:
            with self._lock:
                raw_ports = self.hw_in.get_ports()
            for idx, name in enumerate(raw_ports):
                low = name.lower()
                if VIRTUAL_CLIENT_NAME.lower() in low or "numa standalone" in low or "numa live rig" in low:
                    continue
                if "midi through" in low:
                    continue
                is_hw = any(k in low for k in HW_INPUT_KEYWORDS)
                is_ble = any(k in low for k in ("ble", "bluetooth", "widi", "m-vave"))
                ports.append(
                    {
                        "index": idx,
                        "id": name,
                        "name": name,
                        "is_hardware": is_hw,
                        "connected": True,
                        "transport": "ble" if is_ble else "usb",
                    }
                )
        except Exception:
            pass
        return ports

    def list_output_ports(self) -> List[dict]:
        return [
            {
                "index": -1,
                "id": "internal:Standalone C DSP Engine",
                "name": f"Interno: Standalone 4-Zone C FluidSynth + Reverb + Delay + Pad ({self.audio.reported_latency_ms}ms)",
                "is_virtual": True,
            }
        ]

    def _close_all_hw_inputs(self) -> None:
        try:
            self.hw_in.close_port()
        except Exception:
            pass
        for extra in list(self._extra_hw_ins):
            try:
                extra.close_port()
            except Exception:
                pass
        self._extra_hw_ins.clear()
        self._opened_hw_names.clear()

    def _port_priority_score(self, name: str) -> int:
        low = name.lower()
        if "p61x" in low or "amw" in low:
            return 100
        if "origin" in low:
            return 90
        if any(k in low for k in HW_INPUT_KEYWORDS):
            return 70
        return 40

    def auto_connect_input(self) -> str:
        ports = self.list_input_ports()
        if not ports:
            with self._lock:
                self._close_all_hw_inputs()
                self.connected_input_name = "Virtual / Teclado 61 Teclas"
            return self.connected_input_name

        if self.selected_input_port not in ("auto", "", "virtual-p61x", "none"):
            for p in ports:
                if p["id"] == self.selected_input_port or p["name"] == self.selected_input_port:
                    return self.select_input_port(self.selected_input_port)

        return self.select_input_port("auto")

    def select_input_port(self, port_id: str) -> str:
        with self._lock:
            self._close_all_hw_inputs()

            if not port_id or port_id in ("none", "virtual-p61x"):
                self.selected_input_port = port_id or "virtual-p61x"
                self.connected_input_name = "Virtual / Teclado 61 Teclas"
                self._emit_port_status(reason="selected")
                return self.connected_input_name

            raw_ports = self.hw_in.get_ports()
            valid_entries = [
                (idx, name)
                for idx, name in enumerate(raw_ports)
                if VIRTUAL_CLIENT_NAME.lower() not in name.lower()
                and "numa standalone" not in name.lower()
                and "microsoft gs wavetable" not in name.lower()
            ]

            if port_id == "auto":
                self.selected_input_port = "auto"
                if not valid_entries:
                    self.connected_input_name = "Virtual / Teclado 61 Teclas"
                    self._emit_port_status(reason="selected")
                    return self.connected_input_name
                valid_entries.sort(key=lambda item: -self._port_priority_score(item[1]))
                opened_names: List[str] = []
                if hasattr(self.hw_in, "open_ports"):
                    try:
                        indices = [idx for idx, _ in valid_entries[:8]]
                        opened_idxs = self.hw_in.open_ports(indices)
                        idx_to_name = dict(valid_entries)
                        opened_names = [idx_to_name[i] for i in opened_idxs if i in idx_to_name]
                    except Exception:
                        opened_names = []
                else:
                    for pos, (idx, nm) in enumerate(valid_entries[:8]):
                        try:
                            if not opened_names:
                                self.hw_in.open_port(idx)
                                opened_names.append(nm)
                            else:
                                ex = _create_midi_in(
                                    name=f"{VIRTUAL_CLIENT_NAME} #{pos + 1}",
                                    audio_lib=getattr(self.audio, "_lib", None),
                                )
                                ex.ignore_types(sysex=False, timing=True, active_sense=True)
                                ex.set_callback(self._on_midi_in_callback, data="hw")
                                ex.open_port(idx)
                                self._extra_hw_ins.append(ex)
                                opened_names.append(nm)
                        except Exception:
                            pass
                if opened_names:
                    self._opened_hw_names = list(opened_names)
                    self.connected_input_name = (
                        opened_names[0]
                        if len(opened_names) == 1
                        else f"{opened_names[0]} (+{len(opened_names) - 1})"
                    )
                    self._emit_port_status(reason="connected")
                    return self.connected_input_name
                self.connected_input_name = "Virtual / Teclado 61 Teclas"
                self._emit_port_status(reason="disconnected")
                return self.connected_input_name

            self.selected_input_port = port_id
            target_idx = -1
            for idx, name in valid_entries:
                if name == port_id or port_id in name:
                    target_idx = idx
                    break

            if target_idx >= 0:
                try:
                    self.hw_in.open_port(target_idx)
                    self._opened_hw_names = [raw_ports[target_idx]]
                    self.connected_input_name = raw_ports[target_idx]
                    self._emit_port_status(reason="connected")
                    return self.connected_input_name
                except Exception:
                    pass

            self.connected_input_name = "Virtual / Teclado 61 Teclas"
            self._emit_port_status(reason="disconnected")
            return self.connected_input_name

    def _emit_port_status(self, reason: str = "status") -> None:
        ports = self.list_input_ports()
        self._emit_event(
            {
                "event": "port_status",
                "reason": reason,
                "ports": ports,
                "input_port": self.connected_input_name,
                "selected_port_id": self.selected_input_port,
                "connected_count": len(self._opened_hw_names) if self._opened_hw_names else 0,
                "available_count": len(ports),
                "output_port": self.selected_output_port,
            }
        )

    def force_hardware_rescan(self) -> None:
        if not self._running:
            return
        self._check_hotplug_once(force_audio=False)

    def rescan_midi_devices(self) -> dict:
        self._check_hotplug_once(force_audio=True)
        ports = self.list_input_ports()
        return {
            "ok": True,
            "ports": ports,
            "active_port": self.connected_input_name if ports else "",
            "selected_port_id": self.selected_input_port,
            "connected_count": len(self._opened_hw_names) if self._opened_hw_names else len(ports),
        }

    # -------------------------------------------------------------------------
    # Engine Status & Telemetry
    # -------------------------------------------------------------------------
    def get_engine_status(self) -> dict:
        tel = self.audio.get_telemetry()
        return {
            "running": tel["stream_active"],
            "standalone": True,
            "pipewire_latency": f"{tel['block_size']}/{tel['sample_rate']} ({tel['latency_ms']}ms)",
            "latency_ms": tel["latency_ms"],
            "active_voices": tel["active_voices"],
            "loaded_soundfonts": tel["loaded_soundfonts"],
            "total_timbres": len(self.catalog.timbres_list),
            "input_port": self.connected_input_name,
            "output_port": self.selected_output_port,
        }

    def restart_audio_engine(self) -> dict:
        self.audio.restart_audio_stream()
        seq = self.audio.bump_preset_generation()
        self.audio.apply_preset(self.get_current_preset(), target_seq=seq)
        st = self.get_engine_status()
        self._emit_event({"event": "numa_status", **st})
        return st

    # -------------------------------------------------------------------------
    # Setlist, Banks & 4-Zone Mixer / Timbre Control
    # -------------------------------------------------------------------------
    def get_banks_metadata(self) -> Dict[str, List[dict]]:
        return self.banks

    def get_current_preset(self) -> dict:
        plist = self.banks.get(self.current_bank_name, [])
        if not plist:
            plist = next(iter(self.banks.values()))
        idx = max(0, min(len(plist) - 1, self.current_preset_index))
        return plist[idx]

    def _pad_z(self, seq, default_val, n: int = 8) -> list:
        out = list(seq or [])[:n]
        while len(out) < n:
            out.append(default_val() if callable(default_val) else default_val)
        return out

    def _apply_preset_dict_to_zone_state(self, preset: dict) -> None:
        self.zone_state["libs"] = self._pad_z(
            preset.get(
                "libs",
                [
                    "1 - A_PIANO/1 - Model D 1983",
                    "2 - E_PIANO/1 - EP-Mark I",
                    "Fantasia Bells.sf2/FantasiaBells - TIMB",
                    "Nord Red Ambient Pad.sf2/Red Ambient Pad",
                ],
            ),
            "",
        )
        self.zone_state["zone_names"] = self._pad_z(
            preset.get("zone_names", ["Zone 1", "Zone 2", "Zone 3", "Zone 4"]), "Zona Livre"
        )
        self.zone_state["zone_models"] = self._pad_z(
            preset.get("zone_models", ["Piano", "EP", "Keys", "Pad"]), ""
        )
        self.zone_state["volumes"] = self._pad_z(preset.get("volumes", [100, 80, 50, 80]), 90)
        self.zone_state["mutes"] = self._pad_z(preset.get("mutes", [False] * 4), False)
        self.zone_state["solos"] = [False] * 8
        self.zone_state["rev"] = self._pad_z(preset.get("rev", [60, 60, 60, 80]), 50)
        self.zone_state["dly"] = self._pad_z(preset.get("dly", [20, 18, 18, 22]), 18)
        self.zone_state["chorus"] = self._pad_z(preset.get("chorus_ccs") or preset.get("chorus"), 0)
        self.zone_state["attacks"] = self._pad_z(preset.get("attack_ccs") or preset.get("attacks"), 64)
        self.zone_state["releases"] = self._pad_z(preset.get("release_ccs") or preset.get("releases"), 64)
        self.zone_state["transposes"] = self._pad_z(preset.get("transposes"), 0)
        self.zone_state["key_lows"] = self._pad_z(preset.get("key_lows"), 21)
        self.zone_state["key_his"] = self._pad_z(preset.get("key_his"), 108)
        self.zone_state["pans"] = self._pad_z(preset.get("pans"), 64)
        self.zone_state["cutoffs"] = self._pad_z(preset.get("cutoffs"), 127)
        self.zone_state["resonances"] = self._pad_z(preset.get("resonances"), 0)
        self.zone_state["tones"] = self._pad_z(preset.get("tones"), 64)
        eq_raw = list(preset.get("eqs", []))
        while len(eq_raw) < 8:
            eq_raw.append([0.0] * 5)
        self.zone_state["eqs"] = [list(e[:5]) if len(e) >= 5 else self._pad_z(e, 0.0, 5) for e in eq_raw[:8]]
        self.zone_state["sustain_enables"] = self._pad_z(preset.get("sustain_enables"), True)
        self.zone_state["channels"] = [
            max(0, min(16, int(c))) for c in self._pad_z(preset.get("channels", [1] * 8), 1)
        ]
        self.zone_state["velocity_curves"] = [
            max(0, min(3, int(vc))) for vc in self._pad_z(preset.get("velocity_curves", [0] * 8), 0)
        ]
        self.zone_state["trim_dbs"] = [
            max(-12.0, min(12.0, float(t or 0.0))) for t in self._pad_z(preset.get("trim_dbs", [0.0] * 8), 0.0)
        ]
        active_z = max(4, min(self.audio.max_zones, int(preset.get("zone_count", 4) or 4)))
        for idx in range(active_z, self.audio.max_zones):
            if str(self.zone_state["libs"][idx] or "").strip():
                active_z = idx + 1
        self.zone_state["zone_count"] = active_z

    def select_bank_and_preset(self, bank_name: str, preset_index: int) -> dict:
        with self._lock:
            bank_changed = False
            if bank_name in self.banks and bank_name != self.current_bank_name:
                self.current_bank_name = bank_name
                bank_changed = True
            plist = self.banks.get(self.current_bank_name, [])
            self.current_preset_index = max(0, min(len(plist) - 1, int(preset_index)))
            preset = plist[self.current_preset_index]
            self._apply_preset_dict_to_zone_state(preset)

        seq = self.audio.bump_preset_generation()
        threading.Thread(
            target=self.audio.apply_preset,
            args=(copy.deepcopy(preset), seq),
            daemon=True,
        ).start()
        if bank_changed:
            self.audio.prewarm_presets_background(plist)
        return preset

    def set_zone_timbre(self, zone_idx: int, lib_id: str) -> Optional[dict]:
        z = max(0, min(7, int(zone_idx)))
        info = self.audio.set_zone_timbre(z, lib_id)
        if not info:
            return None
        with self._lock:
            trim_v = float(info.get("trim_db", 0.0) or 0.0)
            self.zone_state["libs"][z] = info["lib_id"]
            self.zone_state["zone_names"][z] = info.get("zone_title", info["category_name"])
            self.zone_state["zone_models"][z] = info["model_name"]
            self.zone_state["trim_dbs"][z] = trim_v
            preset = self.get_current_preset()
            preset["libs"] = self._pad_z(preset.get("libs"), "")
            preset["zone_names"] = self._pad_z(preset.get("zone_names"), "Zona Livre")
            preset["zone_models"] = self._pad_z(preset.get("zone_models"), "")
            preset["trim_dbs"] = self._pad_z(preset.get("trim_dbs"), 0.0)
            preset["libs"][z] = info["lib_id"]
            preset["zone_names"][z] = info.get("zone_title", info["category_name"])
            preset["zone_models"][z] = info["model_name"]
            preset["trim_dbs"][z] = trim_v
            zc = int(self.zone_state.get("zone_count", 4))
            active_models = [
                m
                for m, mu in zip(self.zone_state["zone_models"][:zc], self.zone_state["mutes"][:zc])
                if m and not mu
            ]
            if active_models:
                preset["tag"] = " + ".join(active_models[:3])
        return {
            "zone_idx": z,
            "lib_id": info["lib_id"],
            "zone_title": info.get("zone_title", info["category_name"]),
            "model_name": info["model_name"],
            "trim_db": trim_v,
            "tag": preset.get("tag", ""),
        }

    def set_zone_gain_trim(self, zone_idx: int, db_trim: float) -> dict:
        z = max(0, min(7, int(zone_idx)))
        t = self.audio.set_zone_gain_trim(z, db_trim)
        with self._lock:
            self.zone_state["trim_dbs"][z] = t
            preset = self.get_current_preset()
            preset["trim_dbs"] = self._pad_z(preset.get("trim_dbs"), 0.0)
            preset["trim_dbs"][z] = t
        return {"ok": True, "zone_idx": z, "trim_db": t}

    def set_zone_channel(self, zone_idx: int, channel: int) -> dict:
        z = max(0, min(7, int(zone_idx)))
        ch = max(0, min(16, int(channel)))
        with self._lock:
            self.zone_state["channels"][z] = ch
            preset = self.get_current_preset()
            preset["channels"] = self._pad_z(preset.get("channels"), 1)
            preset["channels"][z] = ch
        self.audio.set_zone_channel(z, ch)
        return {"zone_idx": z, "channel": ch}

    def set_zone_velocity_curve(self, zone_idx: int, curve: int) -> dict:
        z = max(0, min(7, int(zone_idx)))
        vc = max(0, min(3, int(curve)))
        with self._lock:
            self.zone_state["velocity_curves"][z] = vc
            preset = self.get_current_preset()
            preset["velocity_curves"] = self._pad_z(preset.get("velocity_curves"), 0)
            preset["velocity_curves"][z] = vc
        applied = self.audio.set_zone_velocity_curve(z, vc)
        return {"ok": True, "zone_idx": z, "velocity_curve": applied}

    def set_active_zone_count(self, count: int) -> dict:
        with self._lock:
            cnt = max(4, min(self.audio.max_zones, int(count)))
            self.zone_state["zone_count"] = cnt
            self.audio.active_zones = cnt
            preset = self.get_current_preset()
            preset["zone_count"] = cnt
            for z in range(8):
                has_lib = bool(str(self.zone_state["libs"][z] or "").strip())
                self.audio.set_zone_enabled(z, (z < cnt) and has_lib)
        return {
            "active_zones": cnt,
            "max_zones": self.audio.max_zones,
        }

    def set_max_zones_setting(self, max_zones: int) -> dict:
        mz = self.audio.set_max_zones(max_zones)
        with self._lock:
            if int(self.zone_state.get("zone_count", 4)) > mz:
                self.zone_state["zone_count"] = mz
                preset = self.get_current_preset()
                preset["zone_count"] = mz
        return {
            "max_zones": mz,
            "active_zones": int(self.zone_state.get("zone_count", 4)),
        }

    def set_zone_params(
        self,
        zone_idx: int,
        semitones: int,
        key_low: int,
        key_hi: int,
        pan: int = 64,
        cutoff: int = 127,
        resonance: int = 0,
        tone: int = 64,
        sustain_enable: bool = True,
    ) -> dict:
        z = max(0, min(7, int(zone_idx)))
        semi = max(-24, min(24, int(semitones)))
        kl = max(0, min(127, int(key_low)))
        kh = max(kl, min(127, int(key_hi)))
        pan_v = max(0, min(127, int(pan)))
        cut_v = max(0, min(127, int(cutoff)))
        res_v = max(0, min(127, int(resonance)))
        tone_v = max(0, min(127, int(tone)))
        sus = bool(sustain_enable)

        with self._lock:
            self.zone_state["transposes"][z] = semi
            self.zone_state["key_lows"][z] = kl
            self.zone_state["key_his"][z] = kh
            self.zone_state["pans"][z] = pan_v
            self.zone_state["cutoffs"][z] = cut_v
            self.zone_state["resonances"][z] = res_v
            self.zone_state["tones"][z] = tone_v
            self.zone_state["sustain_enables"][z] = sus

            preset = self.get_current_preset()
            for field, default_val in (
                ("transposes", 0),
                ("key_lows", 21),
                ("key_his", 108),
                ("pans", 64),
                ("cutoffs", 127),
                ("resonances", 0),
                ("tones", 64),
                ("sustain_enables", True),
            ):
                if field not in preset or len(preset[field]) < 8:
                    preset[field] = self._pad_z(preset.get(field), default_val)
            preset["transposes"][z] = semi
            preset["key_lows"][z] = kl
            preset["key_his"][z] = kh
            preset["pans"][z] = pan_v
            preset["cutoffs"][z] = cut_v
            preset["resonances"][z] = res_v
            preset["tones"][z] = tone_v
            preset["sustain_enables"][z] = sus

        self.audio.set_zone_params(z, semi, kl, kh, sus)
        self.audio.set_zone_pan(z, pan_v)
        self.audio.set_zone_filter(z, cut_v, res_v, tone_v)
        return {
            "zone_idx": z,
            "transpose": semi,
            "key_low": kl,
            "key_hi": kh,
            "pan": pan_v,
            "cutoff": cut_v,
            "resonance": res_v,
            "tone": tone_v,
            "sustain_enable": sus,
        }

    def set_global_transpose(self, semitones: int) -> int:
        gt = max(-12, min(12, int(semitones)))
        with self._lock:
            self.audio.global_transpose = gt
            self.audio._save_audio_config()
            for z in range(8):
                self.audio.set_zone_params(
                    z,
                    self.zone_state["transposes"][z],
                    self.zone_state["key_lows"][z],
                    self.zone_state["key_his"][z],
                    self.zone_state["sustain_enables"][z],
                )
        return gt

    def get_global_transpose(self) -> int:
        return int(self.audio.global_transpose)

    def set_zone_eq(
        self,
        zone_idx: int,
        low_db: float,
        low_mid_db: float,
        mid_db: float,
        high_mid_db: float,
        high_db: float,
    ) -> List[float]:
        z = max(0, min(7, int(zone_idx)))
        bands = [
            max(-12.0, min(12.0, round(float(v), 1)))
            for v in (low_db, low_mid_db, mid_db, high_mid_db, high_db)
        ]
        with self._lock:
            self.zone_state["eqs"][z] = bands
            preset = self.get_current_preset()
            eq_raw = list(preset.get("eqs", []))
            while len(eq_raw) < 8:
                eq_raw.append([0.0, 0.0, 0.0, 0.0, 0.0])
            preset["eqs"] = eq_raw[:8]
            preset["eqs"][z] = list(bands)
        self.audio.set_zone_eq(z, bands[0], bands[1], bands[2], bands[3], bands[4])
        return bands

    def set_bpm(self, bpm: float) -> int:
        bpm_i = max(30, min(260, int(round(float(bpm)))))
        with self._lock:
            preset = self.get_current_preset()
            preset["bpm"] = bpm_i
        self.audio.set_bpm(float(bpm_i))
        return bpm_i

    def set_zone_volume(self, zone_idx: int, value: int) -> None:
        z = max(0, min(7, int(zone_idx)))
        val = max(0, min(127, int(value)))
        with self._lock:
            self.zone_state["volumes"][z] = val
            preset = self.get_current_preset()
            preset["volumes"] = self._pad_z(preset.get("volumes"), 90)
            preset["volumes"][z] = val
        self.audio.set_zone_volume(z, val)

    def set_zone_mute(self, zone_idx: int, muted: bool) -> None:
        z = max(0, min(7, int(zone_idx)))
        m = bool(muted)
        with self._lock:
            self.zone_state["mutes"][z] = m
            preset = self.get_current_preset()
            preset["mutes"] = self._pad_z(preset.get("mutes"), False)
            preset["mutes"][z] = m
        self.audio.set_zone_mute(z, m)

    def set_zone_solo(self, zone_idx: int, soloed: bool) -> None:
        z = max(0, min(7, int(zone_idx)))
        s = bool(soloed)
        with self._lock:
            self.zone_state["solos"][z] = s
        self.audio.set_zone_solo(z, s)

    def set_zone_fx(self, zone_idx: int, fx_type: str, value: int) -> None:
        z = max(0, min(7, int(zone_idx)))
        val = max(0, min(127, int(value)))
        with self._lock:
            preset = self.get_current_preset()
            if fx_type == "rev":
                self.zone_state["rev"][z] = val
                preset["rev"] = self._pad_z(preset.get("rev"), 50)
                preset["rev"][z] = val
            elif fx_type == "dly":
                self.zone_state["dly"][z] = val
                preset["dly"] = self._pad_z(preset.get("dly"), 18)
                preset["dly"][z] = val
            elif fx_type == "chorus":
                self.zone_state["chorus"][z] = val
                preset["chorus"] = self._pad_z(preset.get("chorus") or preset.get("chorus_ccs"), 0)
                preset["chorus"][z] = val
                preset["chorus_ccs"] = list(preset["chorus"])
        self.audio.set_zone_fx(z, fx_type, val)

    def set_zone_chorus(self, zone_idx: int, value: int) -> None:
        self.set_zone_fx(zone_idx, "chorus", value)

    def set_zone_envelope(self, zone_idx: int, attack: int, release: int) -> None:
        z = max(0, min(7, int(zone_idx)))
        atk = max(0, min(127, int(attack)))
        rel = max(0, min(127, int(release)))
        with self._lock:
            self.zone_state["attacks"][z] = atk
            self.zone_state["releases"][z] = rel
            preset = self.get_current_preset()
            preset["attacks"] = self._pad_z(preset.get("attacks") or preset.get("attack_ccs"), 64)
            preset["releases"] = self._pad_z(preset.get("releases") or preset.get("release_ccs"), 64)
            preset["attacks"][z] = atk
            preset["attack_ccs"] = list(preset["attacks"])
            preset["releases"][z] = rel
            preset["release_ccs"] = list(preset["releases"])
        self.audio.set_zone_envelope(z, atk, rel)

    def import_custom_soundfont(self, src_path: str) -> dict:
        if not os.path.isfile(src_path):
            return {"imported": False}
        os.makedirs(LOCAL_SOUNDFONTS_DIR, exist_ok=True)
        fname = os.path.basename(src_path)
        dest = os.path.join(LOCAL_SOUNDFONTS_DIR, fname)
        if os.path.abspath(src_path) != os.path.abspath(dest):
            shutil.copy2(src_path, dest)
        cat = self.catalog.reload()
        return {"imported": True, "filename": fname, "catalog": cat}

    def save_current_preset(self, custom_name: Optional[str] = None) -> dict:
        with self._lock:
            preset = self.get_current_preset()
            if custom_name and custom_name.strip():
                preset["name"] = custom_name.strip()
            for k in (
                "libs",
                "zone_names",
                "zone_models",
                "volumes",
                "mutes",
                "rev",
                "dly",
                "chorus",
                "attacks",
                "releases",
                "transposes",
                "key_lows",
                "key_his",
                "pans",
                "cutoffs",
                "resonances",
                "tones",
                "sustain_enables",
                "channels",
                "velocity_curves",
                "trim_dbs",
            ):
                preset[k] = list(self.zone_state[k])
            preset["zone_count"] = int(self.zone_state.get("zone_count", 4))
            preset["eqs"] = [list(e) for e in self.zone_state["eqs"]]
            preset["chorus_ccs"] = list(self.zone_state["chorus"])
            preset["attack_ccs"] = list(self.zone_state["attacks"])
            preset["release_ccs"] = list(self.zone_state["releases"])
            zc = int(self.zone_state.get("zone_count", 4))
            active_models = [
                m
                for m, mu in zip(self.zone_state["zone_models"][:zc], self.zone_state["mutes"][:zc])
                if m and not mu
            ]
            if active_models:
                preset["tag"] = " + ".join(active_models[:3])
            save_standalone_banks(self.banks)
            return copy.deepcopy(preset)

    def create_new_preset(self, name: str, bank_name: Optional[str] = None) -> dict:
        with self._lock:
            target_bank = bank_name if (bank_name and bank_name in self.banks) else self.current_bank_name
            plist = self.banks.setdefault(target_bank, [])
            new_idx = len(plist)
            base = copy.deepcopy(self.get_current_preset())
            base["id"] = new_idx
            base["pc"] = min(127, new_idx)
            base["code"] = f"{new_idx + 1:02d}"
            base["bank_name"] = target_bank
            base["name"] = name.strip() or f"Custom Patch {new_idx + 1:02d}"
            for k in (
                "libs",
                "zone_names",
                "zone_models",
                "volumes",
                "mutes",
                "rev",
                "dly",
                "chorus",
                "attacks",
                "releases",
                "transposes",
                "key_lows",
                "key_his",
                "pans",
                "cutoffs",
                "resonances",
                "tones",
                "sustain_enables",
                "channels",
                "velocity_curves",
                "trim_dbs",
            ):
                base[k] = list(self.zone_state[k])
            base["zone_count"] = int(self.zone_state.get("zone_count", 4))
            base["eqs"] = [list(e) for e in self.zone_state["eqs"]]
            base["chorus_ccs"] = list(self.zone_state["chorus"])
            base["attack_ccs"] = list(self.zone_state["attacks"])
            base["release_ccs"] = list(self.zone_state["releases"])
            plist.append(base)
            self.current_bank_name = target_bank
            self.current_preset_index = new_idx
            save_standalone_banks(self.banks)
            return copy.deepcopy(base)

    # -------------------------------------------------------------------------
    # Direct Note / Performance Triggering & Master Controls
    # -------------------------------------------------------------------------
    def send_note_on(self, note: int, velocity: int = 100, channel: int = 1) -> None:
        self.audio.note_on(int(note), int(velocity), channel=int(channel))

    def send_note_off(self, note: int, channel: int = 1) -> None:
        self.audio.note_off(int(note), channel=int(channel))

    def send_raw_midi(self, message: List[int]) -> None:
        if not message:
            return
        status = message[0]
        cmd = status & 0xF0
        ch = (status & 0x0F) + 1
        d1 = message[1] if len(message) > 1 else 0
        d2 = message[2] if len(message) > 2 else 0
        if cmd == 0x90:
            if d2 > 0:
                self.audio.note_on(d1, d2, channel=ch)
            else:
                self.audio.note_off(d1, channel=ch)
        elif cmd == 0x80:
            self.audio.note_off(d1, channel=ch)
        elif cmd == 0xB0 and d1 in (1, 11, 64, 66, 67, 74):
            self.audio.send_performance_cc(d1, d2, channel=ch)
        elif cmd == 0xE0:
            bend = (d2 << 7) | d1
            self.audio.pitch_bend(bend, channel=ch)
        try:
            self.virtual_out.send_message(message)
        except Exception:
            pass

    def reload_timbre_catalog(self) -> List[dict]:
        return self.catalog.reload()

    def trigger_panic(self) -> None:
        self.audio.check_stream_health()
        self.audio.trigger_panic()

    def set_master_volume(self, value: int, target: str = "all") -> None:
        self.audio.set_master_volume(int(value), str(target))

    def set_master_mute(self, muted: bool, target: str = "all") -> None:
        self.audio.set_master_mute(bool(muted), str(target))

    # -------------------------------------------------------------------------
    # Hardware MIDI Input Callback (< 0.1ms Direct to C DSP Core)
    # -------------------------------------------------------------------------
    def _find_mapped_drum_pad(self, msg_type: str, number: int, channel: int) -> int:
        with self._lock:
            for ctrl_id, entry in self.ui_mappings.items():
                if not ctrl_id.startswith("drum_pad_") or not isinstance(entry, dict):
                    continue
                if str(entry.get("type", "")).lower() == msg_type and int(entry.get("number", -1)) == number:
                    ch_cfg = entry.get("channel", "all")
                    if ch_cfg in (0, "0", "all", channel, str(channel)):
                        try:
                            return int(ctrl_id.replace("drum_pad_", ""))
                        except Exception:
                            pass
        if channel == 10 and msg_type == "note":
            default_ch10_map = {36: 0, 40: 0, 37: 1, 38: 1, 41: 1, 39: 2, 42: 2, 43: 3, 46: 3, 49: 3}
            return default_ch10_map.get(number, -1)
        return -1

    def _is_mapped_trigger_note(self, note: int, channel: int) -> bool:
        with self._lock:
            for entry in self.mappings.values():
                if not isinstance(entry, dict):
                    continue
                if str(entry.get("type", "")).lower() == "note" and int(entry.get("number", -1)) == note:
                    ch_cfg = entry.get("channel", 0)
                    if ch_cfg in (0, "0", "all", channel, str(channel)):
                        return True
        return False

    def _on_midi_in_callback(self, event: Tuple[List[int], float], data: str = "hw") -> None:
        message, _ = event
        if not message:
            return

        status = message[0]

        if status == 0xF0:
            if len(message) >= 6 and message[1] == 0x7F and message[3] == 0x06:
                mmc_cmd = message[4]
                cc_num = 113 + (mmc_cmd % 12)
                self._emit_event(
                    {
                        "event": "midi_in",
                        "source": data,
                        "raw": [0xB0, cc_num, 127],
                        "type": "cc",
                        "channel": 1,
                        "number": cc_num,
                        "value": 127,
                    }
                )
            return

        cmd = status & 0xF0
        channel = (status & 0x0F) + 1
        d1 = message[1] if len(message) > 1 else 0
        d2 = message[2] if len(message) > 2 else 0

        dispatched_drum = -1
        dispatched_drum_off = False
        pad_count = int(getattr(self.audio, "drum_pad_count", 4))
        if cmd == 0x90 and d2 > 0:
            d_idx = self._find_mapped_drum_pad("note", d1, channel)
            if 0 <= d_idx < pad_count and d_idx < 16:
                self.audio.trigger_drum_pad(d_idx, d2)
                dispatched_drum = d_idx
        elif cmd == 0x80 or (cmd == 0x90 and d2 == 0):
            d_off = self._find_mapped_drum_pad("note", d1, channel)
            if 0 <= d_off < pad_count and d_off < len(self.audio.drum_pads):
                if int(self.audio.drum_pads[d_off].get("trigger_mode", 0)) == 2:
                    self.audio.stop_drum_pad(d_off)
                dispatched_drum_off = True

        any_ch10_synth = any(
            int(c) == 10
            for idx, c in enumerate(self.zone_state.get("channels", []))
            if idx < int(self.zone_state.get("zone_count", 4))
        )
        if channel != 10 or any_ch10_synth:
            if cmd == 0x90:
                if dispatched_drum < 0 and not dispatched_drum_off and not self._is_mapped_trigger_note(d1, channel):
                    if d2 > 0:
                        self.audio.note_on(d1, d2, channel=channel)
                    else:
                        self.audio.note_off(d1, channel=channel)
            elif cmd == 0x80:
                if dispatched_drum < 0 and not dispatched_drum_off and not self._is_mapped_trigger_note(d1, channel):
                    self.audio.note_off(d1, channel=channel)
            elif cmd == 0xE0:
                bend = (d2 << 7) | d1
                self.audio.pitch_bend(bend, channel=channel)
            elif cmd == 0xB0 and d1 in (1, 11, 64, 66, 67):
                self.audio.send_performance_cc(d1, d2, channel=channel)
            elif cmd == 0xB0 and d1 == 121:
                self.audio.send_performance_cc(11, 127, channel=channel)
                self.audio.send_performance_cc(64, 0, channel=channel)
                self.audio.send_performance_cc(1, 0, channel=channel)

        msg_type = "other"
        if cmd == 0xB0:
            msg_type = "cc"
        elif cmd == 0xC0:
            msg_type = "pc"
        elif cmd == 0x90 and d2 > 0:
            msg_type = "note"
        elif cmd == 0x80 or (cmd == 0x90 and d2 == 0):
            msg_type = "note_off"
        elif cmd == 0xE0:
            msg_type = "pitchbend"

        ev_payload = {
            "event": "midi_in",
            "source": data,
            "raw": message,
            "type": msg_type,
            "channel": channel,
            "number": d1,
            "value": d2,
        }
        if dispatched_drum >= 0:
            ev_payload["dispatched_drum_pad"] = dispatched_drum
        self._emit_event(ev_payload)

    def _emit_event(self, payload: dict) -> None:
        if self.event_callback is not None:
            try:
                self.event_callback(payload)
            except Exception:
                pass

    def _check_hotplug_once(self, force_audio: bool = False) -> None:
        audio_changed, route_st = self.audio.refresh_audio_devices_if_changed(force=force_audio)
        if audio_changed and route_st:
            self._emit_event({"event": "audio_route_status", **route_st})
            self._emit_event({"event": "numa_status", **self.get_engine_status()})

        hw_ports = self.list_input_ports()
        active_names = [p["name"] for p in hw_ports]
        active_set = set(active_names)
        opened_set = set(self._opened_hw_names)
        missing_opened = [n for n in self._opened_hw_names if n not in active_set]
        if missing_opened:
            self.audio.release_held_notes()

        if self.selected_input_port == "virtual-p61x":
            return

        if self.selected_input_port == "auto":
            open_cnt = (
                self.hw_in.open_port_count()
                if hasattr(self.hw_in, "open_port_count")
                else ((1 if self.hw_in.is_port_open() else 0) + len(self._extra_hw_ins))
            )
            if missing_opened or active_set != opened_set or (len(active_names) > 0 and open_cnt != min(8, len(active_names))):
                if hw_ports:
                    time.sleep(0.25)
                    if self._running and self.list_input_ports():
                        self.auto_connect_input()
                elif not self.connected_input_name.startswith("Virtual"):
                    with self._lock:
                        self._close_all_hw_inputs()
                        self.connected_input_name = "Virtual / Teclado 61 Teclas"
                    self._emit_port_status(reason="disconnected")
            return

        port_closed = False
        try:
            port_closed = len(hw_ports) > 0 and not self.hw_in.is_port_open()
        except Exception:
            port_closed = True
        if port_closed or missing_opened or (self._opened_hw_names and self._opened_hw_names[0] not in active_set):
            if hw_ports:
                time.sleep(0.25)
                if self._running and self.list_input_ports():
                    self.auto_connect_input()
            elif not self.connected_input_name.startswith("Virtual"):
                with self._lock:
                    self._close_all_hw_inputs()
                    self.connected_input_name = "Virtual / Teclado 61 Teclas"
                self._emit_port_status(reason="disconnected")

    def export_backup_zip(self, zip_path: str) -> dict:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        allowed_roots = {
            "standalone_presets.json",
            "ui_mappings.json",
            "midi_mappings.json",
            "favorites.json",
            "drum_pads_state.json",
            "controller_state.json",
            "audio_config.json",
            "custom_catalog.json",
            "user_timbres.json",
            "drum_kits.json",
        }
        count = 0
        with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            manifest = {
                "app": "P61x Console",
                "format": 1,
                "platform": sys.platform,
                "timestamp": int(time.time() * 1000),
            }
            zf.writestr("p61x_backup_manifest.json", json.dumps(manifest, indent=2, ensure_ascii=False))
            for root, _, files in os.walk(CONFIG_DIR):
                for fname in sorted(files):
                    if not fname.lower().endswith(".json"):
                        continue
                    full_path = os.path.join(root, fname)
                    rel = os.path.relpath(full_path, CONFIG_DIR).replace("\\", "/")
                    if rel in allowed_roots or rel.startswith("controller_profiles/"):
                        if os.path.getsize(full_path) <= 16 * 1024 * 1024:
                            zf.write(full_path, arcname=f"config/{rel}")
                            count += 1
        return {
            "ok": True,
            "action": "export",
            "count": count,
            "path": zip_path,
            "message": f"Backup salvo em 1 arquivo .zip ({count} arquivo(s) portátil PC/Mac/Android).",
        }

    def import_backup_zip(self, zip_path: str) -> dict:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        allowed_roots = {
            "standalone_presets.json",
            "ui_mappings.json",
            "midi_mappings.json",
            "favorites.json",
            "drum_pads_state.json",
            "controller_state.json",
            "audio_config.json",
            "custom_catalog.json",
            "user_timbres.json",
            "drum_kits.json",
            "app_state.json",
        }
        imported = 0
        cfg_root_real = os.path.realpath(CONFIG_DIR) + os.sep
        prev_audio_cfg = None
        audio_cfg_path = os.path.join(CONFIG_DIR, "audio_config.json")
        if os.path.isfile(audio_cfg_path):
            try:
                with open(audio_cfg_path, "r", encoding="utf-8") as af:
                    prev_audio_cfg = json.load(af)
            except Exception:
                prev_audio_cfg = None

        with zipfile.ZipFile(zip_path, "r") as zf:
            for info in zf.infolist():
                if info.is_dir() or info.file_size > 16 * 1024 * 1024:
                    continue
                name = info.filename.replace("\\", "/").lstrip("./")
                if name == "p61x_backup_manifest.json":
                    continue
                if name.startswith("config/"):
                    name = name[len("config/"):]
                if not name or ".." in name or name.startswith("/") or not name.lower().endswith(".json"):
                    continue
                is_profile = name.startswith("controller_profiles/") and "/" not in name[len("controller_profiles/"):]
                if name not in allowed_roots and not is_profile:
                    continue
                raw = zf.read(info.filename)
                parsed = json.loads(raw.decode("utf-8"))
                out_path = os.path.join(CONFIG_DIR, name)
                if not os.path.realpath(out_path).startswith(cfg_root_real):
                    continue
                os.makedirs(os.path.dirname(out_path), exist_ok=True)
                if name == "audio_config.json" and isinstance(parsed, dict) and isinstance(prev_audio_cfg, dict):
                    parsed["output_device"] = prev_audio_cfg.get("output_device", "default")
                    parsed["block_size"] = prev_audio_cfg.get("block_size", 256)
                    parsed["low_latency_mode"] = prev_audio_cfg.get("low_latency_mode", 0)
                if name == "app_state.json" and isinstance(parsed, dict):
                    # Sync cross-platform fields imported from Android backup
                    if "max_zones" in parsed:
                        mz_raw = int(parsed.get("max_zones", self.audio.max_zones))
                        self.audio.max_zones = 4 if mz_raw <= 4 else (6 if mz_raw <= 6 else 8)
                    if "patch_remain" in parsed:
                        self.audio.patch_remain = bool(parsed.get("patch_remain", True))
                    if "active_controller_profile" in parsed:
                        self.active_controller_profile = str(parsed.get("active_controller_profile", ""))
                    if "ui_theme" in parsed and parsed["ui_theme"] in ("modern", "retro", "studio", "midnight"):
                        self.ui_theme = parsed["ui_theme"]
                    self.audio.master_fx.update(
                        {
                            k: float(parsed[k])
                            for k in ("rev_room", "rev_damp", "rev_level", "dly_feedback", "dly_level")
                            if k in parsed
                        }
                    )
                    self.audio._save_audio_config()
                    self._save_controller_state()
                    imported += 1
                    continue
                with open(out_path, "w", encoding="utf-8") as out_f:
                    json.dump(parsed, out_f, indent=2, ensure_ascii=False)
                imported += 1

        if imported == 0:
            return {"ok": False, "action": "import", "message": "Nenhum arquivo válido encontrado no backup .zip."}

        ensure_default_configs()
        with self._lock:
            self._load_controller_state()
            self.catalog.reload()
            self.banks = load_all_standalone_banks(self.catalog)
            if self.current_bank_name not in self.banks:
                self.current_bank_name = next(iter(self.banks))
                self.current_preset_index = 0
            self.mappings = self._load_mappings()
            self.ui_mappings = self._load_ui_mappings()
            self.audio.reload_config_after_backup()
            self.audio._init_drum_pads_metadata()
            self.audio._upgrade_drum_pads_to_16()
            preset = self.get_current_preset()
            self._apply_preset_dict_to_zone_state(preset)
        seq = self.audio.bump_preset_generation()
        self.audio.apply_preset(copy.deepcopy(preset), target_seq=seq)
        return {
            "ok": True,
            "action": "import",
            "count": imported,
            "message": f"Backup restaurado ({imported} arquivo(s)). Presets, perfis MIDI e favoritos atualizados!",
        }

    def _watchdog_loop(self) -> None:
        while self._running:
            time.sleep(1.0)
            try:
                self.audio.check_stream_health()
                self._check_hotplug_once(force_audio=False)
            except Exception:
                pass

    def shutdown(self) -> None:
        self._running = False
        try:
            self._close_all_hw_inputs()
            self.virtual_in.close_port()
            self.virtual_out.close_port()
        except Exception:
            pass
        try:
            self.audio.shutdown()
        except Exception:
            pass
