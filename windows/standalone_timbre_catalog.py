#!/usr/bin/env python3
"""
P61x Console (Windows, macOS & Linux Standalone) - Timbre Catalog, Preset Banks & Modular SoundPack Manager
(standalone_timbre_catalog.py — v1.4.2)

Features:
1. 93-Timbre Catalog (deduplicated Numa/Nord/SynthBass + Audio Evolution SoundFont timbres) from mobile_catalog.json
2. Automatic scanning of local/custom .sf2 and .numares files (soundbank/, cache/sf2_decoded/, soundfonts/, Libraries/)
3. On-demand Modular SoundPack Manager (18 packs in soundpacks.json: GitHub Release .zip packs + Google Drive direct .sf2 packs)
4. Automatic migration of Worship Immersion (Preset #0, Zona 4) to Nord Red Ambient Pad
5. Favorites persistence (config/favorites.json) and user preset overrides (config/standalone_presets.json)
"""

from __future__ import annotations

import copy
import glob
import hashlib
import json
import os
import re
import shutil
import struct
import sys
import threading
import urllib.request
import zipfile
from typing import Callable, Dict, List, Optional, Tuple

import numpy as np

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
PARENT_DIR = os.path.dirname(BASE_DIR)


def _is_dir_writable(path: str) -> bool:
    try:
        os.makedirs(path, exist_ok=True)
        probe = os.path.join(path, f".p61x_write_probe_{os.getpid()}")
        with open(probe, "w", encoding="utf-8") as f:
            f.write("ok")
        os.remove(probe)
        return True
    except Exception:
        return False


BASE_WRITABLE = (
    (not BASE_DIR.startswith("/opt/"))
    and (not BASE_DIR.startswith("/Applications/"))
    and (".app/Contents/" not in BASE_DIR.replace("\\", "/"))
    and _is_dir_writable(BASE_DIR)
)
_BASE_WRITABLE = BASE_WRITABLE

if BASE_WRITABLE:
    CONFIG_DIR = os.path.join(BASE_DIR, "config")
    CACHE_SF2_DIR = os.path.join(BASE_DIR, "cache", "sf2_decoded")
    SOUNDBANK_DIR = os.path.join(BASE_DIR, "soundbank")
    LOCAL_SOUNDFONTS_DIR = os.path.join(BASE_DIR, "soundfonts")
else:
    if sys.platform == "win32":
        CONFIG_DIR = os.path.expanduser("~/AppData/Roaming/P61xConsole")
        CACHE_SF2_DIR = os.path.expanduser("~/AppData/Local/P61xConsole/sf2_decoded")
        SOUNDBANK_DIR = os.path.expanduser("~/AppData/Local/P61xConsole/soundbank")
        LOCAL_SOUNDFONTS_DIR = os.path.expanduser("~/AppData/Local/P61xConsole/soundfonts")
    elif sys.platform == "darwin":
        CONFIG_DIR = os.path.expanduser("~/Library/Application Support/P61xConsole")
        CACHE_SF2_DIR = os.path.expanduser("~/Library/Caches/P61xConsole/sf2_decoded")
        SOUNDBANK_DIR = os.path.expanduser("~/Library/Application Support/P61xConsole/soundbank")
        LOCAL_SOUNDFONTS_DIR = os.path.expanduser("~/Library/Application Support/P61xConsole/soundfonts")
    else:
        CONFIG_DIR = os.path.expanduser("~/.config/P61xConsole")
        CACHE_SF2_DIR = os.path.expanduser("~/.cache/P61xConsole/sf2_decoded")
        SOUNDBANK_DIR = os.path.expanduser("~/.local/share/P61xConsole/soundbank")
        LOCAL_SOUNDFONTS_DIR = os.path.expanduser("~/.local/share/P61xConsole/soundfonts")

BUNDLED_CONFIG_DIR = os.path.join(BASE_DIR, "config")
BUNDLED_SOUNDBANK_DIR = os.path.join(BASE_DIR, "soundbank")
BUNDLED_SOUNDFONTS_DIR = os.path.join(BASE_DIR, "soundfonts")


def ensure_default_configs() -> None:
    """Seeds default config files into CONFIG_DIR only when missing, preserving user data on updates."""
    if os.path.abspath(CONFIG_DIR) == os.path.abspath(BUNDLED_CONFIG_DIR):
        return
    if not os.path.isdir(BUNDLED_CONFIG_DIR):
        return
    try:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        for root, _, files in os.walk(BUNDLED_CONFIG_DIR):
            rel_dir = os.path.relpath(root, BUNDLED_CONFIG_DIR)
            dst_dir = CONFIG_DIR if rel_dir == "." else os.path.join(CONFIG_DIR, rel_dir)
            os.makedirs(dst_dir, exist_ok=True)
            for fname in files:
                dst_path = os.path.join(dst_dir, fname)
                if not os.path.exists(dst_path):
                    shutil.copy2(os.path.join(root, fname), dst_path)
    except Exception as e:
        print(f"[TimbreCatalog] Aviso ao inicializar config padrao: {e}")


ensure_default_configs()
_LOCAL_MC = os.path.join(BASE_DIR, "mobile_catalog.json")
MOBILE_CATALOG_FILE = _LOCAL_MC if os.path.isfile(_LOCAL_MC) else os.path.join(PARENT_DIR, "android", "mobile_catalog.json")
_LOCAL_SP = os.path.join(BASE_DIR, "soundpacks.json")
SOUNDPACKS_MANIFEST_FILE = _LOCAL_SP if os.path.isfile(_LOCAL_SP) else os.path.join(PARENT_DIR, "soundpacks.json")
STANDALONE_PRESETS_FILE = os.path.join(CONFIG_DIR, "standalone_presets.json")
FAVORITES_FILE = os.path.join(CONFIG_DIR, "favorites.json")
MIGRATION_STATE_FILE = os.path.join(CONFIG_DIR, "migration_state.json")
USER_TIMBRES_FILE = os.path.join(CONFIG_DIR, "user_timbres.json")
USER_TIMBRES_DIR = os.path.join(os.path.dirname(LOCAL_SOUNDFONTS_DIR), "user_timbres")
import time  # noqa: E402

_POSSIBLE_NUMA_LIBS = [
    os.path.join(BASE_DIR, "Libraries"),
    os.path.join(PARENT_DIR, "Libraries"),
    os.path.expanduser("~/.config/Studiologic/Numa Player/Libraries"),
    os.path.expanduser("~/AppData/Roaming/Studiologic/Numa Player/Libraries"),
    os.path.expanduser("~/Library/Application Support/Studiologic/Numa Player/Libraries"),
    "/Library/Application Support/Studiologic/Numa Player/Libraries",
    r"C:\ProgramData\Studiologic\Numa Player\Libraries",
]
NUMA_LIBRARIES_ROOT = next(
    (p for p in _POSSIBLE_NUMA_LIBS if os.path.isdir(p)),
    _POSSIBLE_NUMA_LIBS[0],
)

