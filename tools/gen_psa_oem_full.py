#!/usr/bin/env python3
"""Generate PSA assets from decompiled FAP (сторонний сканер) data.

Supersedes `gen_psa_oem_catalog.py` (тот собирал только 37 «классовых» карт).

Выход:
  app/src/main/assets/psa_oem_catalog.json — 64 карты ЭБУ (~2400 PID)
  app/src/main/assets/psa_oem_reco.json    — identity (3 байта из 21FE/22F0FE) → карта

Вскрытые форматы (см. docs/REFERENCE_SCANNER_COVERAGE.md):
  * .crr — [uint32 BE размер] + LZ-поток, сжатие ДВАЖДЫ (тот же декомпрессор дважды):
        MainActivity.a(byte[],Integer,byte[],Integer)
  * reco.crr / reco1.crr — таблица распознавания `hex_id;ИМЯ_ЭБУ;метка`
  * {ЭБУ}.crr — описания кодов неисправностей
  * строки в at.java/au.java — Base64 + DES/CBC/PKCS5, ключ DF BF CA 05 C1 83 24 A1,
    IV = 0, первые 2 символа результата — служебный префикс
  * at.U[i] ↔ au.a[i] — карта датчиков ЭБУ i; индексы: hexStart=t/4, hexEnd=u/3, scale=y/5

Запуск: python tools/gen_psa_oem_full.py
Требует: pip install pycryptodome, распакованный APK в _fap_apk/.
"""
from __future__ import annotations

import base64
import json
import re
import struct
import sys
from pathlib import Path

from Crypto.Cipher import DES

ROOT = Path(__file__).resolve().parents[1]
FAP = ROOT / "_fap_apk" / "jadx" / "sources" / "com" / "fap" / "c" / "fap"
AJ = ROOT / "_fap_apk" / "jadx" / "sources" / "android" / "support" / "v7" / "a" / "a.java"
ASSETS = ROOT / "_fap_apk" / "unpacked" / "assets"
OUT_CAT = ROOT / "app" / "src" / "main" / "assets" / "psa_oem_catalog.json"
OUT_RECO = ROOT / "app" / "src" / "main" / "assets" / "psa_oem_reco.json"
OUT_DTC = ROOT / "app" / "src" / "main" / "assets" / "dtc" / "psa_oem.json"

sys.path.insert(0, str(Path(__file__).resolve().parent))
from gen_psa_oem_catalog import display_name, load_aj_constants  # noqa: E402

DES_KEY = bytes([0xDF, 0xBF, 0xCA, 0x05, 0xC1, 0x83, 0x24, 0xA1])
DES_IV = b"\x00" * 8
# Команды, к которым FAP НЕ дописывает "8001" (au.a(String,boolean,boolean))
NO_SUFFIX = {"2180", "21FE", "17FF00"}
NO_SUFFIX_PREFIX = ("21D1",)
CMD_SUFFIX = "8001"

CATEGORY_NAMES = [
    "INJECTION", "CLIM", "MF DISPLAY", "ABS", "STEER",
    "ADDITIVE", "INSTRUMENT PANEL", "RADIO", "GEARBOX",
]

# Коды, которые приложение объясняет структурно (пропуски/форсунки по цилиндрам).
STRUCTURAL_CODES = re.compile(r"^P0(20|30)[1-8]$")


# ---------------------------------------------------------------- crypto / lz

def des_decrypt(token: str) -> str:
    """Base64 + DES/CBC/PKCS5; первые 2 символа — служебный префикс."""
    if not token:
        return ""
    try:
        raw = base64.b64decode(token)
        if len(raw) % 8:
            return ""
        plain = DES.new(DES_KEY, DES.MODE_CBC, DES_IV).decrypt(raw)
        text = plain.decode("latin-1")
        return text[2:].rstrip("\x01\x02\x03\x04\x05\x06\x07\x08")
    except Exception:
        return ""


def lz(src: bytes, in_len: int, maxout: int) -> bytes | None:
    out = bytearray()
    ip = 0
    while ip < in_len:
        ctrl = src[ip]
        ip += 1
        if ctrl < 32:
            cnt = ctrl + 1
            out += src[ip:ip + cnt]
            ip += cnt
        else:
            ln = ctrl >> 5
            ref = len(out) - ((ctrl & 31) << 8) - 1
            if ln == 7:
                if ip >= in_len:
                    break
                ln += src[ip]
                ip += 1
            if ip >= in_len:
                break
            ref -= src[ip]
            ip += 1
            if ref < 0 or len(out) + ln + 2 > maxout:
                return None
            for k in range(ln + 2):
                out.append(out[ref + k])
    return bytes(out)


