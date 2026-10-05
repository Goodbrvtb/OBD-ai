#!/usr/bin/env python3
"""Generate assets/psa_oem_catalog.json from decompiled FAP ECU maps.

Runtime transforms (from FAP au.java):
  hexStart = t / 4
  hexEnd   = u / 3
  scale    = y / 5
  cmd     += "8001" unless R-prefix / special
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
FAP = ROOT / "_fap_apk" / "jadx" / "sources" / "com" / "fap" / "c" / "fap"
AJ = ROOT / "_fap_apk" / "jadx" / "sources" / "android" / "support" / "v7" / "a" / "a.java"
OUT = ROOT / "app" / "src" / "main" / "assets" / "psa_oem_catalog.json"

SKIP_FILES = {
    "at.java", "au.java", "aq.java", "av.java", "aw.java", "ax.java",
    "MainActivity.java", "SettingsActivity.java", "StatsActivity.java",
    "HelpActivity.java", "CrashLogsActivity.java", "ReadLogsActivity.java",
    "LayoutActivity.java", "FAPApplication.java", "R.java", "TextProgress.java",
    "a.java", "b.java", "c.java", "e.java",
}

# Display names without FAP branding
NAME_MAP = {
    "FAPpressure": "ΔP фильтра",
    "FAPtemp": "Темп. газов фильтра",
    "FAPsoot": "Сажа в фильтре",
    "FAPcinder": "Зола / cinder",
    "FAPdeposits": "Отложения аддитива",
    "FAPlife": "Пробег фильтра",
    "FAP life": "Пробег фильтра",
    "FAPlifeLeft": "Остаток ресурса фильтра",
    "FAPAdditiveRemain": "Аддитив остаток",
    "FAPAdditiveVol": "Объём бачка аддитива",
    "LastRegen": "С регенерации",
    "Avg10regen": "Средн. 10 реген.",
    "REGEN": "REGEN активна",
    "EQUIP": "EQUIP (нагрузка реген.)",
    "Coolant": "Темп. ОЖ",
    "FuelTemp": "Темп. топлива",
    "FanSpeed": "Вентилятор",
    "Battery": "АКБ",
    "AirFlowSensor": "ДМРВ темп.",
    "AirManifold": "Темп. коллектора",
    "AirCPress": "Давление кондиционера",
    "Revs": "Обороты",
    "TurboInstr": "Турбо задатчик",
    "Turbopress": "Турбо давление",
    "AccelPedalPos": "Педаль газа",
    "Gear": "Передача",
    "Speed": "Скорость",
    "AirFlowInstr": "Расход воздуха задатчик",
    "AirFlow": "Расход воздуха",
    "TurboGeomInstr": "Геометрия турбо задатчик",
    "AirMixerInstr": "Смеситель воздуха задатчик",
    "AirMixer": "Смеситель воздуха",
    "EGRposInstr": "EGR задатчик",
    "EGRpos": "EGR положение",
    "EGRbypassInstr": "EGR bypass задатчик",
    "EGRbypassPos": "EGR bypass",
    "TurboOCR": "Турбо OCR",
    "O2mixture": "O2 смесь",
    "O2heating": "O2 нагрев",
    "02heating": "O2 нагрев",
    "FuelFlowReg": "Регулятор топлива",
    "InjFlow": "Поток впрыска",
    "FuelPress": "Давление топлива",
    "FuelPressInstr": "Давление топлива задатчик",
    "OilPress": "Давление масла",
    "OilPressInstr": "Давление масла задатчик",
    "AlternatorTemp": "Темп. генератора",
    "AlternatorCurrent": "Ток генератора",
    "AlternatorCharge": "Заряд генератора",
    "OilPumpValve": "Клапан масл. насоса",
    "ECUtemp": "Темп. ЭБУ",
    "KnockSensor": "Датчик детонации",
    "KnockSensorThr": "Порог детонации",
}


def load_q_table(at_src: str) -> dict[int, str]:
    # Will decrypt via precomputed dump Q table
    return {}


def load_q_from_dump() -> dict[int, str]:
    dump = (ROOT / "docs" / "fap_oem_pids_decrypted.txt").read_text(encoding="utf-8", errors="replace")
    q: dict[int, str] = {}
    for line in dump.splitlines():
        m = re.match(r"Q\[(\d+)\]\s+\S+\s+=>\s+(\S+)", line)
        if m:
            q[int(m.group(1))] = m.group(2)
    return q


def load_r_from_dump() -> dict[int, str]:
    """R units from at.java via decrypt dump isn't listed; parse units from dump rows later.
    For generation we decrypt Q only; R resolved from dump Unique or hardcoded common.
    """
    # Parse R from at.java encrypted — use dump PID units instead by resolving at parse via dump file.
    return {}


def load_aj_constants() -> dict[str, int]:
    if not AJ.exists():
        return {}
    text = AJ.read_text(encoding="utf-8", errors="replace")
    out: dict[str, int] = {}
    for m in re.finditer(
        r"AppCompatTheme_(\w+)\s*=\s*(\d+)",
        text,
    ):
        out[f"a.j.AppCompatTheme_{m.group(1)}"] = int(m.group(2))
        out[f"AppCompatTheme_{m.group(1)}"] = int(m.group(2))
    return out


def display_name(name: str) -> str:
    name = name.strip()
    if name in NAME_MAP:
        return NAME_MAP[name]
    # strip FAP prefix case-insensitively
    cleaned = re.sub(r"(?i)^fap\s*", "", name).strip()
    if cleaned and cleaned != name:
        return NAME_MAP.get(cleaned, cleaned)
    return name


def resolve_int(tok: str, aj: dict[str, int]) -> int | None:
    tok = tok.strip()
    if re.fullmatch(r"-?\d+", tok):
        return int(tok)
    if tok in aj:
        return aj[tok]
    m = re.search(r"AppCompatTheme_\w+", tok)
    if m and m.group(0) in aj:
        return aj[m.group(0)]
    if tok.startswith("a.j.") and tok[4:] in aj:
        return aj[tok[4:]]
    return None


def resolve_cmd(tok: str, q: dict[int, str]) -> str | None:
    tok = tok.strip()
    m = re.fullmatch(r"at\.Q\[(\d+)\]|Q\[(\d+)\]", tok)
    if m:
        idx = int(m.group(1) or m.group(2))
        return q.get(idx)
    if tok.startswith('"') and tok.endswith('"'):
        return tok[1:-1]
    return None


AT_CTOR = re.compile(
    r"new\s+at\s*\(\s*"
    r"(\d+)\s*,\s*"  # type
    r'"([^"]+)"\s*,\s*"([^"]+)"\s*,\s*'  # enc name/desc (ignored — use dump decrypt via Q path)
    r"(at\.Q\[\d+\]|Q\[\d+\]|\"[^\"]+\")\s*,\s*"  # cmd
    r"(at\.R\[\d+\]|R\[\d+\]|\"[^\"]+\")\s*,\s*"  # unit token
    r"([^,]+)\s*,\s*"  # bit t
    r"([^,]+)\s*,\s*"  # bit u
    r"(at\.S\[\d+\]|S\[\d+\]|\"[^\"]+\")\s*,\s*"
    r"(at\.T\[\d+\]|T\[\d+\]|\"[^\"]+\")\s*,\s*"
    r"([0-9.eE+-]+)d?\s*,\s*"  # scale
    r"(-?\d+)\s*,\s*"  # max
    r"(-?\d+)",  # offset
)


def parse_names_from_dump_for_ecu() -> list[dict]:
    """Fallback: use corrected dump globally as one flat unique set — not ideal."""
    return []


def decrypt_name_desc_from_dump_index() -> dict[tuple[str, int, int], tuple[str, str, str]]:
    """Map (cmd_raw, bitHi/4, bitLo/4) -> (name, unit, desc) from existing dump (wrong u/4 but name ok)."""
    dump = (ROOT / "docs" / "fap_oem_pids_decrypted.txt").read_text(encoding="utf-8", errors="replace")
    # Also build by (cmd, name) as secondary
    by_cmd_bits: dict[tuple[str, int, int], tuple[str, str, str]] = {}
    for line in dump.splitlines():
        m = re.match(
            r"\S+\s+type=\d+\s+cmd=(\S+)\s+name=(\S+)\s+unit=(\S*)\s+bits=(\d+)\.\.(\d+)\s+scale=",
            line,
        )
        if not m:
            continue
        cmd, name, unit, bhi, blo = m.group(1), m.group(2), m.group(3), int(m.group(4)), int(m.group(5))
        desc = line.split("|", 1)[-1].strip() if "|" in line else ""
        by_cmd_bits[(cmd, bhi, blo)] = (name, unit, desc)
    return by_cmd_bits


# Minimal unit table from dump Unique / common R indices — filled by parsing dump rows' units
def build_unit_lookup() -> dict[tuple[str, str], str]:
    """(cmd, name) -> unit from dump."""
    dump = (ROOT / "docs" / "fap_oem_pids_decrypted.txt").read_text(encoding="utf-8", errors="replace")
    out: dict[tuple[str, str], str] = {}
    for line in dump.splitlines():
        m = re.match(
            r"\S+\s+type=\d+\s+cmd=(\S+)\s+name=(\S+)\s+unit=(\S*)\s+bits=",
            line,
        )
        if m:
            out[(m.group(1), m.group(2))] = m.group(3)
    return out


def finalize_cmd(cmd: str) -> str | None:
    if not cmd or cmd.startswith("ERR"):
        return None
    if cmd.startswith("R"):
        return cmd[1:]
    # specials that don't get 8001 — Mode 22 style already long, or 17FF00
    if cmd.startswith("22") or cmd.startswith("17") or len(cmd) > 6:
        return cmd
    if cmd.endswith("8001"):
        return cmd
    return cmd + "8001"


def parse_ecu_file(path: Path, q: dict[int, str], aj: dict[str, int], units: dict[tuple[str, str], str], names_bits) -> list[dict]:
    src = path.read_text(encoding="utf-8", errors="replace")
    # Only ECU map classes with sensor arrays
    if "new at(" not in src:
        return []
    if "at[]" not in src and "at []" not in src:
        # still allow
        pass

    pids = []
    for m in AT_CTOR.finditer(src):
        typ = int(m.group(1))
        cmd_raw = resolve_cmd(m.group(4), q)
        if not cmd_raw:
            continue
        t = resolve_int(m.group(6), aj)
        u = resolve_int(m.group(7), aj)
        if t is None or u is None:
            continue
        scale_raw = float(m.group(10))
        offset = int(m.group(12))
        hex_start = t // 4
        hex_end = u // 3
        if hex_end <= hex_start:
            continue
        scale = scale_raw / 5.0
        cmd = finalize_cmd(cmd_raw)
        if not cmd:
            continue
        # name from dump by (cmd without 8001, bits as dump stored both/4)
        dump_cmd = cmd_raw[1:] if cmd_raw.startswith("R") else cmd_raw
        key = (dump_cmd, t // 4, u // 4)  # dump used u/4
        name, unit, desc = names_bits.get(key, (None, "", ""))
        if not name:
            # try match by cmd only closest — skip unnamed
            # decrypt name from enc blob not available here; use placeholder
            continue
        if name in ("ECU", "Test", "Errors"):
            continue
        unit = units.get((dump_cmd, name), unit)
        if unit in ("℃", "℃"):
            unit = "°C"
        if unit == "mL":
            unit = "мл"
        pids.append({
            "command": cmd.upper(),
            "name": display_name(name),
            "unit": unit,
            "hexStart": hex_start,
            "hexEnd": hex_end,
            "scale": scale,
            "offset": offset,
            "type": typ,
            "hint": desc.replace("FAP", "фильтр").replace("fap", "фильтр"),
            "srcName": name,
        })
    return pids


def main() -> int:
    if not FAP.exists():
        print("Missing FAP jadx sources", file=sys.stderr)
        return 1
    q = load_q_from_dump()
    aj = load_aj_constants()
    units = build_unit_lookup()
    names_bits = decrypt_name_desc_from_dump_index()
    print(f"Q={len(q)} aj={len(aj)} nameKeys={len(names_bits)}")

    profiles = []
    for path in sorted(FAP.glob("*.java")):
        if path.name in SKIP_FILES:
            continue
        pids = parse_ecu_file(path, q, aj, units, names_bits)
        if len(pids) < 3:
            continue
        # dedupe by (command, name, hexStart, hexEnd)
        seen = set()
        uniq = []
        for p in pids:
            k = (p["command"], p["name"], p["hexStart"], p["hexEnd"])
            if k in seen:
                continue
            seen.add(k)
            uniq.append(p)
        profiles.append({
            "id": path.stem,
            "title": f"PSA OEM · {path.stem} ({len(uniq)})",
            "pids": uniq,
        })
        print(f"  {path.name}: {len(uniq)} pids")

    # Also build a merged "all unique by preferred diesel keys" fallback profile from largest diesel-like
    # Prefer profile with FAPpressure / ΔP
    profiles.sort(key=lambda p: -len(p["pids"]))
    catalog = {
        "version": 1,
        "note": "Generated from FAP ECU maps. Indices: t/4, u/3, scale/5, cmd+8001.",
        "profiles": profiles,
    }
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(catalog, ensure_ascii=False, indent=2), encoding="utf-8")
    total = sum(len(p["pids"]) for p in profiles)
    print(f"Wrote {OUT} profiles={len(profiles)} pids={total}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
