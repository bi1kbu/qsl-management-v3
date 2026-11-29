"""Verified names from 北京协会台网_待核对品牌型号.xlsx, sheet 待核对品牌型号."""

YAESU_MAINTENANCE = "https://www.yaesu.com/jp/amateur_index/support/pdf/Maintenance_support.pdf"
DIAMOND_MODELS = "https://www.diamond-ant.co.jp/support/list.html"
MOTOROLA_PRODUCTS = "https://www.motorolasolutions.com/zh_cn/site-map.html"
MOTOROLA_PDT = "https://www.motorolasolutions.com/zh_cn/products/pdt.html"
ZASTONE_FAQ = "https://www.zastone.com.cn/faq.html?lang=cn"
SENHAIX_DOWNLOADS = "https://www.senhaix.com/category/downloads/7"
HKD_DOWNLOADS = "https://www.hkdradio.com/copy_xzzq_160127.html"

FAMILY_NOTE = "台网使用的型号未注明版本，按原型号登记。"
CONFIRMED = "型号由用户核对确认。"
CHINESE_MODEL_NAMES = {"Original Antenna": "原厂&原装"}

# Each group names the exchange category and brand. Model entries store the
# workbook row(s), catalog spelling, spelling aliases, and any source note or link.
MODELS = (
    ("RIG", "Icom", "艾可慕", (
        ((6,), "IC-2730", (), FAMILY_NOTE),
        ((7,), "ID-5100", (), FAMILY_NOTE),
        ((15,), "IC-2720", (), "https://www.icom.co.jp/lineup/products/IC-2720/"),
        ((37,), "IC-449C", (), None),
    )),
    ("RIG", "Yaesu", "八重洲", (
        ((8,), "FTX-1", (), FAMILY_NOTE),
        ((9,), "FTM-100D", (), FAMILY_NOTE),
        ((10,), "FTM-510D", (), FAMILY_NOTE),
        ((11,), "FTM-6000", (), FAMILY_NOTE),
        ((12, 40), "FTM-300D", (), f"{FAMILY_NOTE}\n第 40 行型号由用户更正。"),
        ((13,), "FTM-400D", (), FAMILY_NOTE),
        ((14,), "FTM-500D", (), FAMILY_NOTE),
        ((16,), "FT-7900", (), "https://www.yaesu.com/jp/amateur_index/ft7900/spec.html"),
        ((17,), "FT-7800", (), "https://www.yaesu.com/jp/manuals/yaesu_m/FT-7800_H_J.pdf"),
        ((18,), "FT-8800", (), YAESU_MAINTENANCE),
        ((19,), "FT-8900", (), "https://www.yaesu.com/jp/amateur_index/product/ft8900/spec.html"),
        ((20,), "FTM-3207D", (), CONFIRMED),
        ((39,), "FT-1907R", (), "https://www.yaesu.com/jp/en/products/pdf/VUHF_FM_AMATEUR_RADIO_EQUIPMENT_ENG.pdf"),
    )),
    ("RIG", "ZASTONE", "即时通", (
        ((22,), "D9000", (), ZASTONE_FAQ),
        ((31,), "MD9000", ("MD-9000",), ZASTONE_FAQ),
        ((49,), "D500", (), ZASTONE_FAQ),
    )),
    ("RIG", "VGC", "威诺", (
        ((23,), "VR-N7600", ("N7600",), "https://www.vgc-tech.com/"),
        ((24,), "VR-N76", ("N76",), "https://www.verotelecom.com/About-Us-n329061.html"),
    )),
    ("RIG", "Motorola", "摩托罗拉", (
        ((26,), "M8668", (), None),
        ((27,), "GM300", (), None),
        ((32,), "GM338", (), None),
        ((33,), "P8668i", (), MOTOROLA_PDT),
        ((43,), "M8668i", (), MOTOROLA_PDT),
        ((44,), "P8668", (), None),
        ((45,), "XTL5000", (), "https://www.motorolasolutions.com/en_us/products/two-way-radios/project-25-radios/discontinued/xtl-5000.html"),
        ((54,), "GP3688", (), "https://www.motorolasolutions.com/ja_jp/products/oldsuprious.html"),
        ((55,), "M8268", (), MOTOROLA_PRODUCTS),
        ((56,), "P8268", (), None),
        ((57,), "R7", (), MOTOROLA_PRODUCTS),
    )),
    ("RIG", "SenHaix", "森海克斯", (
        ((28,), "GT-12", ("GT12",), SENHAIX_DOWNLOADS),
        ((29,), "GT-12PRO", ("GT12 Pro",), SENHAIX_DOWNLOADS),
        ((34,), "8800PRO", (), SENHAIX_DOWNLOADS),
        ((58,), "8600", (), SENHAIX_DOWNLOADS),
        ((59,), "8600PRO", (), SENHAIX_DOWNLOADS),
        ((60,), "8800", (), SENHAIX_DOWNLOADS),
    )),
    ("RIG", "Wouxun", "欧讯", (
        ((46,), "KG-UV980P", (), "https://www.wouxun.cn/m/radio/product.aspx"),
        ((61,), "KG-UV2Q", (), "https://www.wouxun.cn/m/radio/UV2Q.aspx"),
    )),
    ("RIG", "QYT", "泉益通", (
        ((35,), "KT-8900", ("KT 8900",), "https://jxw.yantai.gov.cn/art/2023/7/24/art_2216_2884160.html"),
        ((62,), "KT-8900R", (), "https://www.qytradio.com/vhf-uhf-band-mobile-ham-radio-kt-8900r_p14.html"),
        ((63,), "KT-5000", ("KT5000",), "https://www.qytradio.com/category/downloads/2_3"),
    )),
    ("RIG", "Kenwood", "建伍", (
        ((42, 53), "TK-808", ("TK808",), None),
        ((52,), "TK-8100", (), CONFIRMED),
    )),
    ("RIG", "Xiaomi", "小米", (
        ((51,), "Walkie-Talkie 3", (), "https://m.mi.com/search/list?key=%E5%AF%B9%E8%AE%B2%E6%9C%BA"),
    )),
    ("RIG", "HKD", "鸿凯德", (
        ((70,), "DM9100", ("DM-9100",), HKD_DOWNLOADS),
        ((71,), "HK7000", ("HK-7000",), HKD_DOWNLOADS),
        ((72,), "HTM689", ("HTM-689",), HKD_DOWNLOADS),
    )),
    ("ANTENNA", "Diamond", "钻石", (
        ((74,), "NR770H", ("NR-770H",), DIAMOND_MODELS),
        ((76,), "X300", (), DIAMOND_MODELS),
        ((77,), "X510", (), "https://www.diamondantenna.net/products/X510"),
        ((79,), "X50", (), DIAMOND_MODELS),
        ((80,), "AZ504", (), DIAMOND_MODELS),
        ((81,), "SG7900", ("SG-7900",), DIAMOND_MODELS),
        ((83,), "NR770R", ("NR-770R",), DIAMOND_MODELS),
        ((87,), "X200", (), DIAMOND_MODELS),
        ((91,), "X30", (), DIAMOND_MODELS),
        ((94,), "AZ505", (), DIAMOND_MODELS),
        ((95, 129), "SG7200", ("SG-7200",), DIAMOND_MODELS),
        ((96,), "SG9500M", ("SG-9500M",), DIAMOND_MODELS),
        ((124,), "AZ506", (), DIAMOND_MODELS),
        ((126,), "D220S", (), DIAMOND_MODELS),
        ((127,), "NR760H", (), DIAMOND_MODELS),
        ((128,), "SG7400", ("SG-7400",), DIAMOND_MODELS),
        ((130,), "SRH770", (), DIAMOND_MODELS),
        ((131,), "SRH805S", (), DIAMOND_MODELS),
    )),
    ("ANTENNA", "Yaesu", "八重洲", (
        ((102,), "ATAS-120", ("ATAS120",), YAESU_MAINTENANCE),
    )),
    ("ANTENNA", "Comet", "彗星", (
        ((107,), "SBB7", (), "https://www.cometantenna.com/product-category/amateur-radio/mobile/dualband/page/2/"),
    )),
    ("ANTENNA", None, None, (
        ((150,), "Original Antenna", (), "按用户确认，保留原表中文写法。"),
    )),
    ("ANTENNA", "Renqiu", "任丘", (
        ((151,), "4m GP", (), "用户确认原表所指为任丘牌 4m GP 天线。"),
    )),
)
