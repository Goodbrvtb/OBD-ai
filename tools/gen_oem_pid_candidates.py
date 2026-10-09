#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Этап 3: OEM-наборы Mode 22 в профилях assets/ecu_profiles.

Две части:
1. Стандартные DID идентификации (ISO 14229-1, Annex C) — их читает любой UDS-блок,
   поэтому они добавляются во все профили и по ним же идёт детект Mode 22.
2. Брендовые наборы live-data (Mode 22) — DID не подтверждены на конкретной машине,
   поэтому помечаются `candidate: true` и «не проверено» в имени: UI и контекст AI
   видят, что значение неверифицировано.

Скрипт идемпотентный: повторный запуск не дублирует DID и не меняет уже добавленное.
Запуск: python tools/gen_oem_pid_candidates.py
"""

from __future__ import annotations

import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROFILES_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "ecu_profiles")
INDEX = os.path.join(PROFILES_DIR, "index.json")

# --- 1. Стандартные DID идентификации ISO 14229-1 (Annex C) -------------------
# Общие для всех UDS-профилей: отвечает любой блок, поддерживающий сервис 0x22.
STANDARD_IDENTITY = [
    ("22F187", "ПО ЭБУ: номер по каталогу (F187)", 4,
     "ISO 14229 DID F187 — идентификация ПО ЭБУ."),
    ("22F18C", "Серийный номер ЭБУ (F18C)", 4,
     "ISO 14229 DID F18C — серийный номер блока."),
    ("22F190", "VIN по UDS (F190)", 4,
     "ISO 14229 DID F190 — VIN. Дополняет Mode 09 PID 0902."),
    ("22F191", "Аппаратный номер ЭБУ (F191)", 4,
     "ISO 14229 DID F191 — номер железа блока."),
    ("22F188", "Версия ПО ЭБУ (F188)", 4,
     "ISO 14229 DID F188 — версия/номер ПО производителя."),
    ("22F18B", "Дата выпуска ЭБУ (F18B)", 4,
     "ISO 14229 DID F18B — дата производства блока (BCD)."),
    ("22F194", "ПО поставщика ЭБУ (F194)", 4,
     "ISO 14229 DID F194 — номер ПО поставщика (Bosch/Continental/…)."),
    ("22F197", "Название системы / тип двигателя (F197)", 4,
     "ISO 14229 DID F197 — системное имя или тип двигателя."),
]

# По этим DID идёт детект Mode 22: остальные читаются только по запросу.
CORE_DETECT = ["22F187", "22F18C", "22F190", "22F191"]

CANDIDATE_SUFFIX = " · не проверено"
CANDIDATE_HINT_PREFIX = "OEM-кандидат: "

# --- 2. Брендовые наборы live-data (кандидаты) --------------------------------
# Механизм стандартный: SAE J1979-2 (OBDonUDS) и ISO 27145-2 зеркалят PID'ы Mode 01
# в DID-диапазон F400–F5FF: DID = 0xF400 + PID, читается обычным сервисом 0x22,
# кодирование данных совпадает с Mode 01. Поддержка опциональна для каждого ЭБУ
# (есть проверенный случай, когда блок отвечает 7F 22 31 на все F4xx), поэтому
# набор помечается candidate=true и «не проверено».
#
# Формат записи: (command, name, unit, bytes, scale, offset, signed, hint)
MIRROR_DIDS = [
    ("22F404", "Нагрузка (OBD-on-UDS)", "%", 1, 100 / 255, 0, False,
     "J1979-2: 0xF400 + PID 0x04."),
    ("22F405", "Темп. охл. жидкости (OBD-on-UDS)", "°C", 1, 1, -40, False,
     "J1979-2: 0xF400 + PID 0x05."),
    ("22F406", "STFT банк 1 (OBD-on-UDS)", "%", 1, 100 / 128, -100, False,
     "J1979-2: 0xF400 + PID 0x06."),
    ("22F407", "LTFT банк 1 (OBD-on-UDS)", "%", 1, 100 / 128, -100, False,
     "J1979-2: 0xF400 + PID 0x07."),
    ("22F40B", "MAP (OBD-on-UDS)", "кПа", 1, 1, 0, False,
     "J1979-2: 0xF400 + PID 0x0B."),
    ("22F40C", "Обороты (OBD-on-UDS)", "RPM", 2, 0.25, 0, False,
     "J1979-2: 0xF400 + PID 0x0C."),
    ("22F40D", "Скорость (OBD-on-UDS)", "км/ч", 1, 1, 0, False,
     "J1979-2: 0xF400 + PID 0x0D."),
    ("22F40E", "УОЗ (OBD-on-UDS)", "°", 1, 0.5, -64, False,
     "J1979-2: 0xF400 + PID 0x0E."),
    ("22F40F", "Темп. впуска (OBD-on-UDS)", "°C", 1, 1, -40, False,
     "J1979-2: 0xF400 + PID 0x0F."),
    ("22F410", "MAF (OBD-on-UDS)", "г/с", 2, 0.01, 0, False,
     "J1979-2: 0xF400 + PID 0x10."),
    ("22F411", "Дроссель (OBD-on-UDS)", "%", 1, 100 / 255, 0, False,
     "J1979-2: 0xF400 + PID 0x11."),
    ("22F41F", "Время работы (OBD-on-UDS)", "сек", 2, 1, 0, False,
     "J1979-2: 0xF400 + PID 0x1F."),
    ("22F42F", "Уровень топлива (OBD-on-UDS)", "%", 1, 100 / 255, 0, False,
     "J1979-2: 0xF400 + PID 0x2F."),
    ("22F433", "Барометр (OBD-on-UDS)", "кПа", 1, 1, 0, False,
     "J1979-2: 0xF400 + PID 0x33."),
    ("22F442", "Напряжение бортсети (OBD-on-UDS)", "В", 2, 0.001, 0, False,
     "J1979-2: 0xF400 + PID 0x42."),
    ("22F446", "Темп. воздуха снаружи (OBD-on-UDS)", "°C", 1, 1, -40, False,
     "J1979-2: 0xF400 + PID 0x46."),
    ("22F452", "Этанол в топливе (OBD-on-UDS)", "%", 1, 100 / 255, 0, False,
     "J1979-2: 0xF400 + PID 0x52."),
    ("22F459", "Давление в рампе абс. (OBD-on-UDS)", "кПа", 2, 10, 0, False,
     "J1979-2: 0xF400 + PID 0x59."),
    ("22F45C", "Темп. масла (OBD-on-UDS)", "°C", 1, 1, -40, False,
     "J1979-2: 0xF400 + PID 0x5C."),
    ("22F45E", "Расход топлива (OBD-on-UDS)", "л/ч", 2, 0.05, 0, False,
     "J1979-2: 0xF400 + PID 0x5E."),
    ("22F4A6", "Пробег (OBD-on-UDS)", "км", 4, 0.1, 0, False,
     "J1979-2: 0xF400 + PID 0xA6."),
    ("22F810", "Признак OBD-on-UDS (F810)", "", 1, 1, 0, False,
     "Ответ на 0xF810 = ЭБУ поддерживает J1979-2 (значение не декодируется)."),
]

# Профили старых платформ (KWP2000/ранний CAN): им OBD-on-UDS не добавляем —
# у PSA live-data идёт через свою OEM-карту Mode 21, у ВАЗ/GM — через Mode 01.
LEGACY_PROFILES = {"psa_diesel", "psa_petrol", "vaz_bosch", "vw_vag", "audi_vag"}


def candidates_for(profile_id: str) -> list[tuple]:
    if profile_id in LEGACY_PROFILES:
        return []
    return MIRROR_DIDS


def pid_object(entry):
    command, name, unit, bytes_, scale, offset, signed, hint = entry
    return {
        "command": command.upper(),
        "name": name,
        "unit": unit,
        "bytes": bytes_,
        "decode": "MODE22",
        "scale": scale,
        "offset": offset,
        "signed": signed,
        "hint": hint,
    }


def standard_entry(did, name, bytes_):
    return {
        "command": did.upper(),
        "name": name,
        "unit": "",
        "bytes": bytes_,
        "decode": "MODE22",
        "scale": 1,
        "offset": 0,
        "signed": False,
        "hint": "",
    }


def apply_standard(profile):
    """Добавляет стандартные DID в профиль. Возвращает число добавленных."""
    hints = {did: hint for did, _, _, hint in STANDARD_IDENTITY}
    have = {p["command"].upper() for p in profile["pids"]}
    added = 0
    for did, name, bytes_ in [(d, n, b) for d, n, b, _ in STANDARD_IDENTITY]:
        if did.upper() in have:
            continue
        entry = standard_entry(did, name, bytes_)
        entry["hint"] = hints[did]
        profile["pids"].append(entry)
        have.add(did.upper())
        added += 1
    detect = [c.upper() for c in profile.get("detectCommands", [])]
    for did in CORE_DETECT:
        if did.upper() not in detect:
            profile.setdefault("detectCommands", []).append(did.upper())
    return added


def apply_candidates(profile, entries):
    """Добавляет брендовые DID-кандидаты (candidate=true). Возвращает число добавленных."""
    if not entries:
        return 0
    have = {p["command"].upper() for p in profile["pids"]}
    added = 0
    for entry in entries:
        obj = pid_object(entry)
        if obj["command"] in have:
            continue
        obj["name"] = obj["name"] + CANDIDATE_SUFFIX
        obj["hint"] = CANDIDATE_HINT_PREFIX + obj["hint"]
        obj["candidate"] = True
        profile["pids"].append(obj)
        have.add(obj["command"])
        added += 1
    return added


def main():
    with open(INDEX, encoding="utf-8-sig") as fh:
        index = json.load(fh)

    total_std = 0
    total_cand = 0
    for name in index["profiles"]:
        path = os.path.join(PROFILES_DIR, name)
        with open(path, encoding="utf-8-sig") as fh:
            profile = json.load(fh)
        std = apply_standard(profile)
        cand = apply_candidates(profile, candidates_for(profile["id"]))
        if std or cand:
            with open(path, "w", encoding="utf-8", newline="\n") as fh:
                json.dump(profile, fh, indent=2, ensure_ascii=False)
                fh.write("\n")
        total_std += std
        total_cand += cand
        if std or cand:
            print(f"{name:24s} +{std} стандартных DID, +{cand} кандидатов")
    print(f"Итого: +{total_std} стандартных DID, +{total_cand} кандидатов "
          f"в {len(index['profiles'])} профилях")


if __name__ == "__main__":
    main()