def crr_text(path: Path) -> str:
    data = path.read_bytes()
    declared = struct.unpack(">I", data[:4])[0]
    pass1 = lz(data[4:], len(data) - 4, declared + 1024)
    if pass1 is None:
        raise ValueError(f"{path.name}: pass1 failed")
    pass2 = lz(pass1, len(pass1), declared + 1024)
    if pass2 is None or len(pass2) != declared:
        raise ValueError(f"{path.name}: pass2 failed ({len(pass2 or b'')} != {declared})")
    text = pass2.decode("latin-1")
    return text.replace("\r\n", "\n").replace("\n\r", "\n").replace("\r", "\n")


# ------------------------------------------------------------ java parsing

def java_array(src: str, name: str) -> str:
    """Тело массива `static final X[] name = { ... };` (без внешних скобок)."""
    idx = src.index(name)
    start = src.index("{", idx)
    depth = 0
    for k in range(start, len(src)):
        if src[k] == "{":
            depth += 1
        elif src[k] == "}":
            depth -= 1
            if depth == 0:
                return src[start + 1:k]
    raise ValueError(f"array {name} not closed")


def split_top_level(body: str, sep: str = ",") -> list[str]:
    out, depth, cur = [], 0, []
    for ch in body:
        if ch in "{(":
            depth += 1
        elif ch in "})":
            depth -= 1
        if ch == sep and depth == 0:
            out.append("".join(cur).strip())
            cur = []
        else:
            cur.append(ch)
    tail = "".join(cur).strip()
    if tail:
        out.append(tail)
    return out


STRING_ARRAY = re.compile(r'^"((?:[^"\\]|\\.)*)"$')


def string_array(body: str) -> list[str]:
    out = []
    for token in split_top_level(body):
        m = STRING_ARRAY.match(token)
        out.append(m.group(1) if m else token)
    return out


AT_CALL = re.compile(r"new\s+at\s*\((.*)\)\s*,?\s*$", re.S)


def at_args(element: str) -> list[list[str]]:
    """Все вызовы new at(...) внутри элемента at.U (обычно один массив)."""
    calls = []
    for m in re.finditer(r"new\s+at\s*\(", element):
        start = m.end() - 1
        depth = 0
        for k in range(start, len(element)):
            if element[k] == "(":
                depth += 1
            elif element[k] == ")":
                depth -= 1
                if depth == 0:
                    calls.append(split_top_level(element[start + 1:k]))
                    break
    return calls


def resolve_int(token: str, aj: dict[str, int]) -> int | None:
    token = token.strip()
    if re.fullmatch(r"-?\d+", token):
        return int(token)
    if token in aj:
        return aj[token]
    m = re.search(r"AppCompatTheme_\w+", token)
    if m:
        return aj.get(f"a.j.{m.group(0)}") or aj.get(m.group(0))
    return None


def resolve_cmd(token: str, q: list[str]) -> str:
    token = token.strip()
    m = re.fullmatch(r"(?:at\.)?Q\[(\d+)\]", token)
    if m:
        return q[int(m.group(1))]
    if token.startswith('"') and token.endswith('"'):
        return token[1:-1]
    return ""


def resolve_unit(token: str, r: list[str]) -> str:
    token = token.strip()
    m = re.fullmatch(r"(?:at\.)?R\[(\d+)\]", token)
    if m:
        idx = int(m.group(1))
        return r[idx] if idx < len(r) else ""
    if token.startswith('"') and token.endswith('"'):
        return token[1:-1]
    return ""


def finalize_cmd(cmd: str) -> str:
    """Правила au.a(String,boolean,boolean): R-префикс снимается, суффикс 8001."""
    if not cmd or cmd == "ECU":
        return ""
    if cmd.startswith("R"):
        return cmd[1:]
    if cmd.startswith("22") or cmd in NO_SUFFIX or cmd.startswith(NO_SUFFIX_PREFIX):
        return cmd
    if cmd.endswith(CMD_SUFFIX):
        return cmd
    return cmd + CMD_SUFFIX


PSEUDO_NAME = "ECU"
# Псевдо-датчики FAP: чтение кодов неисправностей, а не значение (см. MainActivity.t()).
PSEUDO_CMDS = {"17FF00"}


def is_sensor_cmd(cmd: str) -> bool:
    if not cmd or cmd in PSEUDO_CMDS or cmd.startswith("1902"):
        return False
    return cmd.startswith("21") or cmd.startswith("22")


