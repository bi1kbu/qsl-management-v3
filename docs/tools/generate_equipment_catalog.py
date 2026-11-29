"""Generate the downloadable catalog from the device and antenna reference data."""

import argparse
import json
import re
from pathlib import Path, PurePosixPath
from xml.etree import ElementTree
from zipfile import ZipFile

from beijing_net_equipment import CHINESE_MODEL_NAMES, MODELS


ROOT = Path(__file__).resolve().parents[2]
WORKBOOK = ROOT / "docs/references/amateur-radio-brand-model-reference-2026-11-27.xlsx"
ANTENNA_SHEET = ROOT / "docs/references/amateur-radio-antenna-models-sheet1-2026-11-28.json"
CATALOG = ROOT / "docs/references/qsl-equipment-catalog-2026-11-27.json"

# Keep the spellings used in the separate antenna import file.
ANTENNA_CODES = {
    ("Diamond", "CP5HSⅡ"): "CP5HS2",
    ("Diamond", "CP6"): "CP-6",
    ("Comet", "SMA503"): "SMA-503",
}
ANTENNA_ASCII = str.maketrans({"×": "X", "Ⅱ": "II", "α": "Alpha"})


def detail_rows(workbook):
    with ZipFile(workbook) as archive:
        book = ElementTree.fromstring(archive.read("xl/workbook.xml"))
        sheet = next(sheet for sheet in book.findall(".//{*}sheet") if sheet.get("name") == "型号明细")
        relationship = next(value for key, value in sheet.attrib.items() if key.endswith("}id"))
        links = ElementTree.fromstring(archive.read("xl/_rels/workbook.xml.rels"))
        target = next(link.get("Target") for link in links if link.get("Id") == relationship)
        location = target.lstrip("/") if target.startswith("/") else str(PurePosixPath("xl") / target)
        xml = ElementTree.fromstring(archive.read(location))
        shared = []
        if "xl/sharedStrings.xml" in archive.namelist():
            table = ElementTree.fromstring(archive.read("xl/sharedStrings.xml"))
            shared = ["".join(node.itertext()) for node in table.findall("./{*}si")]

    for row in xml.findall(".//{*}sheetData/{*}row"):
        cells = {}
        for cell in row.findall("./{*}c"):
            column = re.match(r"[A-Z]+", cell.get("r"))[0]
            value = cell.findtext("./{*}v", "")
            if cell.get("t") == "s":
                value = shared[int(value)]
            elif cell.get("t") == "inlineStr":
                value = "".join(cell.find("./{*}is").itertext())
            cells[column] = value.strip()
        if int(row.get("r")) >= 6 and cells.get("A"):
            if not cells.get("B") or not cells.get("C") or not cells.get("I"):
                raise ValueError(f"型号明细第 {row.get('r')} 行缺少型号、类别或日期")
            yield int(row.get("r")), cells


def group_brands(rows):
    brands = {}
    for number, cells in rows:
        match = re.fullmatch(r"([^（）]+?)(?:（([^）]+)）)?", cells["A"])
        if not match:
            raise ValueError(f"型号明细第 {number} 行的品牌格式无效")
        english, chinese = match.groups()
        key = "".join(english.upper().split())
        brand = brands.setdefault(key, {"name": english, "chineseName": chinese, "rows": []})
        if (english, chinese) != (brand["name"], brand["chineseName"]):
            raise ValueError(f"型号明细第 {number} 行的品牌名称与同品牌其他行不一致")
        brand["rows"].append(cells)
    return list(brands.values())


def model_codes(family):
    codes = re.sub(r"（[^（）]+）", "", family).split("／")
    first = codes[0].strip()
    yield first
    for code in codes[1:]:
        code = code.strip()
        if first == "FT-710 AESS" and code == "FIELD":
            yield "FT-710 FIELD"
        elif re.fullmatch(r"[A-Z]+", code):
            stem = re.fullmatch(r"(.+\d)[A-Za-z]*", first)
            if not stem:
                raise ValueError(f"无法从参考表展开型号简称：{family}")
            yield stem[1] + code
        elif re.match(r"[0-9μΔα]", code):
            prefix = re.match(r"^[A-Za-z]+-", first)
            if not prefix:
                raise ValueError(f"无法从参考表展开型号前缀：{family}")
            yield prefix[0] + code
        else:
            yield code


def adif_name(code):
    symbols = str.maketrans({"μ": "Mu", "α": "Alpha", "Δ": "Delta"})
    name = code.translate(symbols)
    if not re.fullmatch(r"[ -~]+", name):
        raise ValueError(f"型号缺少可识别的英文写法：{code}")
    return "IC-Delta 100" if code == "IC-Δ100" else name