LIVE_RIG_BANK_NAME = "0 - Live Rig"
MAX_ZONES = 8


def _pad_list(seq, length: int, default_val):
    lst = list(seq) if isinstance(seq, (list, tuple)) else []
    if len(lst) < length:
        if callable(default_val):
            lst.extend(default_val() for _ in range(length - len(lst)))
        else:
            lst.extend([default_val] * (length - len(lst)))
    return lst[:length]

CATEGORY_LABELS: Dict[str, str] = {
    "1 - A_PIANO": "Acoustic Pianos",
    "2 - E_PIANO": "Electric Pianos",
    "3 - KEYS_MALLETS": "Keys & Mallets",
    "4 - STRINGS_PADS": "Strings & Pads",
    "5 - ORGANS": "Tonewheel & Pipe Organs",
    "6 - SYNTH_BASS": "Synth Bass & Sub",
    "SF2": "Nord, Steinway & Custom SF2",
}


def parse_sf2_phdr_from_bytes(tail_bytes: bytes) -> List[Tuple[int, int, str]]:
    """Extracts (bank, program, preset_name) tuples from an SF2 phdr chunk."""
    idx = tail_bytes.find(b"phdr")
    if idx < 0:
        return [(0, 0, "Default")]
    try:
        size = struct.unpack("<I", tail_bytes[idx + 4 : idx + 8])[0]
        data = tail_bytes[idx + 8 : idx + 8 + size]
        presets: List[Tuple[int, int, str]] = []
        for off in range(0, len(data) - 38, 38):
            name, preset, bank = struct.unpack("<20sHH", data[off : off + 24])
            name_s = name.split(b"\x00")[0].decode("latin1", errors="replace").strip()
            if name_s and name_s != "EOP":
                presets.append((int(bank), int(preset), name_s))
        return presets if presets else [(0, 0, "Default")]
    except Exception:
        return [(0, 0, "Default")]


def parse_sf2_file_presets(sf2_path: str, is_numares_xor: bool = False) -> List[Tuple[int, int, str]]:
    """Reads the last 512 KB of an .sf2 or .numares file to inspect presets fast."""
    if not os.path.isfile(sf2_path):
        return [(0, 0, "Default")]
    try:
        fsize = os.path.getsize(sf2_path)
        read_len = min(fsize, 524288)
        with open(sf2_path, "rb") as f:
            f.seek(fsize - read_len)
            tail = f.read(read_len)
        if is_numares_xor:
            tail = (np.frombuffer(tail, dtype=np.uint8) ^ 0x5A).tobytes()
        return parse_sf2_phdr_from_bytes(tail)
    except Exception:
        return [(0, 0, "Default")]


def ensure_decoded_numares_sf2(numares_path: str, out_filename: Optional[str] = None) -> Optional[str]:
    """
    Decodes a Numa Player .numares file (XOR 0x5A obfuscated SF2) into cache/sf2_decoded/
    if not already cached, returning the absolute path to the standard .sf2 file.
    """
    if not os.path.isfile(numares_path):
        return None
    os.makedirs(CACHE_SF2_DIR, exist_ok=True)
    if not out_filename:
        out_filename = os.path.splitext(os.path.basename(numares_path))[0] + ".sf2"
    out_sf2 = os.path.join(CACHE_SF2_DIR, out_filename)

    src_size = os.path.getsize(numares_path)
    if os.path.isfile(out_sf2) and os.path.getsize(out_sf2) == src_size:
        return out_sf2

    try:
        with open(numares_path, "rb") as f:
            head = f.read(4)
        if head == b"RIFF":
            return numares_path
        arr = np.fromfile(numares_path, dtype=np.uint8)
        arr ^= 0x5A
        tmp_out = out_sf2 + ".tmp"
        arr.tofile(tmp_out)
        os.replace(tmp_out, out_sf2)
        return out_sf2
    except Exception as e:
        print(f"[TimbreCatalog] Erro ao decodificar {numares_path}: {e}")
        return None