def parse_at_table(element: str, q: list[str], r: list[str], aj: dict[str, int]) -> list[dict]:
    pids = []
    for args in at_args(element):
        if len(args) < 13:
            continue
        scale_type = args[0].strip()
        name = des_decrypt(args[1].strip().strip('"'))
        desc = des_decrypt(args[2].strip().strip('"'))
        if not name or name == PSEUDO_NAME:
            continue
        cmd = finalize_cmd(resolve_cmd(args[3], q))
        if not is_sensor_cmd(cmd):
            continue
        t = resolve_int(args[5], aj)
        u = resolve_int(args[6], aj)
        if t is None or u is None:
            continue
        hex_start = t // 4
        hex_end = u // 3
        if hex_end <= hex_start:
            continue
        try:
            scale = float(args[9].rstrip("d")) / 5.0
        except ValueError:
            continue
        try:
            maximum = int(args[10])
        except ValueError:
            maximum = 0
        try:
            offset = int(args[11])
        except ValueError:
            offset = 0
        pids.append({
            "command": cmd,
            "name": name,
            "unit": resolve_unit(args[4], r),
            "hexStart": hex_start,
            "hexEnd": hex_end,
            "scale": scale,
            "offset": offset,
            "type": int(scale_type) if scale_type.isdigit() else 0,
            "max": maximum,
            "hint": desc,
            "srcName": name,
        })
    return pids


