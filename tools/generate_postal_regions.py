"""Build the offline country and postal region suggestions using Python 3.10+.

Download countryInfo.txt, admin1CodesASCII.txt and cities5000.zip together from
https://download.geonames.org/export/dump/ (GeoNames, CC BY 4.0). Supply the
mainland source separately, e.g. the CC0 1.0 snapshot at
https://raw.githubusercontent.com/yescallop/areacodes/325ae56384fd00cb7debd1889e6118449d11e66b/data/2025.txt

python tools/generate_postal_regions.py <GeoNames directory> <2025.txt> [--check]
Review the output and update the snapshot dates and notices when refreshing data.
"""

import argparse
from collections import defaultdict
from io import TextIOWrapper
import json
from pathlib import Path
import re
from zipfile import ZipFile


OUTPUT = Path(__file__).resolve().parents[1] / "src/main/resources/static/postal"
CITY_TYPES = {"PPLC", "PPLG", "PPLA", "PPLA2", "PPLA3", "PPLA4", "PPLA5", "PPL"}

# GeoNames uses its own first-order division codes for China.
CN_ADMIN1 = {
    "11": "22", "12": "28", "13": "10", "14": "24", "15": "20",
    "21": "19", "22": "05", "23": "08", "31": "23", "32": "04", "33": "02",
    "34": "01", "35": "07", "36": "03", "37": "25", "41": "09", "42": "12",
    "43": "11", "44": "30", "45": "16", "46": "31", "50": "33", "51": "32",
    "52": "18", "53": "29", "54": "14", "61": "26", "62": "15", "63": "06",
    "64": "21", "65": "13",
}

# A prefecture and the city hosting its government can have different names.
# Include the non-city prefectures and correct missing or ambiguous city matches.
CN_NAMES = {
    "兴安盟": "Hinggan League", "锡林郭勒盟": "Xilingol League", "阿拉善盟": "Alxa League",
    "辽源市": "Liaoyuan", "延边朝鲜族自治州": "Yanbian Korean Autonomous Prefecture",
    "大兴安岭地区": "Daxing'anling Prefecture", "厦门市": "Xiamen",
    "三门峡市": "Sanmenxia", "信阳市": "Xinyang", "鄂州市": "Ezhou",
    "恩施土家族苗族自治州": "Enshi Tujia and Miao Autonomous Prefecture",
    "益阳市": "Yiyang", "湘西土家族苗族自治州": "Xiangxi Tujia and Miao Autonomous Prefecture",
    "三沙市": "Sansha", "儋州市": "Danzhou",
    "阿坝藏族羌族自治州": "Aba Tibetan and Qiang Autonomous Prefecture",
    "甘孜藏族自治州": "Garze Tibetan Autonomous Prefecture",
    "凉山彝族自治州": "Liangshan Yi Autonomous Prefecture",
    "黔西南布依族苗族自治州": "Qianxinan Bouyei and Miao Autonomous Prefecture",
    "黔东南苗族侗族自治州": "Qiandongnan Miao and Dong Autonomous Prefecture",
    "黔南布依族苗族自治州": "Qiannan Bouyei and Miao Autonomous Prefecture",
    "楚雄彝族自治州": "Chuxiong Yi Autonomous Prefecture",
    "红河哈尼族彝族自治州": "Honghe Hani and Yi Autonomous Prefecture",
    "文山壮族苗族自治州": "Wenshan Zhuang and Miao Autonomous Prefecture",
    "西双版纳傣族自治州": "Xishuangbanna Dai Autonomous Prefecture",
    "大理白族自治州": "Dali Bai Autonomous Prefecture",
    "德宏傣族景颇族自治州": "Dehong Dai and Jingpo Autonomous Prefecture",
    "怒江傈僳族自治州": "Nujiang Lisu Autonomous Prefecture",
    "迪庆藏族自治州": "Diqing Tibetan Autonomous Prefecture",
    "阿里地区": "Ngari Prefecture", "榆林市": "Yulin",
    "临夏回族自治州": "Linxia Hui Autonomous Prefecture",
    "甘南藏族自治州": "Gannan Tibetan Autonomous Prefecture", "海东市": "Haidong",
    "海北藏族自治州": "Haibei Tibetan Autonomous Prefecture",
    "黄南藏族自治州": "Huangnan Tibetan Autonomous Prefecture",
    "海南藏族自治州": "Hainan Tibetan Autonomous Prefecture",
    "果洛藏族自治州": "Golog Tibetan Autonomous Prefecture",
    "玉树藏族自治州": "Yushu Tibetan Autonomous Prefecture",
    "海西蒙古族藏族自治州": "Haixi Mongol and Tibetan Autonomous Prefecture",
    "乌鲁木齐市": "Urumqi", "昌吉回族自治州": "Changji Hui Autonomous Prefecture",
    "博尔塔拉蒙古自治州": "Bortala Mongol Autonomous Prefecture",
    "巴音郭楞蒙古自治州": "Bayingolin Mongol Autonomous Prefecture",
    "阿克苏地区": "Aksu Prefecture",
    "克孜勒苏柯尔克孜自治州": "Kizilsu Kyrgyz Autonomous Prefecture",
    "喀什地区": "Kashgar Prefecture", "和田地区": "Hotan Prefecture",
    "伊犁哈萨克自治州": "Ili Kazakh Autonomous Prefecture",
    "塔城地区": "Tacheng Prefecture", "阿勒泰地区": "Altay Prefecture",
}

