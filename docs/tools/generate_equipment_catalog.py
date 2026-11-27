"""Convert the reference workbook's detail sheet into a downloadable equipment catalog."""

import argparse
import json
import re
from pathlib import Path, PurePosixPath
from xml.etree import ElementTree
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[2]
WORKBOOK = ROOT / "docs/references/amateur-radio-brand-model-reference-2026-11-27.xlsx"
CATALOG = ROOT / "docs/references/qsl-equipment-catalog-2026-11-27.json"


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
        urls = []
        for cell in row.findall("./{*}c"):
            column = re.match(r"[A-Z]+", cell.get("r"))[0]
            value = cell.findtext("./{*}v", "")
            if cell.get("t") == "s":
                value = shared[int(value)]
            elif cell.get("t") == "inlineStr":
                value = "".join(cell.find("./{*}is").itertext())
            cells[column] = value.strip()
            if column in {"E", "F", "G", "H"}:
                formula = cell.findtext("./{*}f", "")
                url = re.fullmatch(r'HYPERLINK\("(https?://[^"\s]+)",\s*"[^"]*"\)', formula, re.I)
                if url:
                    urls.append(url[1])
        if int(row.get("r")) >= 6 and cells.get("A"):
            if not cells.get("B") or not cells.get("C") or not cells.get("I"):
                raise ValueError(f"型号明细第 {row.get('r')} 行缺少型号、类别或日期")
            yield int(row.get("r")), cells, urls


def group_brands(rows):
    brands = {}
    for number, cells, urls in rows:
        match = re.fullmatch(r"([^（）]+?)(?:（([^）]+)）)?", cells["A"])
        if not match:
            raise ValueError(f"型号明细第 {number} 行的品牌格式无效")
        english, chinese = match.groups()
        key = "".join(english.upper().split())
        brand = brands.setdefault(key, {"name": english, "chineseName": chinese, "rows": []})
        if (english, chinese) != (brand["name"], brand["chineseName"]):
            raise ValueError(f"型号明细第 {number} 行的品牌名称与同品牌其他行不一致")
        brand["rows"].append((number, cells, urls))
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
        for number, cells, urls in brand.pop("rows"):
            family = cells["B"]
            category = cells["C"]
            note = cells.get("D", "")
            for code in model_codes(family):
                name = adif_name(code)
                key = "".join(name.upper().split())
                model = models.setdefault(key, {"name": name, "aliases": [], "citations": [], "links": []})
                if code != name:
                    model["aliases"].append(code)
                if family == "K4（亦称 K4/100）":
                    model["aliases"].append("K4/100")
                citation = f"型号明细第 {number} 行 · {category} · {family}"
                if note:
                    citation += "\n" + note
                model["citations"].append(citation)
                model["links"].extend(urls)

        for model in models.values():
            model["aliases"] = list(dict.fromkeys(model["aliases"]))
            model["source"] = "\n".join([
                "九品牌业余电台型号汇总（2026-11-27）",
                *model.pop("citations"),
                *dict.fromkeys(model.pop("links")),
            ])
            if len(model["source"]) > 1000:
                raise ValueError(f"{brand['name']} {model['name']} 来源说明超过 1000 字符")
            entries.append({
                "category": "RIG",
                "brand": brand["name"],
                "model": model["name"],
                "aliases": [f"{brand['name']} {alias}" for alias in model["aliases"]],
                "source": model["source"],
            })
        brands.append(brand)
    return {"version": 1, "brands": brands, "models": entries}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="仅核对生成内容是否与参考目录文件一致")
    args = parser.parse_args()
    data = build_catalog(list(detail_rows(WORKBOOK)))
    generated = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    if args.check:
        if CATALOG.read_text(encoding="utf-8") != generated:
            raise SystemExit("设备目录文件与工作簿转换结果不一致")
    else:
        CATALOG.parent.mkdir(parents=True, exist_ok=True)
        CATALOG.write_text(generated, encoding="utf-8", newline="\n")
    print(f"{len(data['brands'])} brands, {len(data['models'])} models")


if __name__ == "__main__":
    main()