class TimbreCatalog:
    """
    Central catalog of all 98+ Numa, Nord, Audio Evolution & Custom SoundFont Timbres.
    """

    def __init__(self) -> None:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        os.makedirs(CACHE_SF2_DIR, exist_ok=True)
        os.makedirs(SOUNDBANK_DIR, exist_ok=True)
        os.makedirs(LOCAL_SOUNDFONTS_DIR, exist_ok=True)
        self.timbres_by_id: Dict[str, dict] = {}
        self.timbres_list: List[dict] = []
        self.aliases: Dict[str, str] = {}
        self.catalog_banks: Dict[str, List[dict]] = {}
        self.favorites: List[str] = self._load_favorites()
        self._build_catalog()

    def _load_favorites(self) -> List[str]:
        if os.path.isfile(FAVORITES_FILE):
            try:
                with open(FAVORITES_FILE, "r", encoding="utf-8") as f:
                    data = json.load(f)
                if isinstance(data, list):
                    return [str(x) for x in data]
            except Exception:
                pass
        return []

    def toggle_favorite(self, lib_id: str) -> List[str]:
        lid = str(lib_id or "").strip()
        if not lid:
            return self.favorites
        if lid in self.favorites:
            self.favorites.remove(lid)
        else:
            self.favorites.append(lid)
        try:
            with open(FAVORITES_FILE, "w", encoding="utf-8") as f:
                json.dump(self.favorites, f, indent=2, ensure_ascii=False)
        except Exception:
            pass
        return list(self.favorites)

    def _build_catalog(self) -> None:
        self.timbres_by_id.clear()
        self.timbres_list.clear()
        self.aliases.clear()

        # 1. Load primary 98-timbre catalog from mobile_catalog.json
        if os.path.isfile(MOBILE_CATALOG_FILE):
            try:
                with open(MOBILE_CATALOG_FILE, "r", encoding="utf-8") as f:
                    mcat = json.load(f)
                self.aliases = dict(mcat.get("aliases", {}))
                self.catalog_banks = copy.deepcopy(mcat.get("banks", {}))
                for item in mcat.get("timbre_catalog", []):
                    entry = dict(item)
                    lid = entry["lib_id"]
                    self.timbres_by_id[lid] = entry
                    self.timbres_list.append(entry)
            except Exception as e:
                print(f"[TimbreCatalog] Erro ao ler mobile_catalog.json: {e}")

        # 2. Scan custom .sf2 files in soundfonts/ and user SoundFont folders
        extra_sf2_dirs = [
            LOCAL_SOUNDFONTS_DIR,
            BUNDLED_SOUNDFONTS_DIR,
            os.path.join(NUMA_LIBRARIES_ROOT, "SF2"),
            os.path.expanduser("~/Músicas/Soundfonts"),
            os.path.expanduser("~/Music/Soundfonts"),
            os.path.expanduser("~/Documentos/Soundfonts"),
            os.path.expanduser("~/Documents/Soundfonts"),
        ]
        known_files = {
            os.path.basename(t.get("asset_file", "")) for t in self.timbres_list if t.get("asset_file")
        }
        for sdir in extra_sf2_dirs:
            if not os.path.isdir(sdir):
                continue
            for sf2_path in sorted(glob.glob(os.path.join(sdir, "*.sf2"))):
                fname = os.path.basename(sf2_path)
                if fname in known_files:
                    continue
                known_files.add(fname)
                presets = parse_sf2_file_presets(sf2_path, is_numares_xor=False)
                is_bass = "bass" in fname.lower()
                for bank, prog, p_name in presets:
                    lib_id = f"{fname}/{p_name}"
                    if lib_id in self.timbres_by_id:
                        continue
                    stem_clean = os.path.splitext(fname)[0]
                    cat_key = "6 - SYNTH_BASS" if (is_bass or "bass" in p_name.lower()) else "SF2"
                    entry = {
                        "lib_id": lib_id,
                        "category_key": cat_key,
                        "category_name": CATEGORY_LABELS.get(cat_key, "Custom SF2"),
                        "zone_title": "Synth Bass" if cat_key == "6 - SYNTH_BASS" else stem_clean,
                        "model_name": p_name if p_name.lower() not in stem_clean.lower() else stem_clean,
                        "internal_preset": p_name,
                        "asset_file": f"soundfonts/{fname}",
                        "source_path": sf2_path,
                        "image_path": "../soundimages/INSTR_SYNTH.png",
                        "is_numares": False,
                        "bank": bank,
                        "prog": prog,
                    }
                    self.timbres_by_id[lib_id] = entry
                    self.timbres_list.append(entry)

    def reload(self) -> List[dict]:
        self._build_catalog()
        return self.get_catalog_for_ui()

    @staticmethod
    def _candidate_filenames(fname: str) -> List[str]:
        if not fname:
            return []
        names = [fname]
        low = fname.lower()
        stem = os.path.splitext(fname)[0]
        if low.endswith(".numares"):
            alt = stem + ".sf2"
            if alt not in names:
                names.append(alt)
        elif low.endswith(".sf2"):
            alt = stem + ".numares"
            if alt not in names:
                names.append(alt)
        return names

    def _locate_asset_on_disk(self, entry: dict) -> Optional[str]:
        """Finds or decodes the .sf2 file on disk for a catalog entry."""
        if entry.get("source_path") and os.path.isfile(entry["source_path"]):
            src_p = entry["source_path"]
            if src_p.lower().endswith(".numares") or entry.get("is_numares"):
                return ensure_decoded_numares_sf2(src_p)
            return src_p

        asset_rel = entry.get("asset_file", "")
        fname = os.path.basename(asset_rel) if asset_rel else ""
        if not fname:
            return None

        cand_names = self._candidate_filenames(fname)

        # 1. Check cache/sf2_decoded/ (direct .sf2 downloads or decoded .numares)
        for cand_fn in cand_names:
            cand_cache = os.path.join(CACHE_SF2_DIR, cand_fn)
            if os.path.isfile(cand_cache) and os.path.getsize(cand_cache) > 1024:
                if cand_fn.lower().endswith(".numares"):
                    return ensure_decoded_numares_sf2(cand_cache)
                return cand_cache

        # 2. Check soundbank/ (downloaded .sf2 zip extracts or bundled .numares; writable dir first)
        for sb_dir in (SOUNDBANK_DIR, BUNDLED_SOUNDBANK_DIR):
            for cand_fn in cand_names:
                cand_sb = os.path.join(sb_dir, cand_fn)
                if os.path.isfile(cand_sb) and os.path.getsize(cand_sb) > 1024:
                    if cand_fn.lower().endswith(".numares"):
                        return ensure_decoded_numares_sf2(cand_sb)
                    return cand_sb

        # 3. Check soundfonts/
        for sf_dir in (LOCAL_SOUNDFONTS_DIR, BUNDLED_SOUNDFONTS_DIR):
            for cand_fn in cand_names:
                cand_sf = os.path.join(sf_dir, cand_fn)
                if os.path.isfile(cand_sf) and os.path.getsize(cand_sf) > 1024:
                    if cand_fn.lower().endswith(".numares"):
                        return ensure_decoded_numares_sf2(cand_sf)
                    return cand_sf

        # 4. Check Numa Player Libraries on system if installed
        cat_key = entry.get("category_key", "")
        lib_id = entry.get("lib_id", "")
        if "/" in lib_id and os.path.isdir(NUMA_LIBRARIES_ROOT):
            sound_stem = lib_id.split("/", 1)[1]
            cand_numa = os.path.join(NUMA_LIBRARIES_ROOT, f"{cat_key}.numalib", "sounds", f"{sound_stem}.numares")
            if os.path.isfile(cand_numa):
                return ensure_decoded_numares_sf2(cand_numa)
            cand_numa_sf2 = os.path.join(NUMA_LIBRARIES_ROOT, "SF2", fname)
            if os.path.isfile(cand_numa_sf2):
                return cand_numa_sf2

        return None

    def is_timbre_installed(self, entry: dict) -> bool:
        return self._locate_asset_on_disk(entry) is not None

    def resolve_timbre(self, lib_id: str) -> Optional[dict]:
        """
        Resolves lib_id to a ready-to-load SF2 file path on disk plus (bank, prog, model_name).
        Prefers an exact installed catalog entry over legacy aliases (which act as fallback when uninstalled).
        """
        # Resolve direct local or bundled assets before checking aliases
        self._sync_user_timbres_into_catalog()
        direct_entry = self.timbres_by_id.get(lib_id)
        if direct_entry is not None:
            sf2_path = self._locate_asset_on_disk(direct_entry)
            if sf2_path and os.path.isfile(sf2_path):
                res = dict(direct_entry)
                res["sf2_path"] = sf2_path
                return res

        alias_id = self.aliases.get(lib_id)
        entry = self.timbres_by_id.get(alias_id) if alias_id else direct_entry

        if entry is None:
            prefix = lib_id.split("/")[0].lower()
            suffix = lib_id.split("/")[-1].lower()
            for k, v in self.timbres_by_id.items():
                kl = k.lower()
                if suffix in kl or prefix in kl:
                    entry = v
                    break

        if entry is not None:
            sf2_path = self._locate_asset_on_disk(entry)
            if sf2_path and os.path.isfile(sf2_path):
                res = dict(direct_entry if direct_entry else entry)
                res["sf2_path"] = sf2_path
                res["bank"] = entry["bank"]
                res["prog"] = entry["prog"]
                return res

        # Graceful fallback to bundled core timbre of matching category while pack downloads
        cat_key = entry.get("category_key", "") if entry else ""
        fallback_map = {
            "1 - A_PIANO": "1 - A_PIANO/1 - Model D 1983",
            "2 - E_PIANO": "2 - E_PIANO/1 - EP-Mark I",
            "4 - STRINGS_PADS": "4 - STRINGS_PADS/5 - SynthPad2",
            "5 - ORGANS": "5 - ORGANS/1 - PURE B3",
        }
        fb_id = fallback_map.get(cat_key, "1 - A_PIANO/1 - Model D 1983")
        fb_entry = self.timbres_by_id.get(fb_id)
        if fb_entry:
            sf2_path = self._locate_asset_on_disk(fb_entry)
            if sf2_path and os.path.isfile(sf2_path):
                res = dict(entry if entry else fb_entry)
                res["sf2_path"] = sf2_path
                res["bank"] = fb_entry["bank"]
                res["prog"] = fb_entry["prog"]
                return res

        return None

    # -------------------------------------------------------------------------
    # User Timbres Library (SFZ / SF2 / ZIP / WAV-FLAC-OGG)
    # -------------------------------------------------------------------------
    @staticmethod
    def _clean_timbre_slug(name: str) -> str:
        import re as _re
        slug = _re.sub(r"[^A-Za-z0-9_.-]+", "_", str(name or "").strip()).strip("_")
        return slug or "timbre"

    @staticmethod
    def _detect_source_format(path: str) -> str:
        ext = os.path.splitext(str(path or "").lower())[1]
        if ext == ".sfz":
            return "sfz"
        if ext == ".sf2":
            return "sf2"
        if ext in (".wav", ".flac", ".ogg"):
            return "audio"
        return "sf2"

    def _load_user_timbres_raw(self) -> List[dict]:
        if not os.path.isfile(USER_TIMBRES_FILE):
            return []
        try:
            with open(USER_TIMBRES_FILE, "r", encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, dict) and isinstance(data.get("items"), list):
                return [x for x in data["items"] if isinstance(x, dict)]
            if isinstance(data, list):
                return [x for x in data if isinstance(x, dict)]
        except Exception as e:
            print(f"[TimbreCatalog] Erro ao ler user_timbres.json: {e}")
        return []

    def _save_user_timbres_raw(self, items: List[dict]) -> None:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(USER_TIMBRES_FILE, "w", encoding="utf-8") as f:
            json.dump({"items": items}, f, indent=2, ensure_ascii=False)

    def _sync_user_timbres_into_catalog(self) -> None:
        user_items = self._load_user_timbres_raw()
        self.timbres_list = [t for t in self.timbres_list if not t.get("is_user_timbre")]
        for k in list(self.timbres_by_id.keys()):
            if self.timbres_by_id[k].get("is_user_timbre"):
                del self.timbres_by_id[k]

        user_cat_labels = {
            **CATEGORY_LABELS,
            "9 - USER_SFZ": "SFZ / Meus Timbres",
        }
        for u in user_items:
            lid = str(u.get("lib_id") or "").strip()
            src = str(u.get("source_path") or "").strip()
            if not lid or not src or not os.path.isfile(src):
                continue
            ckey = str(u.get("category_key") or "9 - USER_SFZ")
            cname = str(u.get("category_name") or user_cat_labels.get(ckey, "SFZ / Meus Timbres"))
            fmt = str(u.get("source_format") or self._detect_source_format(src))
            trim_db = max(-12.0, min(12.0, float(u.get("trim_db", 0.0) or 0.0)))
            img = "../soundimages/INSTR_GRAND_PIANO_2.png"
            if fmt == "sfz":
                img = "../soundimages/INSTR_PAD_1.png"
            elif fmt == "audio":
                img = "../soundimages/INSTR_E_PIANO.png"
            entry = {
                "lib_id": lid,
                "category_key": ckey,
                "category_name": cname,
                "zone_title": str(u.get("zone_title") or cname.upper()),
                "model_name": str(u.get("model_name") or os.path.splitext(os.path.basename(src))[0]),
                "image_path": str(u.get("image_path") or img),
                "is_numares": False,
                "is_user_timbre": True,
                "source_format": fmt,
                "source_path": src,
                "trim_db": trim_db,
                "size_bytes": int(u.get("size_bytes") or os.path.getsize(src)),
                "bank": int(u.get("bank", 0)),
                "prog": int(u.get("prog", 0)),
            }
            self.timbres_by_id[lid] = entry
            self.timbres_list.append(entry)

    def _register_user_timbre_file(
        self,
        items: List[dict],
        src_path: str,
        display_name: Optional[str] = None,
        category_key: str = "9 - USER_SFZ",
        copy_single_file: bool = False,
    ) -> dict:
        os.makedirs(USER_TIMBRES_DIR, exist_ok=True)
        abs_src = os.path.abspath(src_path)
        ext = os.path.splitext(abs_src)[1].lower()
        fmt = self._detect_source_format(abs_src)

        target_path = abs_src
        if copy_single_file and ext in (".sf2", ".wav", ".flac", ".ogg"):
            dest_name = os.path.basename(abs_src)
            cand = os.path.join(USER_TIMBRES_DIR, dest_name)
            if os.path.abspath(cand) != abs_src:
                shutil.copy2(abs_src, cand)
            target_path = cand

        for existing in items:
            if os.path.abspath(str(existing.get("source_path") or "")) == os.path.abspath(target_path):
                return existing

        raw_name = (display_name or os.path.splitext(os.path.basename(target_path))[0]).replace("_", " ").strip()
        if not raw_name:
            raw_name = "User Timbre"
        parent_tag = os.path.basename(os.path.dirname(target_path))
        if fmt == "sfz" and parent_tag and parent_tag.lower() not in ("user_timbres", "p61x_biblioteca_sfz", "sfz"):
            model_name = f"{raw_name} ({parent_tag})" if raw_name.lower() not in parent_tag.lower() else raw_name
        else:
            model_name = raw_name

        base_slug = self._clean_timbre_slug(model_name)
        ckey = category_key if category_key in (*CATEGORY_LABELS.keys(), "9 - USER_SFZ") else "9 - USER_SFZ"
        existing_ids = {x.get("lib_id") for x in items} | set(self.timbres_by_id.keys())
        lid = f"{ckey}/{base_slug}"
        n = 2
        while lid in existing_ids:
            lid = f"{ckey}/{base_slug}_{n}"
            n += 1

        bank, prog = 0, 0
        if fmt == "sf2":
            presets = parse_sf2_file_presets(target_path, False)
            if presets:
                bank, prog, _ = presets[0]

        size_bytes = os.path.getsize(target_path) if os.path.isfile(target_path) else 0
        if fmt == "sfz":
            # Include parent folder audio files in approximate footprint (capped quickly)
            pdir = os.path.dirname(target_path)
            total_b = 0
            cnt = 0
            for root_d, _, fnames in os.walk(pdir):
                for fn in fnames:
                    if fn.lower().endswith((".wav", ".flac", ".ogg", ".sfz")):
                        try:
                            total_b += os.path.getsize(os.path.join(root_d, fn))
                        except Exception:
                            pass
                        cnt += 1
                        if cnt >= 1500:
                            break
                if cnt >= 1500:
                    break
            if total_b > size_bytes:
                size_bytes = total_b

        rec = {
            "lib_id": lid,
            "model_name": model_name,
            "category_key": ckey,
            "category_name": CATEGORY_LABELS.get(ckey, "SFZ / Meus Timbres"),
            "zone_title": "MEUS TIMBRES / SFZ" if ckey == "9 - USER_SFZ" else CATEGORY_LABELS.get(ckey, "USER").upper(),
            "source_path": target_path,
            "source_format": fmt,
            "trim_db": 0.0,
            "size_bytes": int(size_bytes),
            "bank": int(bank),
            "prog": int(prog),
            "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        }
        items.append(rec)
        return rec

    def import_user_timbre(self, file_path: str, category_key: str = "9 - USER_SFZ") -> dict:
        if not file_path or not os.path.isfile(file_path):
            return {"ok": False, "error": "Arquivo não encontrado."}
        ext = os.path.splitext(file_path)[1].lower()
        items = self._load_user_timbres_raw()
        imported: List[dict] = []

        if ext == ".zip":
            import zipfile
            pkg_slug = self._clean_timbre_slug(os.path.splitext(os.path.basename(file_path))[0])
            dest_root = os.path.abspath(os.path.join(USER_TIMBRES_DIR, pkg_slug))
            os.makedirs(dest_root, exist_ok=True)
            found_files: List[str] = []
            try:
                with zipfile.ZipFile(file_path, "r") as zf:
                    for info in zf.infolist():
                        if info.is_dir():
                            continue
                        norm_name = info.filename.replace("\\", "/")
                        if "__MACOSX" in norm_name or norm_name.startswith("/"):
                            continue
                        out_path = os.path.abspath(os.path.join(dest_root, norm_name))
                        if not out_path.startswith(dest_root + os.sep):
                            continue
                        os.makedirs(os.path.dirname(out_path), exist_ok=True)
                        with zf.open(info, "r") as src_f, open(out_path, "wb") as dst_f:
                            shutil.copyfileobj(src_f, dst_f)
                        if out_path.lower().endswith((".sfz", ".sf2")):
                            found_files.append(out_path)
            except Exception as e:
                return {"ok": False, "error": f"Falha ao extrair .zip: {e}"}

            if not found_files:
                for r, _, fs in os.walk(dest_root):
                    for fn in sorted(fs):
                        if fn.lower().endswith((".sfz", ".sf2", ".wav", ".flac", ".ogg")):
                            found_files.append(os.path.join(r, fn))
                            if not fn.lower().endswith((".sfz", ".sf2")):
                                break
            for fp in sorted(found_files):
                imported.append(self._register_user_timbre_file(items, fp, category_key=category_key, copy_single_file=False))
        elif ext in (".sfz", ".sf2", ".wav", ".flac", ".ogg"):
            rec = self._register_user_timbre_file(
                items,
                file_path,
                category_key=category_key,
                copy_single_file=(ext in (".sf2", ".wav", ".flac", ".ogg")),
            )
            imported.append(rec)
        else:
            return {"ok": False, "error": "Formato não suportado (use .sfz, .sf2, .zip, .wav, .flac ou .ogg)."}

        if not imported:
            return {"ok": False, "error": "Nenhum instrumento (.sfz/.sf2) encontrado no pacote."}
        self._save_user_timbres_raw(items)
        self._sync_user_timbres_into_catalog()
        return {
            "ok": True,
            "imported_count": len(imported),
            "count": len(imported),
            "filename": imported[0].get("model", os.path.basename(file_path)),
            "category": category_key,
            "imported": imported,
            "catalog": self.get_catalog_for_ui(),
        }

    def scan_sfz_folder(self, folder_path: Optional[str] = None) -> dict:
        candidates = []
        if folder_path and os.path.isdir(folder_path):
            candidates.append(folder_path)
        else:
            default_sfz = os.path.expanduser(os.path.join("~", "Music", "P61x_Biblioteca_SFZ"))
            if os.path.isdir(default_sfz):
                candidates.append(default_sfz)
            if os.path.isdir(USER_TIMBRES_DIR):
                candidates.append(USER_TIMBRES_DIR)
        if not candidates:
            return {"ok": False, "scanned": 0, "error": "Pasta SFZ não encontrada."}

        items = self._load_user_timbres_raw()
        before = len(items)
        found_paths: List[str] = []
        for root_dir in candidates:
            for r, dirs, files in os.walk(root_dir):
                dirs[:] = sorted([d for d in dirs if not d.startswith(".")])
                for fn in sorted(files):
                    low = fn.lower()
                    if low.endswith(".sfz") or low.endswith(".sf2"):
                        found_paths.append(os.path.join(r, fn))
        for fp in found_paths[:240]:
            self._register_user_timbre_file(items, fp, category_key="9 - USER_SFZ", copy_single_file=False)
        self._save_user_timbres_raw(items)
        self._sync_user_timbres_into_catalog()
        return {
            "ok": True,
            "scanned": len(found_paths),
            "added": len(items) - before,
            "total_user_timbres": len(items),
            "folder": candidates[0],
            "catalog": self.get_catalog_for_ui(),
        }

    def update_user_timbre_meta(
        self,
        lib_id: str,
        model_name: Optional[str] = None,
        category_key: Optional[str] = None,
        trim_db: Optional[float] = None,
    ) -> dict:
        items = self._load_user_timbres_raw()
        updated = None
        for u in items:
            if u.get("lib_id") == lib_id:
                if model_name is not None and str(model_name).strip():
                    u["model_name"] = str(model_name).strip()
                if category_key is not None and category_key in (*CATEGORY_LABELS.keys(), "9 - USER_SFZ"):
                    u["category_key"] = category_key
                    u["category_name"] = CATEGORY_LABELS.get(category_key, "SFZ / Meus Timbres")
                if trim_db is not None:
                    u["trim_db"] = round(max(-12.0, min(12.0, float(trim_db))), 2)
                updated = u
                break
        if updated is None:
            return {"ok": False, "error": "Timbre de usuário não encontrado."}
        self._save_user_timbres_raw(items)
        self._sync_user_timbres_into_catalog()
        return {"ok": True, "item": updated, "catalog": self.get_catalog_for_ui()}

    def delete_user_timbre(self, lib_id: str) -> dict:
        items = self._load_user_timbres_raw()
        kept = [u for u in items if u.get("lib_id") != lib_id]
        if len(kept) == len(items):
            return {"ok": False, "error": "Timbre não encontrado."}
        self._save_user_timbres_raw(kept)
        self._sync_user_timbres_into_catalog()
        return {"ok": True, "catalog": self.get_catalog_for_ui()}

    def get_catalog_for_ui(self) -> List[dict]:
        self._sync_user_timbres_into_catalog()
        return [
            {
                "lib_id": t["lib_id"],
                "category_key": t["category_key"],
                "category_name": t["category_name"],
                "zone_title": t.get("zone_title", t["category_name"]),
                "model_name": t["model_name"],
                "image_path": t.get("image_path", "../soundimages/INSTR_GRAND_PIANO_2.png"),
                "is_numares": bool(t.get("is_numares", False)),
                "is_user_timbre": bool(t.get("is_user_timbre", False)),
                "source_format": t.get("source_format", "sf2"),
                "source_path": t.get("source_path", ""),
                "trim_db": float(t.get("trim_db", 0.0) or 0.0),
                "size_bytes": int(t.get("size_bytes", 0) or 0),
                "bank": int(t.get("bank", 0)),
                "prog": int(t.get("prog", 0)),
            }
            for t in self.timbres_list
        ]


class SoundPackManager:
    """
    On-demand SoundPack Manager for Windows & Linux (matching Android P61xSoundPackManager).
    Supports both GitHub Release .zip packs and Google Drive direct .sf2 packs.
    """

    def __init__(
        self,
        catalog: TimbreCatalog,
        emit_callback: Optional[Callable[[dict], None]] = None,
        on_pack_installed: Optional[Callable[[str], None]] = None,
    ) -> None:
        self.catalog = catalog
        self.emit_callback = emit_callback
        self.on_pack_installed = on_pack_installed
        self._lock = threading.RLock()
        self._active_downloads: set = set()
        self.manifest: dict = self._load_manifest()

    def _load_manifest(self) -> dict:
        if os.path.isfile(SOUNDPACKS_MANIFEST_FILE):
            try:
                with open(SOUNDPACKS_MANIFEST_FILE, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception as e:
                print(f"[SoundPackManager] Erro ao carregar soundpacks.json: {e}")
        return {"packs": [], "coreAssetFiles": []}

    def _emit(self, payload: dict) -> None:
        if self.emit_callback:
            try:
                self.emit_callback(payload)
            except Exception:
                pass

    def _find_installed_file_bytes(self, fname: str) -> int:
        if not fname:
            return 0
        for cand_fn in TimbreCatalog._candidate_filenames(fname):
            for folder in (
                CACHE_SF2_DIR,
                SOUNDBANK_DIR,
                BUNDLED_SOUNDBANK_DIR,
                LOCAL_SOUNDFONTS_DIR,
                BUNDLED_SOUNDFONTS_DIR,
            ):
                p = os.path.join(folder, cand_fn)
                if os.path.isfile(p):
                    sz = os.path.getsize(p)
                    if sz > 1024:
                        return sz
        return 0

    def _is_pack_installed(self, pack: dict) -> Tuple[bool, int]:
        if pack.get("bundled"):
            return True, 0
        direct_files = pack.get("directFiles", [])
        if direct_files:
            total_b = 0
            for df in direct_files:
                fname = df.get("sf2File", "")
                sz = self._find_installed_file_bytes(fname)
                if sz <= 0:
                    return False, 0
                total_b += sz
            return True, total_b

        pack_files = pack.get("sf2Files") or pack.get("assetFiles") or []
        if not pack_files:
            return False, 0
        total_b = 0
        for rel in pack_files:
            sz = self._find_installed_file_bytes(os.path.basename(rel))
            if sz <= 0:
                return False, 0
            total_b += sz
        return True, total_b

    def get_status_dict(self) -> dict:
        packs_out: List[dict] = []
        installed_lib_ids: List[str] = []
        total_timbres = 0
        installed_timbres = 0
        installed_bytes = 0

        for pk in self.manifest.get("packs", []):
            pid = pk.get("id", "")
            t_ids = list(pk.get("timbreIds", []))
            t_cnt = int(pk.get("timbreCount", len(t_ids)))
            total_timbres += t_cnt
            is_inst, disk_bytes = self._is_pack_installed(pk)
            if is_inst:
                installed_timbres += t_cnt
                installed_bytes += disk_bytes
                installed_lib_ids.extend(t_ids)
            with self._lock:
                is_dl = pid in self._active_downloads
            packs_out.append(
                {
                    "id": pid,
                    "name": pk.get("name", pid),
                    "description": pk.get("description", ""),
                    "bundled": bool(pk.get("bundled", False)),
                    "installed": is_inst,
                    "downloading": is_dl,
                    "timbreCount": t_cnt,
                    "sizeBytes": int(pk.get("sizeBytes", 0)),
                    "timbreIds": t_ids,
                }
            )

        # Also mark any local custom SF2 timbres as installed
        known_set = set(installed_lib_ids)
        for t in self.catalog.timbres_list:
            lid = t["lib_id"]
            if lid not in known_set and self.catalog.is_timbre_installed(t):
                installed_lib_ids.append(lid)
                known_set.add(lid)

        return {
            "ok": True,
            "totalTimbres": total_timbres,
            "installedTimbres": installed_timbres,
            "installedBytes": installed_bytes,
            "installedLibIds": installed_lib_ids,
            "packs": packs_out,
        }

    def download_pack(self, pack_id: str) -> None:
        pid = str(pack_id or "").strip()
        target_pack = next((p for p in self.manifest.get("packs", []) if p.get("id") == pid), None)
        if not target_pack or target_pack.get("bundled"):
            return
        with self._lock:
            if pid in self._active_downloads:
                return
            self._active_downloads.add(pid)

        def _worker() -> None:
            try:
                direct_files = target_pack.get("directFiles", [])
                if direct_files:
                    self._download_direct_files(pid, direct_files, int(target_pack.get("sizeBytes", 0)))
                else:
                    self._download_zip_pack(pid, target_pack)

                with self._lock:
                    self._active_downloads.discard(pid)
                self._emit({"event": "soundpack_progress", "packId": pid, "status": "installed", "pct": 100})
                self._emit({"event": "soundpack_status", **self.get_status_dict()})
                if self.on_pack_installed:
                    self.on_pack_installed(pid)
            except Exception as e:
                with self._lock:
                    self._active_downloads.discard(pid)
                self._emit(
                    {
                        "event": "soundpack_progress",
                        "packId": pid,
                        "status": "error",
                        "pct": 0,
                        "message": f"Falha no download: {e}",
                    }
                )
                self._emit({"event": "soundpack_status", **self.get_status_dict()})

        threading.Thread(target=_worker, daemon=True).start()

    def _download_direct_files(self, pid: str, direct_files: List[dict], pack_total_bytes: int) -> None:
        os.makedirs(CACHE_SF2_DIR, exist_ok=True)
        total_expected = pack_total_bytes or sum(int(df.get("sizeBytes", 0)) for df in direct_files)
        cumulative = 0
        last_pct = -1

        for df in direct_files:
            fname = df.get("sf2File", "")
            url = str(df.get("downloadUrl") or df.get("url") or "").strip()
            if not url:
                raise ValueError(f"URL de download ausente no manifesto para {fname}")
            expected_size = int(df.get("sizeBytes", 0))
            expected_sha = str(df.get("sha256", "")).strip().lower()
            dest_path = os.path.join(CACHE_SF2_DIR, fname)

            if os.path.isfile(dest_path) and os.path.getsize(dest_path) > 1024:
                if expected_size <= 0 or os.path.getsize(dest_path) == expected_size:
                    cumulative += os.path.getsize(dest_path)
                    continue

            tmp_path = dest_path + ".tmp"
            req = urllib.request.Request(url, headers={"User-Agent": "P61xConsole/1.4.2"})
            hasher = hashlib.sha256()
            header_buf = bytearray()

            try:
                with urllib.request.urlopen(req, timeout=120) as resp, open(tmp_path, "wb") as out_f:
                    while True:
                        chunk = resp.read(131072)
                        if not chunk:
                            break
                        if len(header_buf) < 12:
                            need = 12 - len(header_buf)
                            header_buf.extend(chunk[:need])
                            if len(header_buf) >= 12:
                                if header_buf[:4] != b"RIFF" or header_buf[8:12] != b"sfbk":
                                    raise ValueError(f"Arquivo inválido para {fname} (cabeçalho não é SoundFont RIFF/sfbk)")
                        out_f.write(chunk)
                        hasher.update(chunk)
                        cumulative += len(chunk)
                        if total_expected > 0:
                            pct = min(99, int((cumulative * 100) / total_expected))
                            if pct != last_pct:
                                last_pct = pct
                                self._emit(
                                    {
                                        "event": "soundpack_progress",
                                        "packId": pid,
                                        "status": "downloading",
                                        "pct": pct,
                                        "downloadedMb": round(cumulative / 1048576.0, 1),
                                        "totalMb": round(total_expected / 1048576.0, 1),
                                    }
                                )

                if expected_sha and hasher.hexdigest().lower() != expected_sha:
                    raise ValueError(f"Checksum SHA-256 inválido para {fname}")

                os.replace(tmp_path, dest_path)
            finally:
                if os.path.isfile(tmp_path):
                    try:
                        os.remove(tmp_path)
                    except Exception:
                        pass

    def _download_zip_pack(self, pid: str, pack: dict) -> None:
        os.makedirs(SOUNDBANK_DIR, exist_ok=True)
        os.makedirs(CACHE_SF2_DIR, exist_ok=True)
        url = str(pack.get("downloadUrl") or pack.get("url") or "").strip()
        if not url and pack.get("zipFile"):
            repo = str(self.manifest.get("repo") or "vmarconivieira/MIDIControl").strip()
            tag = str(self.manifest.get("releaseTag") or "soundpacks-v1").strip()
            url = f"https://github.com/{repo}/releases/download/{tag}/{pack['zipFile']}"
        if not url:
            raise ValueError("URL do pacote ZIP ausente no manifesto")
        total_expected = int(pack.get("sizeBytes", 0))
        expected_sha = str(pack.get("sha256", "")).strip().lower()
        tmp_zip = os.path.join(CACHE_SF2_DIR, f"{pid}.zip.tmp")

        req = urllib.request.Request(url, headers={"User-Agent": "P61xConsole/1.4.2"})
        hasher = hashlib.sha256()
        downloaded = 0
        last_pct = -1

        try:
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp_zip, "wb") as out_f:
                if total_expected <= 0:
                    cl = resp.headers.get("Content-Length")
                    if cl and cl.isdigit():
                        total_expected = int(cl)
                while True:
                    chunk = resp.read(131072)
                    if not chunk:
                        break
                    out_f.write(chunk)
                    hasher.update(chunk)
                    downloaded += len(chunk)
                    if total_expected > 0:
                        pct = min(98, int((downloaded * 100) / total_expected))
                        if pct != last_pct:
                            last_pct = pct
                            self._emit(
                                {
                                    "event": "soundpack_progress",
                                    "packId": pid,
                                    "status": "downloading",
                                    "pct": pct,
                                    "downloadedMb": round(downloaded / 1048576.0, 1),
                                    "totalMb": round(total_expected / 1048576.0, 1),
                                }
                            )

            if expected_sha and hasher.hexdigest().lower() != expected_sha:
                raise ValueError("Checksum SHA-256 do pacote ZIP não confere")

            self._emit({"event": "soundpack_progress", "packId": pid, "status": "extracting", "pct": 99})
            extracted = 0
            with zipfile.ZipFile(tmp_zip, "r") as zf:
                for member in zf.infolist():
                    if member.is_dir() or member.filename.startswith("__MACOSX"):
                        continue
                    fname = os.path.basename(member.filename)
                    if not fname:
                        continue
                    dest = os.path.join(SOUNDBANK_DIR, fname)
                    tmp_dest = dest + ".tmp"
                    with zf.open(member, "r") as src_f, open(tmp_dest, "wb") as dst_f:
                        shutil.copyfileobj(src_f, dst_f)
                    os.replace(tmp_dest, dest)
                    extracted += 1
            if extracted == 0:
                raise ValueError("Pacote ZIP vazio ou sem arquivos SoundFont")
        finally:
            if os.path.isfile(tmp_zip):
                try:
                    os.remove(tmp_zip)
                except Exception:
                    pass

    def remove_pack(self, pack_id: str) -> dict:
        pid = str(pack_id or "").strip()
        target_pack = next((p for p in self.manifest.get("packs", []) if p.get("id") == pid), None)
        if not target_pack or target_pack.get("bundled"):
            return self.get_status_dict()

        for df in target_pack.get("directFiles", []):
            fname = df.get("sf2File", "")
            for cand_fn in TimbreCatalog._candidate_filenames(fname):
                for folder in (CACHE_SF2_DIR, SOUNDBANK_DIR, LOCAL_SOUNDFONTS_DIR):
                    p = os.path.join(folder, cand_fn)
                    if os.path.isfile(p):
                        try:
                            os.remove(p)
                        except Exception:
                            pass

        for rel in (target_pack.get("sf2Files") or []) + (target_pack.get("assetFiles") or []):
            fname = os.path.basename(rel)
            for cand_fn in TimbreCatalog._candidate_filenames(fname):
                for folder in (SOUNDBANK_DIR, CACHE_SF2_DIR, LOCAL_SOUNDFONTS_DIR):
                    p = os.path.join(folder, cand_fn)
                    if os.path.isfile(p):
                        try:
                            os.remove(p)
                        except Exception:
                            pass

        return self.get_status_dict()


def _migrate_saved_presets_if_needed(banks: Dict[str, List[dict]]) -> bool:
    """
    Ensures Worship Immersion (0 - Live Rig #0) Zona 4 is migrated once to Nord Red Ambient Pad.
    """
    migrated = False
    if os.path.isfile(MIGRATION_STATE_FILE):
        try:
            with open(MIGRATION_STATE_FILE, "r", encoding="utf-8") as f:
                st = json.load(f)
            if st.get("migrated_worship_nord_pad_v1"):
                return False
        except Exception:
            pass

    live_rig = banks.get(LIVE_RIG_BANK_NAME, [])
    if live_rig and len(live_rig) > 0:
        p0 = live_rig[0]
        if p0.get("name") == "Worship Immersion":
            libs = p0.get("libs", [])
            if len(libs) >= 4 and libs[3] in ("4 - STRINGS_PADS/5 - SynthPad2", "4 - STRINGS_PADS/1 - StringsEnsemble"):
                libs[3] = "Nord Red Ambient Pad.sf2/Red Ambient Pad"
                if "zone_names" in p0 and len(p0["zone_names"]) >= 4:
                    p0["zone_names"][3] = "Nord Ambient Pad"
                if "zone_models" in p0 and len(p0["zone_models"]) >= 4:
                    p0["zone_models"][3] = "Nord Red Ambient Pad"
                migrated = True

    try:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(MIGRATION_STATE_FILE, "w", encoding="utf-8") as f:
            json.dump({"migrated_worship_nord_pad_v1": True}, f)
    except Exception:
        pass
    return migrated


def load_all_standalone_banks(catalog: Optional[TimbreCatalog] = None) -> Dict[str, List[dict]]:
    """
    Loads all preset banks from mobile_catalog.json and overlays any user customizations
    stored in config/standalone_presets.json.
    """
    banks: Dict[str, List[dict]] = {}
    if catalog and catalog.catalog_banks:
        banks = copy.deepcopy(catalog.catalog_banks)
    elif os.path.isfile(MOBILE_CATALOG_FILE):
        try:
            with open(MOBILE_CATALOG_FILE, "r", encoding="utf-8") as f:
                banks = copy.deepcopy(json.load(f).get("banks", {}))
        except Exception:
            banks = {}

    if os.path.isfile(STANDALONE_PRESETS_FILE):
        try:
            with open(STANDALONE_PRESETS_FILE, "r", encoding="utf-8") as f:
                saved_overrides = json.load(f)
            if isinstance(saved_overrides, dict):
                for bname, plist in saved_overrides.items():
                    if isinstance(plist, list) and len(plist) > 0:
                        banks[bname] = plist
        except Exception:
            pass

    if _migrate_saved_presets_if_needed(banks) and os.path.isfile(STANDALONE_PRESETS_FILE):
        save_standalone_banks(banks)

    for plist in banks.values():
        for p in plist:
            p["libs"] = _pad_list(p.get("libs", []), MAX_ZONES, "")
            p["zone_names"] = _pad_list(p.get("zone_names", []), MAX_ZONES, lambda: "Zona Livre")
            p["zone_models"] = _pad_list(p.get("zone_models", []), MAX_ZONES, "")
            p["volumes"] = _pad_list(p.get("volumes", [100, 80, 50, 80]), MAX_ZONES, 90)
            p["mutes"] = _pad_list(p.get("mutes", [False, False, False, False]), MAX_ZONES, False)
            p["rev"] = _pad_list(p.get("rev", [60, 60, 60, 80]), MAX_ZONES, 50)
            p["dly"] = _pad_list(p.get("dly", [20, 18, 18, 22]), MAX_ZONES, 18)
            p["transposes"] = _pad_list(p.get("transposes", [0] * 4), MAX_ZONES, 0)
            p["key_lows"] = _pad_list(p.get("key_lows", [21] * 4), MAX_ZONES, 21)
            p["key_his"] = _pad_list(p.get("key_his", [108] * 4), MAX_ZONES, 108)
            p["pans"] = _pad_list(p.get("pans", [64] * 4), MAX_ZONES, 64)
            p["cutoffs"] = _pad_list(p.get("cutoffs", [127] * 4), MAX_ZONES, 127)
            p["resonances"] = _pad_list(p.get("resonances", [0] * 4), MAX_ZONES, 0)
            p["tones"] = _pad_list(p.get("tones", [64] * 4), MAX_ZONES, 64)
            chorus_v = _pad_list(p.get("chorus_ccs") or p.get("chorus") or [0] * 4, MAX_ZONES, 0)
            atk_v = _pad_list(p.get("attack_ccs") or p.get("attacks") or [64] * 4, MAX_ZONES, 64)
            rel_v = _pad_list(p.get("release_ccs") or p.get("releases") or [64] * 4, MAX_ZONES, 64)
            p["chorus"] = list(chorus_v)
            p["chorus_ccs"] = list(chorus_v)
            p["attacks"] = list(atk_v)
            p["attack_ccs"] = list(atk_v)
            p["releases"] = list(rel_v)
            p["release_ccs"] = list(rel_v)
            eq_raw = list(p.get("eqs", []))
            while len(eq_raw) < MAX_ZONES:
                eq_raw.append([0.0, 0.0, 0.0, 0.0, 0.0])
            p["eqs"] = [_pad_list(e, 5, 0.0) for e in eq_raw[:MAX_ZONES]]
            p["sustain_enables"] = _pad_list(p.get("sustain_enables", [True] * 4), MAX_ZONES, True)
            p["channels"] = [
                max(0, min(16, int(c)))
                for c in _pad_list(p.get("channels", [1] * MAX_ZONES), MAX_ZONES, 1)
            ]
            p["trim_dbs"] = [
                max(-12.0, min(12.0, float(t or 0.0)))
                for t in _pad_list(p.get("trim_dbs", [0.0] * MAX_ZONES), MAX_ZONES, 0.0)
            ]
            # Auto-detect zone_count >= 4 when preset already has timbres in Z5..Z8
            zc = int(p.get("zone_count", 4))
            for idx in range(4, MAX_ZONES):
                if p["libs"][idx]:
                    zc = max(zc, idx + 1)
            p["zone_count"] = max(4, min(MAX_ZONES, zc))

    return banks


def save_standalone_banks(banks: Dict[str, List[dict]]) -> bool:
    """Persists user preset modifications to config/standalone_presets.json."""
    try:
        os.makedirs(CONFIG_DIR, exist_ok=True)
        with open(STANDALONE_PRESETS_FILE, "w", encoding="utf-8") as f:
            json.dump(banks, f, indent=2, ensure_ascii=False)
        return True
    except Exception as e:
        print(f"[TimbreCatalog] Erro ao salvar presets: {e}")
        return False