# Additional search terms only. The English value is never computed from them.
PINYIN = {
    "内蒙古自治区": "neimenggu", "西藏自治区": "xizang", "陕西省": "shanxi",
    "吕梁市": "lvliang luliang", "呼和浩特市": "huhehaote", "鄂尔多斯市": "eerduosi",
    "呼伦贝尔市": "hulunbeier", "巴彦淖尔市": "bayannaoer", "乌兰察布市": "wulanchabu",
    "兴安盟": "xingan", "锡林郭勒盟": "xilinguole", "阿拉善盟": "alashan",
    "甘孜藏族自治州": "ganzi", "拉萨市": "lasa", "日喀则市": "rikaze",
    "昌都市": "changdu", "林芝市": "linzhi", "山南市": "shannan", "那曲市": "naqu",
    "阿里地区": "ali", "果洛藏族自治州": "guoluo", "乌鲁木齐市": "wulumuqi",
    "克拉玛依市": "kelamayi", "吐鲁番市": "tulufan", "博尔塔拉蒙古自治州": "boertala",
    "巴音郭楞蒙古自治州": "bayinguoleng", "阿克苏地区": "akesu",
    "克孜勒苏柯尔克孜自治州": "kezilesu", "喀什地区": "kashi", "和田地区": "hetian",
    "伊犁哈萨克自治州": "yili", "阿勒泰地区": "aletai",
}


def read_countries(path):
    countries = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line or line.startswith("#"):
            continue
        iso2, iso3 = line.split("\t")[:2]
        if iso2 in {"AN", "CS"}:
            continue
        if iso2 in countries or not re.fullmatch("[A-Z]{2}", iso2) or not re.fullmatch("[A-Z]{3}", iso3):
            raise ValueError(f"Invalid or duplicate country code pair: {iso2}, {iso3}")
        countries[iso2] = iso3
    return dict(sorted(countries.items()))


def read_mainland(path):
    divisions = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        code, name = line.split()
        if not re.fullmatch("[0-9]{6}", code) or code in divisions:
            raise ValueError(f"Invalid or duplicate area code: {code}")
        if code.endswith("00") and code[:2] not in {"71", "81", "82"}:
            divisions[code] = name
    if {code[:2] for code in divisions if code.endswith("0000")} != CN_ADMIN1.keys():
        raise ValueError("Review the mapping between mainland provinces and GeoNames")
    return divisions


def unique_rows(rows):
    seen = set()
    for row in rows:
        key = row[0].casefold()
        if key not in seen:
            seen.add(key)
            yield row


