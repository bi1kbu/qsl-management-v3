"""Generate the optional antenna catalog in the shared equipment exchange format."""

import argparse
import json
import re
from pathlib import Path


CATALOG = Path(__file__).resolve().parents[1] / "references/qsl-antenna-catalog-2026-11-28.json"

# Keep source links here for maintenance. The exchange file omits them.
# Keep regional and connector variants separate.
MANUFACTURERS = (
    ("Diamond", "钻石", (
        ("https://www.diamond-ant.co.jp/product/ama/fix/fix_4x.html", (
            "X30", "X50", "X200", "X300", "X520M", "X700H", "X5000", "X6000", "X7000",
        )),
        ("https://www.diamondantenna.net/products", (
            "X30A", "X50A", "X50NA", "X200A", "X300A", "X300NA", "X700HNA", "NR770HRKS", "NR2000NA",
        )),
        ("https://www.diamond-ant.co.jp/pdf/cp/cp6.pdf", ("CP-6",)),
        ("https://www.diamond-ant.co.jp/1_test/www/english/amateur/antenna/ante_2base/ante_base2.html", ("CP5HS2",)),
    )),
    ("Comet", "彗星", (
        ("https://www.cometantenna.com/product-category/amateur-radio/base/dualband-base/", (
            "GP-1", "GP-3", "GP-6", "GP-9M", "GP-9N", "GP-2x4",
        )),
        ("https://www.cometantenna.com/product-category/amateur-radio/mobile/page/3/", (
            "SBB1", "SBB1NMO", "SBB2", "SBB2NMO", "SBB15", "SBB224", "SBB224NMO", "SBB25",
            "SBB25NMO", "SBB5", "SBB5NMO", "SBB7", "SBB7NMO", "SF-245R", "SF-245SPR-R", "SS460SB",
        )),
        ("https://www.cometantenna.com/product/comet-ca-2x4sr/", ("CA-2X4SR",)),
        ("https://www.cometantenna.com/product/comet-sma-503/", ("SMA-503",)),
        ("https://www.cometantenna.com/product/comet-uhv-6/", ("UHV-6",)),
    )),
    ("Buddipole", None, (
        ("https://www.buddipole.com/antennas.html", (
            "Buddipole", "Mini-Buddipole", "Buddistick PRO", "BuddiHEX", "Mini-BuddiHEX",
        )),
    )),
    ("Alpha Antenna", None, (
        ("https://www.alphaantenna.com/official-home/contact-us/user-manuals/", (
            "UV6", "DuoPole", "ProMaster LT", "ProMaster HD", "ProMaster DX", "JPole Jr", "JPole Sr",
            "HOA Buster", "Titan 160", "Base Loop", "HexTenna", "HF-DLX", "EmComm Loop", "Stealth Loop",
            "HF Moto", "UV4X Mobile",
        )),
    )),
    ("Chameleon Antenna", None, (
        ("https://chameleonantenna.com/pages/ckb-cha-lefs-8010-engineering-and-performance-guide", (
            "CHA LEFS 8010", "MPAS 2.0", "MPAS Lite",
        )),
    )),
)

ARRL_TYPES = "https://www.arrl.org/files/file/On%20the%20Air%20Email/World%20Antennas.pdf"
ARRL_DIPOLES = "https://www.arrl.org/files/file/Technology/tis/info/pdf/9106023.pdf"
ARRL_VHF = "https://www.arrl.org/vhf-and-uhf"
ARRL_BOOK = "https://www.arrl.org/arrl-antenna-book"
ARRL_CHOOSING = "https://www.arrl.org/files/file/On%2520the%2520Air/Choosing.pdf"
GENERIC_TYPES = (
    ("Dipole", "偶极天线", ["DP"], ARRL_TYPES),
    ("Inverted V Dipole", "倒 V 偶极天线", ["Inverted V", "倒V天线"], ARRL_DIPOLES),
    ("Folded Dipole", "折合偶极天线", ["折叠偶极天线"], ARRL_DIPOLES),
    ("Fan Dipole", "扇形偶极天线", ["扇形振子"], ARRL_DIPOLES),
    ("Sloping Dipole", "斜拉偶极天线", ["Sloper"], ARRL_DIPOLES),
    ("Vertical Dipole", "垂直偶极天线", [], ARRL_DIPOLES),
    ("Trap Dipole", "陷波偶极天线", [], ARRL_DIPOLES),
    ("Off-Center-Fed Dipole", "偏馈偶极天线", ["OCF Dipole", "OCFD"], ARRL_CHOOSING),
    ("G5RV", "G5RV 天线", [], ARRL_CHOOSING),
    ("End-Fed Wire", "端馈线天线", ["End Fed", "端馈天线"], ARRL_TYPES),
    ("Vertical", "垂直天线", [], ARRL_TYPES),
    ("Ground Plane", "地网垂直天线", ["GP", "GP天线"], ARRL_TYPES),
    ("Loop", "环形天线", ["环天线"], ARRL_TYPES),
    ("Magnetic Loop", "磁环天线", ["小环天线"], ARRL_BOOK),
    ("Yagi", "八木天线", ["Yagi-Uda", "八木"], ARRL_VHF),
    ("Quad", "四边形环天线", ["Cubical Quad"], ARRL_VHF),
    ("Moxon", "莫克森天线", ["Moxon Rectangle"], ARRL_VHF),
    ("J-Pole", "J 型天线", ["J Pole", "J型杆"], ARRL_TYPES),
    ("Rubber Duck", "手台胶棒天线", ["Rubber Ducky"], ARRL_TYPES),
    ("Homebrew Antenna", "自制天线（类型未注明）", ["自制天线", "DIY Antenna"], None),
    ("Homebrew Dipole", "自制偶极天线", ["DIY Dipole"], None),
    ("Homebrew Yagi", "自制八木天线", ["DIY Yagi"], None),
)


def key(text):
    return "".join(text.upper().split())


def build_catalog():
    brands, models = [], []
    for brand, chinese_name, sources in MANUFACTURERS:
        brands.append({"name": brand, "chineseName": chinese_name})
        for _, names in sources:
            for name in names:
                models.append({"category": "ANTENNA", "brand": brand, "model": name,
                               "aliases": []})
    for name, chinese_name, aliases, _ in GENERIC_TYPES:
        models.append({"category": "ANTENNA", "brand": None, "model": name, "chineseName": chinese_name,
                       "aliases": aliases})

    used = set()
    for entry in models:
        model = entry["model"]
        if not re.fullmatch(r"[ -~]+", model):
            raise ValueError(f"天线标准名须可用于英文 ADIF 字段：{model}")
        name = f"{entry['brand']} {model}" if entry["brand"] else model
        keys = {key(value) for value in (name, *entry["aliases"])}
        if used.intersection(keys):
            raise ValueError(f"天线名称或别名重复：{name}")
        used.update(keys)
    return {"version": 1, "brands": brands, "models": models}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="核对导入目录是否与已核对的来源一致")
    args = parser.parse_args()
    catalog = build_catalog()
    generated = json.dumps(catalog, ensure_ascii=False, indent=2) + "\n"
    if args.check:
        if CATALOG.read_text(encoding="utf-8") != generated:
            raise SystemExit("天线目录与已核对的来源不一致")
    else:
        CATALOG.write_text(generated, encoding="utf-8", newline="\n")
    print(f"{len(catalog['brands'])} brands, {len(catalog['models'])} antennas")


if __name__ == "__main__":
    main()
