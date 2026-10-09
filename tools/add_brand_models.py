"""Добавляет уровень «модель → мотор/ЭБУ» в существующие каталоги марок.

Вставка текстовая: блок `models` добавляется сразу после строки "ecuProfileId",
остальной файл не перезаписывается (важно — в этих каталогах ручные адреса блоков).
Повторный запуск ничего не меняет.

Что за данные: модели/платформы и семейства ЭБУ — общеизвестные факты; протокол ELM327
указан там, где он реально отличается (KWP2000 у старых ЭБУ ВАЗ, CAN у новых).
Выбор семейства не подтверждается автоматически: в UI рядом с ним есть подсказка,
а «Авто» остаётся дефолтом.

Запуск:  python tools/add_brand_models.py
"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
VEHICLES = os.path.join(ROOT, "app", "src", "main", "assets", "vehicles")

CONFIRM = "Семейство ЭБУ выбрано по модели — при NO DATA вернитесь к «Авто»."

MODELS = {
    "psa": [
        {
            "id": "emp2",
            "title": "308 / 3008 / 508 (EMP2, 2013+)",
            "platform": "EMP2",
            "engines": [
                {"id": "hdi_edc17", "title": "Дизель 1.6 / 2.0 HDi — EDC17", "ecuProfileId": "psa_diesel", "fuel": "diesel", "protocolId": 6},
                {"id": "thp_med17", "title": "Бензин 1.6 THP — MED17.4.2", "ecuProfileId": "psa_petrol", "fuel": "petrol", "protocolId": 6},
            ],
        },
        {
            "id": "pf2",
            "title": "308 / C4 / C5 / Berlingo (PF2/PF3, 2004–2013)",
            "platform": "PF2 / PF3",
            "engines": [
                {"id": "hdi_edc16", "title": "Дизель 1.6 HDi — EDC16C34", "ecuProfileId": "psa_diesel", "fuel": "diesel", "protocolId": 6},
                {"id": "petrol_me7", "title": "Бензин 1.6 / 2.0 — ME7.4.4", "ecuProfileId": "psa_petrol", "fuel": "petrol", "protocolId": 6},
            ],
        },
    ],
    "vw": [
        {
            "id": "mqb",
            "title": "Golf 7 / Tiguan 2 / Octavia 3 (MQB)",
            "platform": "MQB",
            "engines": [
                {"id": "tsi_med17", "title": "Бензин TSI — MED17", "ecuProfileId": "vw_vag", "fuel": "petrol", "protocolId": 6},
                {"id": "tdi_edc17", "title": "Дизель TDI — EDC17", "ecuProfileId": "vw_vag", "fuel": "diesel", "protocolId": 6},
            ],
        },
        {
            "id": "pq",
            "title": "Golf 5/6, Passat B6/B7 (PQ35/PQ46)",
            "platform": "PQ35 / PQ46",
            "engines": [
                {"id": "tsi_med17", "title": "Бензин T(F)SI — MED17", "ecuProfileId": "vw_vag", "fuel": "petrol", "protocolId": 6},
                {"id": "tdi_edc16", "title": "Дизель TDI — EDC16", "ecuProfileId": "vw_vag", "fuel": "diesel", "protocolId": 6},
            ],
        },
    ],
    "audi": [
        {
            "id": "mlb",
            "title": "A4 / A5 / Q5 (MLB)",
            "platform": "MLB",
            "engines": [
                {"id": "tfsi_med17", "title": "Бензин TFSI — MED17", "ecuProfileId": "audi_vag", "fuel": "petrol", "protocolId": 6},
                {"id": "tdi_edc17", "title": "Дизель TDI — EDC17", "ecuProfileId": "audi_vag", "fuel": "diesel", "protocolId": 6},
            ],
        },
        {
            "id": "mqb_a3",
            "title": "A3 / Q3 (MQB)",
            "platform": "MQB",
            "engines": [
                {"id": "tfsi_med17", "title": "Бензин TFSI — MED17", "ecuProfileId": "audi_vag", "fuel": "petrol", "protocolId": 6},
                {"id": "tdi_edc17", "title": "Дизель TDI — EDC17", "ecuProfileId": "audi_vag", "fuel": "diesel", "protocolId": 6},
            ],
        },
    ],
    "vaz": [
        {
            "id": "vesta",
            "title": "Vesta / XRAY / Largus (2015+)",
            "platform": "Lada B / C",
            "engines": [
                {"id": "me17", "title": "1.6 / 1.8 16V — Bosch ME17.9.71 и М86", "ecuProfileId": "vaz_bosch", "fuel": "petrol", "protocolId": 6},
            ],
        },
        {
            "id": "granta",
            "title": "Granta / Kalina 2 / Priora (2011+)",
            "platform": "2190",
            "engines": [
                {"id": "me17", "title": "16V — Bosch ME17.9.71", "ecuProfileId": "vaz_bosch", "fuel": "petrol", "protocolId": 6},
                {"id": "m797", "title": "8V / 16V — Bosch M7.9.7 (Евро-2/3)", "ecuProfileId": "vaz_bosch", "fuel": "petrol",
                 "protocolId": 5, "note": "KWP2000 (fast init) вместо CAN."},
            ],
        },
        {
            "id": "samara",
            "title": "2110–2115 / Kalina 1 (2004–2013)",
            "platform": "2110",
            "engines": [
                {"id": "m797", "title": "Bosch M7.9.7", "ecuProfileId": "vaz_bosch", "fuel": "petrol", "protocolId": 5,
                 "note": "KWP2000 (fast init)."},
                {"id": "janvar", "title": "Январь 5.1 / 7.2 (Евро-2)", "ecuProfileId": "vaz_bosch", "fuel": "petrol",
                 "protocolId": 5, "note": "KWP2000, встречаются блоки с 5 baud init."},
            ],
        },
    ],
}


def render_models(models):
    lines = ['  "models": [']
    for mi, model in enumerate(models):
        lines.append("    {")
        lines.append(f'      "id": {json.dumps(model["id"])},')
        lines.append(f'      "title": {json.dumps(model["title"], ensure_ascii=False)},')
        lines.append(f'      "platform": {json.dumps(model["platform"], ensure_ascii=False)},')
        lines.append('      "engines": [')
        for ei, engine in enumerate(model["engines"]):
            parts = [f'"id": {json.dumps(engine["id"])}',
                     f'"title": {json.dumps(engine["title"], ensure_ascii=False)}',
                     f'"ecuProfileId": {json.dumps(engine["ecuProfileId"])}']
            if engine.get("fuel"):
                parts.append(f'"fuel": {json.dumps(engine["fuel"])}')
            if engine.get("protocolId"):
                parts.append(f'"protocolId": {engine["protocolId"]}')
            if engine.get("note"):
                parts.append(f'"note": {json.dumps(engine["note"], ensure_ascii=False)}')
            tail = "" if ei == len(model["engines"]) - 1 else ","
            lines.append("        { " + ", ".join(parts) + " }" + tail)
        lines.append("      ]")
        tail = "" if mi == len(models) - 1 else ","
        lines.append("    }" + tail)
    lines.append("  ],")
    return lines


def main():
    for brand_id, models in MODELS.items():
        path = os.path.join(VEHICLES, f"{brand_id}.json")
        text = open(path, encoding="utf-8").read()
        lines = text.split("\n")
        block = render_models(models)
        start = next((i for i, l in enumerate(lines) if l == '  "models": ['), None)
        if start is not None:
            end = next(i for i in range(start, len(lines)) if lines[i] == "  ],")
            lines[start:end + 1] = block
            action = "обновлён"
        else:
            anchor = next((i for i, l in enumerate(lines) if '"ecuProfileId"' in l), None)
            if anchor is None:
                raise SystemExit(f"{brand_id}: не найден якорь ecuProfileId")
            lines[anchor + 1:anchor + 1] = block
            action = "добавлен"
        open(path, "w", encoding="utf-8", newline="").write("\n".join(lines))
        engines = sum(len(m["engines"]) for m in models)
        print(f"  {brand_id}: уровень моделей {action} — {len(models)} модели, {engines} моторов")


if __name__ == "__main__":
    main()