def build_catalog(rows):
    brands = []
    entries = []
    for brand in group_brands(rows):
        models = {}
        for cells in brand.pop("rows"):
            family = cells["B"]
            for code in model_codes(family):
                name = adif_name(code)
                key = "".join(name.upper().split())
                model = models.setdefault(key, {"name": name, "aliases": []})
                if code != name:
                    model["aliases"].append(code)
                if family == "K4（亦称 K4/100）":
                    model["aliases"].append("K4/100")

        for model in models.values():
            model["aliases"] = list(dict.fromkeys(model["aliases"]))
            entries.append({
                "category": "RIG",
                "brand": brand["name"],
                "model": model["name"],
                "aliases": [f"{brand['name']} {alias}" for alias in model["aliases"]],
            })
        brands.append(brand)
    return {"version": 1, "brands": brands, "models": entries}


def catalog_key(name):
    return "".join(name.upper().split())


def add_beijing_models(catalog):
    brands = {brand["name"]: brand["chineseName"] for brand in catalog["brands"]}
    occupied = {
        (entry["category"], catalog_key(name))
        for entry in catalog["models"]
        for name in (f"{entry['brand']} {entry['model']}", *entry["aliases"])
    }
    for category, brand, chinese_name, models in MODELS:
        if brand is not None:
            if brand not in brands:
                brands[brand] = chinese_name
                catalog["brands"].append({"name": brand, "chineseName": chinese_name})
            elif brands[brand] != chinese_name:
                raise ValueError(f"补充资料中的中文品牌与现有品牌不一致：{brand}")

        for rows, model, spellings, _reference in models:
            name = f"{brand} {model}" if brand else model
            aliases = [f"{brand} {spelling}" if brand else spelling for spelling in spellings]
            keys = {(category, catalog_key(value)) for value in (name, *aliases)}
            if not re.fullmatch(r"[ -~]+", name) or occupied.intersection(keys):
                row_numbers = "、".join(map(str, rows))
                raise ValueError(f"台网补充第 {row_numbers} 行的型号名称无效或重复：{name}")
            occupied.update(keys)
            entry = {
                "category": category,
                "brand": brand,
                "model": model,
                "aliases": aliases,
            }
            if name in CHINESE_MODEL_NAMES:
                entry["chineseName"] = CHINESE_MODEL_NAMES[name]
            catalog["models"].append(entry)


def add_antenna_sheet(catalog):
    sheet = json.loads(ANTENNA_SHEET.read_text(encoding="utf-8"))
    brands = {catalog_key(brand["name"]): brand for brand in catalog["brands"]}
    known = {
        catalog_key(f"{entry['brand']} {entry['model']}" if entry["brand"] else entry["model"])
        for entry in catalog["models"] if entry["category"] == "ANTENNA"
    }
    aliases = {
        catalog_key(alias)
        for entry in catalog["models"] if entry["category"] == "ANTENNA"
        for alias in entry["aliases"]
    }

    for column in sheet["columns"]:
        brand_key = catalog_key(column["name"])
        if brand_key not in brands:
            brand = {"name": column["name"], "chineseName": column["chineseName"]}
            catalog["brands"].append(brand)
            brands[brand_key] = brand
        brand_name = brands[brand_key]["name"]

        for row, original in enumerate(column["models"], start=sheet["firstRow"]):
            cell = f"{column['column']}{row}"
            model = ANTENNA_CODES.get((brand_name, original), original.translate(ANTENNA_ASCII))
            name_key = catalog_key(f"{brand_name} {model}")
            if name_key in known:
                continue
            original_label = f"{brand_name} {original}"
            original_key = catalog_key(original_label)
            if (not re.fullmatch(r"[ -~]+", model) or name_key in aliases
                    or original_key in aliases or original_key in known):
                raise ValueError(f"天线参考表 {cell} 的型号无效或与现有别名冲突：{original_label}")
            catalog["models"].append({
                "category": "ANTENNA",
                "brand": brand_name,
                "model": model,
                "aliases": [original_label] if model != original else [],
            })
            known.add(name_key)
            if model != original:
                aliases.add(original_key)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="仅核对生成内容是否与参考目录文件一致")
    args = parser.parse_args()
    data = build_catalog(list(detail_rows(WORKBOOK)))
    add_beijing_models(data)
    add_antenna_sheet(data)
    generated = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    if args.check:
        if CATALOG.read_text(encoding="utf-8") != generated:
            raise SystemExit("设备目录文件与参考来源不一致")
    else:
        CATALOG.parent.mkdir(parents=True, exist_ok=True)
        CATALOG.write_text(generated, encoding="utf-8", newline="\n")
    print(f"{len(data['brands'])} brands, {len(data['models'])} models")


if __name__ == "__main__":
    main()