def slug(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", name.lower()).strip("_")


def fap_dtc_code(value: int) -> str:
    """16-битный код FAP → стандартный DTC (au.a(Integer))."""
    text = f"{value:04X}"
    table = {
        "4": "C0", "5": "C1", "6": "C2", "7": "C3",
        "8": "B0", "9": "B1", "A": "B2", "B": "B3",
        "C": "U0", "D": "U1", "E": "U2", "F": "U3",
    }
    prefix = table.get(text[0])
    return f"{prefix}{text[1:]}" if prefix else f"P{text}"


def gen_dtc(known_ecus: set[str]) -> int:
    """Описания кодов неисправностей из {ЭБУ}.crr → assets/dtc/psa_oem.json."""
    seen: dict[str, dict[str, int]] = {}
    for path in sorted(ASSETS.glob("*.crr")):
        if path.stem not in known_ecus:
            continue                      # reco.crr / reco1.crr и прочее
        for line in crr_text(path).split("\n"):
            parts = [p.strip() for p in line.split(";")]
            if len(parts) < 3:
                continue
            try:
                code = fap_dtc_code(int(parts[1], 16))
            except ValueError:
                continue
            # Пропуски зажигания и цепи форсунок приложение объясняет структурно
            # (нумерация по цилиндрам) — не перекрываем их таблицей ЭБУ.
            if STRUCTURAL_CODES.match(code):
                continue
            text = parts[2]
            if len(parts) > 3 and parts[3]:
                text = f"{text} — {parts[3]}"
            text = text[:160]
            if not text:
                continue
            bucket = seen.setdefault(code, {})
            bucket[text] = bucket.get(text, 0) + 1

    entries = {}
    for code, variants in seen.items():
        title = max(variants.items(), key=lambda kv: (kv[1], -len(kv[0])))[0]
        entries[code] = {
            "title": f"PSA: {title}",
            "severity": 50,
            "causes": [],
            "hypotheses": [],
        }
    OUT_DTC.parent.mkdir(parents=True, exist_ok=True)
    OUT_DTC.write_text(json.dumps(dict(sorted(entries.items())), ensure_ascii=False, indent=1),
                       encoding="utf-8")
    return len(entries)


# -------------------------------------------------------------------- main

def main() -> int:
    if not FAP.exists():
        print(f"Нет распакованного APK: {FAP}", file=sys.stderr)
        return 1

    at_src = (FAP / "at.java").read_text(encoding="utf-8", errors="replace")
    au_src = (FAP / "au.java").read_text(encoding="utf-8", errors="replace")
    aj = load_aj_constants()

    q = [des_decrypt(x) for x in string_array(java_array(at_src, "static final String[] Q"))]
    r_units = string_array(java_array(at_src, "static final String[] R"))
    u_elems = split_top_level(java_array(at_src, "static final at[][] U"))

    au_names = string_array(java_array(au_src, "static final String[] a"))
    au_cats = [int(x) for x in split_top_level(java_array(au_src, "static final int[] b"))]
    if len(u_elems) != len(au_names):
        print(f"at.U={len(u_elems)} != au.a={len(au_names)}", file=sys.stderr)
        return 1

    # id карты: классовая карта сохраняет своё имя класса (v, ab, …), inline — имя ЭБУ
    # Классовые таблицы лежат в своём файле (`at[] b = {...}`), inline — прямо в at.U.
    class_ids: dict[int, str] = {}
    for idx, elem in enumerate(u_elems):
        m = re.match(r"new\s+(\w+)\(\)\s*\.\s*a\(\)", elem.strip())
        if m:
            class_ids[idx] = m.group(1)

    def table_of(idx: int) -> str:
        cls = class_ids.get(idx)
        if cls is None:
            return u_elems[idx]
        path = FAP / f"{cls}.java"
        if not path.exists():
            return ""
        src = path.read_text(encoding="utf-8", errors="replace")
        anchor = re.search(r"at\[\]\s+b\s*=", src)
        if not anchor:
            return ""
        start = src.index("{", anchor.end())
        depth = 0
        for k in range(start, len(src)):
            if src[k] == "{":
                depth += 1
            elif src[k] == "}":
                depth -= 1
                if depth == 0:
                    return src[start + 1:k]
        return ""

    profiles = []
    name_to_profile = {}
    for idx, ecu in enumerate(au_names):
        pids = parse_at_table(table_of(idx), q, r_units, aj)
        if not pids:
            continue
        pid = class_ids.get(idx) or slug(ecu)
        category = au_cats[idx] if idx < len(au_cats) else 0
        for p in pids:
            p["name"] = display_name(p["srcName"])
            if not p["hint"]:
                p["hint"] = p["srcName"]
            p["hint"] = p["hint"][:180]
            p["unit"] = p["unit"].replace("℃", "°C").replace("℉", "°F")
        profiles.append({
            "id": pid,
            "title": f"{CATEGORY_NAMES[category] if category < len(CATEGORY_NAMES) else 'PSA'} · {ecu} ({len(pids)})",
            "ecu": ecu,
            "category": category,
            "categoryName": CATEGORY_NAMES[category] if category < len(CATEGORY_NAMES) else "PSA",
            "pids": pids,
        })
        name_to_profile[ecu] = pid

    # ------------------------------------------------------- reco identities
    reco: dict[int, str] = {}
    for fname in ("reco.crr", "reco1.crr"):
        for line in crr_text(ASSETS / fname).split("\n"):
            parts = line.split(";")
            if len(parts) < 2:
                continue
            try:
                key = int(parts[0], 16)
            except ValueError:
                continue
            reco[key] = parts[1].strip()

    by_profile: dict[str, list[str]] = {}
    unmapped: dict[str, int] = {}
    for key, ecu in reco.items():
        pid = name_to_profile.get(ecu)
        if pid is None:
            unmapped[ecu] = unmapped.get(ecu, 0) + 1
            continue
        by_profile.setdefault(pid, []).append(f"{key:06X}")

    catalog = {
        "version": 2,
        "note": "From FAP ECU maps (64 ECU). t/4 u/3 scale/5 cmd+8001. "
                "Names translated; srcName = FAP name, hint = FAP description.",
        "profiles": profiles,
    }
    OUT_CAT.parent.mkdir(parents=True, exist_ok=True)
    OUT_CAT.write_text(json.dumps(catalog, ensure_ascii=False, indent=1), encoding="utf-8")

    reco_json = {
        "version": 1,
        "note": "identity (3 bytes from 21FE:48..54 / 22F0FE:50..56) → profile id. "
                "Источник: FAP reco.crr + reco1.crr.",
        "identities": {pid: ",".join(sorted(keys)) for pid, keys in sorted(by_profile.items())},
        "byName": dict(sorted(name_to_profile.items())),
    }
    OUT_RECO.write_text(json.dumps(reco_json, ensure_ascii=False, indent=1), encoding="utf-8")

    total = sum(len(p["pids"]) for p in profiles)
    covered = sum(len(v) for v in by_profile.values())
    dtc_count = gen_dtc({p["ecu"] for p in profiles})
    print(f"карт: {len(profiles)} (классовых {len(class_ids)}, inline {len(profiles) - len(class_ids)})")
    print(f"PID: {total}")
    print(f"identity: {covered}/{len(reco)} покрыто, без карты: {sum(unmapped.values())} ({list(unmapped)[:3]})")
    print(f"DTC PSA: {dtc_count} кодов")
    print(f"→ {OUT_CAT.relative_to(ROOT)}")
    print(f"→ {OUT_RECO.relative_to(ROOT)}")
    print(f"→ {OUT_DTC.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