def mainland_rows(divisions, admin, matches):
    provinces = []
    cities = []
    for code, name in divisions.items():
        province = divisions[code[:2] + "0000"]
        english = admin["CN." + CN_ADMIN1[code[:2]]][1]
        alias = PINYIN.get(name, "")
        if code.endswith("0000"):
            row = [name, english]
            provinces.append(row)
        else:
            population, matched = matches.get(code, (0, None))
            city = CN_NAMES.get(name, matched)
            if not city:
                raise ValueError(f"Missing English name for {code} {name}")
            row = [province + name, city + " City" if city == english else english + ", " + city]
            cities.append((-population, code, row))
        if "'" in row[1]:
            alias = (alias + " " + row[1].replace("'", "")).strip()
        if alias:
            row.append(alias)
    return provinces + [row for _, _, row in sorted(cities)]


def labels(name, ascii_name):
    return [name] if name == ascii_name else [name, ascii_name]


def generate(source, mainland):
    countries = read_countries(source / "countryInfo.txt")
    divisions = read_mainland(mainland)
    admin = {}
    provinces = defaultdict(list)
    for line in (source / "admin1CodesASCII.txt").read_text(encoding="utf-8").splitlines():
        key, name, ascii_name, _ = line.split("\t")
        country = key.split(".")[0]
        if key in admin or not name or not ascii_name:
            raise ValueError(f"Invalid or duplicate first-order division: {key}")
        admin[key] = name, ascii_name
        if country != "CN":
            provinces[country].append(labels(name, ascii_name))

    matches = {}
    cities = defaultdict(list)
    with ZipFile(source / "cities5000.zip") as archive, archive.open("cities5000.txt") as file:
        for line in TextIOWrapper(file, encoding="utf-8"):
            fields = line.rstrip("\n").split("\t")
            if len(fields) != 19:
                raise ValueError(f"Unexpected GeoNames record for {fields[0]}")
            name, ascii_name, aliases = fields[1:4]
            feature, country = fields[7:9]
            population = int(fields[14])
            if country not in countries or feature not in CITY_TYPES:
                continue
            if country == "CN":
                # Use the city record's prefecture code and Chinese name together.
                code = fields[11] + "00"
                local = divisions.get(code)
                if local and local.endswith("市") and {local, local[:-1]}.intersection(aliases.split(",")):
                    if code not in matches or population > matches[code][0]:
                        matches[code] = population, ascii_name
                continue
            state = admin.get(country + "." + fields[10])
            # Either spelling can coincide even if the other uses a different transliteration.
            if state and (state[0].casefold() == name.casefold() or state[1].casefold() == ascii_name.casefold()):
                continue
            if state:
                name = state[0] + ", " + name
                ascii_name = state[1] + ", " + ascii_name
            cities[country].append((-population, labels(name, ascii_name)))

    regions = {}
    for country in countries:
        if country == "CN":
            regions[country] = mainland_rows(divisions, admin, matches)
        else:
            rows = sorted(provinces[country]) + [row for _, row in sorted(cities[country])]
            regions[country] = list(unique_rows(rows))
    return countries, regions


def lines(rows, indent):
    # Keep country boundaries and short groups of rows visible in diffs.
    encoded = [json.dumps(row, ensure_ascii=False, separators=(",", ":")) for row in rows]
    return ",\n".join(indent + ",".join(encoded[i:i + 8]) for i in range(0, len(encoded), 8))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("source", type=Path)
    parser.add_argument("mainland", type=Path)
    parser.add_argument("--check", action="store_true", help="compare the resources without modifying them")
    args = parser.parse_args()
    countries, regions = generate(args.source, args.mainland)
    buckets = []
    for country, rows in regions.items():
        content = "[\n" + lines(rows, "    ") + "\n  ]" if rows else "[]"
        buckets.append(f'  "{country}": {content}')
    files = {
        "countries.json": "[\n" + lines(countries.items(), "  ") + "\n]\n",
        "regions.json": "{\n" + ",\n".join(buckets) + "\n}\n",
    }
    for name, text in files.items():
        path = OUTPUT / name
        if args.check:
            if not path.exists() or path.read_bytes() != text.encode("utf-8"):
                raise SystemExit(f"Postal resource differs: {name}")
        else:
            OUTPUT.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8", newline="\n")
    print(f"{len(countries)} countries/territories, {sum(map(len, regions.values()))} suggestions "
          f"({len(regions['CN'])} mainland), {sum(bool(r) for r in regions.values())} non-empty lists")


if __name__ == "__main__":
    main()
