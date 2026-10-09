"""Генератор каталогов марок и профилей идентификации ЭБУ.

Источники данных — только открытые спецификации и общеизвестные факты:
* адресация блоков — стандартное распределение ISO 15765-4 (7E0..7E7, ответы 7E8..7EF);
* DID идентификации — стандартные идентификаторы ISO 14229 (F190, F187, F18C, F191);
* WMI из VIN — публичные коды производителей.

Проверенных OEM-адресов (расширенная адресация) и заводских Mode 22 PID здесь нет:
такие данные добавляются вручную после проверки на конкретной машине.

Запуск:  python tools/gen_brand_catalogs.py
"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")
VEHICLES = os.path.join(ASSETS, "vehicles")
ECU = os.path.join(ASSETS, "ecu_profiles")

# Уже существующие каталоги: их файлы не перезаписываем, порядок в индексе сохраняем.
# В index.json имена записаны с суффиксом .json — загрузчики ищут файл как "vehicles/<имя>".
EXISTING_BRANDS = ["generic.json", "psa.json", "vw.json", "audi.json", "vaz.json"]
EXISTING_PROFILES = [
    "generic_uds.json", "psa_diesel.json", "vw_vag.json", "audi_vag.json", "vaz_bosch.json"
]

# WMI, уже занятые существующими каталогами — новые марки их не переиспользуют.
TAKEN_WMI = {
    "VF3", "VF7", "VR3", "VR7", "UU1", "W0L", "W0V", "1C4", "VS7",   # PSA
    "WVW", "WV1", "WV2", "WV3", "AAV", "1VW", "3VW", "9BW",           # VW
    "WAU", "TRU", "WA1", "WUA", "93A", "99A",                          # Audi
    "XTA", "X960", "X9L", "X9F", "XTT", "Z8T",                         # ВАЗ
}

# --- семейства профилей идентификации ЭБУ -------------------------------------

FAMILIES = {
    "psa_petrol": ("PSA / Stellantis petrol",
                   "Профиль для бензиновых ЭБУ PSA: стандартные DID идентификации (F190/F187/F18C/F191). "
                   "Без дизельных подсказок по DPF — при NO DATA остаётся Mode 01."),
    "vag_uds": ("VAG (VW / Skoda / Seat / Porsche)",                "Идентификация блоков VAG: стандартные DID F190/F187/F18C/F191. "
                "У VAG часть блоков отвечает только по расширенной адресации — при NO DATA остаётся Mode 01."),
    "bmw_uds": ("BMW / Mini",
                "Идентификация блоков BMW и Mini по стандартным DID (F190/F187/F18C/F191). "
                "На части блоков нужен переход в диагностическую сессию."),
    "mercedes_uds": ("Mercedes-Benz / Smart",
                     "Идентификация блоков Mercedes-Benz: стандартные DID. "
                     "На части ЭБУ ответ приходит только с расширенным адресом."),
    "gm_uds": ("GM (Opel / Chevrolet / Cadillac / GMC / Holden)",
               "Идентификация блоков GM: стандартные DID F190/F187/F18C/F191. "
               "Часть платформ отвечает только на Mode 09."),
    "ford_uds": ("Ford / Lincoln",
                 "Идентификация блоков Ford: стандартные DID. "
                 "Моторные ЭБУ отвечают на 7E0, коробки и ABS — по расширенной адресации."),
    "toyota_uds": ("Toyota / Lexus",
                   "Идентификация блоков Toyota и Lexus: стандартные DID. "
                   "На части моделей запросы Mode 22 требуют сессию 10 03."),
    "nissan_uds": ("Nissan / Infiniti / Datsun",
                   "Идентификация блоков Nissan: стандартные DID. "
                   "Кузовные блоки чаще отвечают по расширенному адресу."),
    "honda_uds": ("Honda / Acura",
                  "Идентификация блоков Honda и Acura: стандартные DID. "
                  "На части моделей перед Mode 22 нужна диагностическая сессия."),
    "hyundai_kia_uds": ("Hyundai / Kia / Genesis",
                        "Идентификация блоков Hyundai и Kia: стандартные DID. "
                        "Моторные ЭБУ отвечают на 7E0, остальные — по расширенной адресации."),
    "renault_uds": ("Renault / Dacia",
                    "Идентификация блоков Renault и Dacia: стандартные DID. "
                    "Кузовные блоки часто требуют сессию и расширенный адрес."),
    "stellantis_uds": ("Stellantis (Fiat / Alfa / Lancia / Jeep / Chrysler / Dodge)",
                       "Идентификация блоков Stellantis: стандартные DID. "
                       "Моторные ЭБУ на 7E0, кузовные — по расширенной адресации."),
    "jlr_uds": ("Jaguar / Land Rover",
                "Идентификация блоков Jaguar и Land Rover: стандартные DID. "
                "Перед чтением части блоков нужна диагностическая сессия."),
    "volvo_uds": ("Volvo",
                  "Идентификация блоков Volvo: стандартные DID. "
                  "Часть ЭБУ отвечает только после сессии 10 03."),
    "mazda_uds": ("Mazda",
                  "Идентификация блоков Mazda: стандартные DID. "
                  "Моторные ЭБУ отвечают на 7E0, остальные — по расширенному адресу."),
    "mitsubishi_uds": ("Mitsubishi",
                       "Идентификация блоков Mitsubishi: стандартные DID. "
                       "На части моделей Mode 22 доступен только в сессии."),
    "subaru_uds": ("Subaru",
                   "Идентификация блоков Subaru: стандартные DID. "
                   "Кузовные и трансмиссионные блоки — по расширенной адресации."),
    "suzuki_uds": ("Suzuki",
                   "Идентификация блоков Suzuki: стандартные DID. "
                   "На части моделей применим только Mode 09."),
    "ssangyong_uds": ("SsangYong / KGM",
                      "Идентификация блоков SsangYong и KGM: стандартные DID. "
                      "Моторные ЭБУ отвечают на 7E0."),
    "china_uds": ("Китайские марки (Haval, Chery, Geely, BYD, Changan и др.)",
                  "Идентификация блоков китайских марок: стандартные DID. "
                  "Наборы DID сильно зависят от платформы — при NO DATA остаётся Mode 01."),
    "ru_uds": ("Российские марки (ГАЗ, УАЗ, Москвич, Ravon, ZAZ)",
               "Идентификация блоков российских марок: стандартные DID. "
               "Часть ЭБУ отвечает только на Mode 09."),
}

# id марки, заголовок, WMI, описание, семейство профиля
BRANDS = [
    ("skoda", "Škoda", ["TMB"], "Skoda: MQB и PQ. Диагностика по стандартной адресации.", "vag_uds"),
    ("seat", "SEAT", ["VSS"], "SEAT: MQB и PQ. Диагностика по стандартной адресации.", "vag_uds"),
    ("cupra", "CUPRA", [], "CUPRA: отдельные модели и производные MQB.", "vag_uds"),
    ("porsche", "Porsche", ["WP0", "WP1"], "Porsche: CAN-диагностика моторных блоков.", "vag_uds"),

    ("bmw", "BMW", ["WBA", "WBS", "WBY", "5UX"], "BMW: моторные и кузовные блоки, CAN.", "bmw_uds"),
    ("mini", "MINI", ["WMW"], "MINI: платформы BMW.", "bmw_uds"),

    ("mercedes", "Mercedes-Benz", ["WDB", "WDD", "WDC", "W1K", "W1N", "4JG"],
     "Mercedes-Benz: легковые и коммерческие, CAN.", "mercedes_uds"),
    ("smart", "Smart", ["WME"], "Smart: городские модели.", "mercedes_uds"),

    ("opel", "Opel", [], "Opel: собственные платформы и автомобили после PSA.", "gm_uds"),
    ("chevrolet", "Chevrolet", ["1G1", "2G1", "3G1", "KL1"], "Chevrolet: глобальные платформы.", "gm_uds"),
    ("cadillac", "Cadillac", ["1G6"], "Cadillac: платформы GM.", "gm_uds"),
    ("gmc", "GMC", ["1GT", "1GK"], "GMC: пикапы и внедорожники.", "gm_uds"),
    ("holden", "Holden", ["6G1", "6H8"], "Holden: австралийские платформы GM.", "gm_uds"),
    ("daewoo", "Daewoo", [], "Daewoo: узбекская и корейская сборка.", "gm_uds"),

    ("ford", "Ford", ["WF0", "1FA", "2FM", "3FA", "VS6"], "Ford: легковые, коммерческие, пикапы.", "ford_uds"),
    ("lincoln", "Lincoln", ["5LM", "1LN"], "Lincoln: премиальные платформы Ford.", "ford_uds"),

    ("toyota", "Toyota", ["JTD", "JTM", "SB1", "VNK", "4T1", "5TD"],
     "Toyota: легковые, внедорожники, гибриды.", "toyota_uds"),
    ("lexus", "Lexus", ["JTH", "JTJ", "58A"], "Lexus: премиальные платформы Toyota.", "toyota_uds"),

    ("nissan", "Nissan", ["JN1", "JN6", "SJN", "1N4", "3N1", "5N1"],
     "Nissan: легковые и внедорожники.", "nissan_uds"),
    ("infiniti", "Infiniti", ["JNK"], "Infiniti: премиальные платформы Nissan.", "nissan_uds"),
    ("datsun", "Datsun", [], "Datsun: бюджетные модели Nissan.", "nissan_uds"),

    ("honda", "Honda", ["JHM", "1HG", "2HG", "3HG", "SHH"], "Honda: легковые, кроссоверы, гибриды.", "honda_uds"),
    ("acura", "Acura", ["JH4", "19U"], "Acura: премиальные платформы Honda.", "honda_uds"),

    ("hyundai", "Hyundai", ["KMH", "KM8", "5NP", "5NM"], "Hyundai: легковые, кроссоверы, гибриды.", "hyundai_kia_uds"),
    ("kia", "Kia", ["KNA", "KND", "5XY", "U5Y"], "Kia: легковые, кроссоверы, гибриды.", "hyundai_kia_uds"),
    ("genesis", "Genesis", [], "Genesis: премиальные платформы Hyundai.", "hyundai_kia_uds"),

    ("renault", "Renault", ["VF1", "VF6", "VF8"], "Renault: легковые, коммерческие, дизельные.", "renault_uds"),
    ("dacia", "Dacia", [], "Dacia: бюджетные платформы Renault.", "renault_uds"),

    ("fiat", "Fiat", ["ZFA", "ZFC"], "Fiat: легковые и коммерческие, дизельные.", "stellantis_uds"),
    ("alfa_romeo", "Alfa Romeo", ["ZAR"], "Alfa Romeo: легковые платформы Stellantis.", "stellantis_uds"),
    ("lancia", "Lancia", ["ZLA"], "Lancia: легковые платформы Fiat.", "stellantis_uds"),
    ("jeep", "Jeep", ["1J4", "1J8"], "Jeep: внедорожники, дизельные и бензиновые.", "stellantis_uds"),
    ("chrysler", "Chrysler", ["1C3", "2C3"], "Chrysler: североамериканские платформы.", "stellantis_uds"),
    ("dodge", "Dodge", ["1B3", "2B3"], "Dodge: североамериканские платформы.", "stellantis_uds"),

    ("jaguar", "Jaguar", ["SAJ"], "Jaguar: легковые платформы JLR.", "jlr_uds"),
    ("landrover", "Land Rover", ["SAL"], "Land Rover: внедорожники и кроссоверы.", "jlr_uds"),

    ("volvo", "Volvo", ["YV1", "YV4", "LVY"], "Volvo: легковые и кроссоверы.", "volvo_uds"),

    ("mazda", "Mazda", ["JM1", "JMZ", "3MZ", "4F2"], "Mazda: Skyactiv и прежние платформы.", "mazda_uds"),
    ("mitsubishi", "Mitsubishi", ["JA3", "JA4", "4A3", "4A4"], "Mitsubishi: легковые, внедорожники, дизельные.",
     "mitsubishi_uds"),
    ("subaru", "Subaru", ["JF1", "JF2", "4S3", "4S4"], "Subaru: оппозитные двигатели и CVT.", "subaru_uds"),
    ("suzuki", "Suzuki", ["JS2", "JS3", "TS2"], "Suzuki: легковые, кроссоверы, мото.", "suzuki_uds"),

    ("ssangyong", "SsangYong / KGM", ["KPA", "KPT"], "SsangYong и KGM: внедорожники, дизельные.", "ssangyong_uds"),

    ("haval", "Haval / Great Wall", ["LGW"], "Haval и Great Wall: кроссоверы и пикапы.", "china_uds"),
    ("chery", "Chery", ["LVV"], "Chery: кроссоверы, вариаторы и роботы.", "china_uds"),
    ("geely", "Geely", ["L6T"], "Geely: легковые и кроссоверы.", "china_uds"),
    ("byd", "BYD", ["LC0"], "BYD: ДВС и гибридные платформы.", "china_uds"),
    ("changan", "Changan", ["LS5"], "Changan: кроссоверы и легковые.", "china_uds"),
    ("exeed", "Exeed", [], "Exeed: премиальные платформы Chery.", "china_uds"),
    ("omoda", "Omoda", [], "Omoda: платформы Chery.", "china_uds"),
    ("jetour", "Jetour", [], "Jetour: кроссоверы платформы Chery.", "china_uds"),
    ("gac", "GAC", [], "GAC: легковые и кроссоверы.", "china_uds"),
    ("jac", "JAC", [], "JAC: легковые, коммерческие, дизельные.", "china_uds"),
    ("dongfeng", "Dongfeng", [], "Dongfeng: легковые и коммерческие.", "china_uds"),
    ("mg", "MG", [], "MG: легковые и кроссоверы.", "china_uds"),
    ("roewe", "Roewe", [], "Roewe: легковые платформы SAIC.", "china_uds"),
    ("brilliance", "Brilliance", [], "Brilliance: легковые и кроссоверы.", "china_uds"),
    ("lifan", "Lifan", [], "Lifan: легковые и кроссоверы.", "china_uds"),
    ("zotye", "Zotye", [], "Zotye: легковые и кроссоверы.", "china_uds"),

    ("gaz", "ГАЗ", [], "ГАЗ: коммерческие и легковые, бензин и дизель.", "ru_uds"),
    ("uaz", "УАЗ", [], "УАЗ: внедорожники и коммерческие.", "ru_uds"),
    ("moskvich", "Москвич", [], "Москвич: современные модели.", "ru_uds"),
    ("ravon", "Ravon", [], "Ravon: узбекские модели на платформе GM.", "ru_uds"),
    ("zaz", "ZAZ", [], "ZAZ: бюджетные модели.", "ru_uds"),
    ("belgee", "Belgee", [], "Belgee: модели на платформе Geely.", "ru_uds"),
]

# Стандартная адресация ISO 15765-4: запрос 7E0..7E7, ответ 7E8..7EF.
MODULES = [
    ("ecm", "Двигатель (ECM)", "Основной блок: Mode 01/03. Стандартная адресация 7E0/7E8.",
     "7E0", "7E8", "engine", True),
    ("broadcast", "Все ЭБУ (broadcast 7DF)", "Функциональный запрос ко всем блокам.",
     "7DF", "", "engine", True),
    ("tcm", "АКПП / CVT / робот (TCM)", "Коробка передач, 7E1/7E9. На части моделей адрес расширенный.",
     "7E1", "7E9", "tcm", True),
    ("abs", "ABS / ESP", "Тормозная система, 7E2/7EA. Набор PID урезан на многих марках.",
     "7E2", "7EA", "abs", False),
    ("srs", "Подушки (SRS)", "Airbag, 7E3/7EB. Доступ через ELM327 часто ограничен.",
     "7E3", "7EB", "srs", False),
    ("bcm", "BCM / кузов", "Кузовной блок, 7E5/7ED. На многих марках требуется расширенный адрес.",
     "7E5", "7ED", "bcm", False),
]

# Стандартные DID идентификации ISO 14229.
IDENTITY_PIDS = [
    ("22F190", "VIN по UDS (F190)", "Идентификация автомобиля через Mode 22. Дополняет 0902."),
    ("22F187", "ПО ЭБУ (F187)", "Идентификатор программного обеспечения блока."),
    ("22F18C", "Серийный номер ЭБУ (F18C)", "Серийный номер блока для истории работ."),
    ("22F191", "Аппаратная версия (F191)", "Идентификатор аппаратной части блока."),
]


def dump(path, data, crlf=False):
    text = json.dumps(data, ensure_ascii=False, indent=2)
    if crlf:
        text = text.replace("\n", "\r\n")
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(text + ("\r\n" if crlf else "\n"))


def main():
    os.makedirs(VEHICLES, exist_ok=True)
    os.makedirs(ECU, exist_ok=True)

    used = set(TAKEN_WMI)
    brand_files = list(EXISTING_BRANDS)
    profile_files = list(EXISTING_PROFILES)
    family_wmi = {}

    for brand_id, title, wmi, desc, family in BRANDS:
        clean = []
        for code in wmi:
            if code in used:
                print(f"  ! {brand_id}: WMI {code} уже занят — пропускаю")
                continue
            used.add(code)
            clean.append(code)
        family_wmi.setdefault(family, []).extend(clean)

        modules = [
            {
                "id": mid,
                "title": mtitle,
                "description": mdesc,
                "requestHeader": req,
                "responseFilter": resp,
                "pidSet": pidset,
                "supportsMode03Dtc": mode03,
            }
            for mid, mtitle, mdesc, req, resp, pidset, mode03 in MODULES
        ]
        dump(
            os.path.join(VEHICLES, f"{brand_id}.json"),
            {
                "id": brand_id,
                "title": title,
                "description": desc,
                "vinPrefixes": clean,
                "ecuProfileId": family,
                "modules": modules,
            },
            crlf=True,
        )
        brand_files.append(f"{brand_id}.json")

    for family, (title, desc) in FAMILIES.items():
        pids = [
            {
                "command": cmd,
                "name": name,
                "unit": "",
                "bytes": 4,
                "decode": "MODE22",
                "scale": 1,
                "offset": 0,
                "signed": False,
                "hint": hint,
            }
            for cmd, name, hint in IDENTITY_PIDS
        ]
        dump(
            os.path.join(ECU, f"{family}.json"),
            {
                "id": family,
                "title": title,
                "description": desc,
                "requestHeader": "7E0",
                "responseFilter": "7E8",
                "vinPrefixes": family_wmi.get(family, []),
                "detectCommands": [cmd for cmd, _, _ in IDENTITY_PIDS],
                "pids": pids,
            },
        )
        profile_files.append(f"{family}.json")

    dump(os.path.join(VEHICLES, "index.json"), {"brands": brand_files}, crlf=True)
    dump(os.path.join(ECU, "index.json"), {"profiles": profile_files})

    print(f"каталогов марок: {len(brand_files)}")
    print(f"профилей ЭБУ:    {len(profile_files)}")
    print(f"занятых WMI:     {len(used) - len(TAKEN_WMI)} новых")


if __name__ == "__main__":
    main()
