package com.bi1kbu.qsl.qso;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The released ADIF 3.1.8 values used by QSO entry and search.
 * Source tables: https://www.adif.org.uk/318/ADIF_318.htm (III.B.2, 4, 6, 8, 10, 13, 25).
 * Mode/submode pairs follow III.B.10; III.B.25 confirms the pairings and separates the MFSK128 values
 * where III.B.10 omits a comma. The released tables do not list eleven pairs from III.B.10 in III.B.25.
 * DXCC membership includes deleted entity codes for historical records; this class does not infer
 * whether a code, ARRL section, or band was valid on a particular QSO date.
 */
public final class AdifValues {
    private static final Map<String, Set<String>> SUBMODES = submodes();
    private static final Set<String> MODES = Collections.unmodifiableSet(SUBMODES.keySet());
    private static final Set<String> IMPORT_ONLY_MODES = names("""
        AMTORFEC ASCI C4FM CHIP64 CHIP128 DOMINOF DSTAR FMHELL FSK31 GTOR HELL80 HFSK
        JT4A JT4B JT4C JT4D JT4E JT4F JT4G JT65A JT65B JT65C MFSK8 MFSK16 PAC2 PAC3 PAX2
        PCW PSK10 PSK31 PSK63 PSK63F PSK125 PSKAM10 PSKAM31 PSKAM50 PSKFEC31 PSKHELL
        QPSK31 QPSK63 QPSK125 THRBX
        """);
    private static final Map<String, BandRange> BANDS = bands();
    private static final Set<String> PROPAGATION_MODES = names("""
        AS AUE AUR BS ECH EME ES F2 FAI GWAVE INTERNET ION IRL LOS MS RPT RS SAT TEP TR
        """);
    private static final Set<String> CONTINENTS = names("NA SA EU AF OC AS AN");
    private static final Set<String> ARRL_SECTIONS = names("""
        AL AK AB AR AZ BC CO CT DE EB EMA ENY EPA EWA GA GH GTA ID IL IN IA KS KY LAX LA ME MB
        MAR MDC MI MN MS MO MT NE NV NB NH NM NLI NL NC ND NTX NFL NNJ NNY NT NWT NS OH OK ON
        ONE ONN ONS ORG OR PAC PE PR QC RI SV SDG SF SJV SB SCV SK SC SD STX SFL SNJ TN TER VI
        UT VT VA WCF WTX WV WMA WNY WPA WWA WI WY
        """);
    // Codes copied from the complete ADIF entity-code table, including deleted historical entities.
    private static final Set<Integer> DXCC_CODES = Arrays.stream("""
        0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31
        32 33 34 35 36 37 38 39 40 41 42 43 44 45 46 47 48 49 50 51 52 53 54 55 56 57 58 59 60
        61 62 63 64 65 66 67 68 69 70 71 72 74 75 76 77 78 79 80 81 82 84 85 86 88 89 90 91 93
        94 95 96 97 98 99 100 101 102 103 104 105 106 107 108 109 110 111 112 113 114 115 116
        117 118 119 120 122 123 124 125 126 127 128 129 130 131 132 133 134 135 136 137 138 139
        140 141 142 143 144 145 146 147 148 149 150 151 152 153 154 155 157 158 159 160 161 162
        163 164 165 166 167 168 169 170 171 172 173 174 175 176 177 178 179 180 181 182 183 184
        185 186 187 188 189 190 191 192 193 194 195 196 197 198 199 200 201 202 203 204 205 206
        207 208 209 210 211 212 213 214 215 216 217 218 219 220 221 222 223 224 225 226 227 228
        229 230 231 232 233 234 235 236 237 238 239 240 241 242 243 244 245 246 247 248 249 250
        251 252 253 254 255 256 257 258 259 260 261 262 263 264 265 266 267 268 269 270 271 272
        273 274 275 276 277 278 279 280 281 282 283 284 285 286 287 288 289 291 292 293 294 295
        296 297 298 299 301 302 303 304 305 306 307 308 309 312 315 318 321 324 327 330 333 336
        339 342 344 345 348 354 363 369 370 372 375 376 378 379 381 382 384 386 387 390 391 400
        401 402 404 406 408 409 410 411 412 414 416 420 422 424 428 430 432 434 436 438 440 442
        444 446 450 452 453 454 456 458 460 462 464 466 468 470 474 478 480 482 483 488 489 490
        492 493 497 499 501 502 503 504 505 506 507 508 509 510 511 512 513 514 515 516 517 518
        519 520 521 522
        """.trim().split("\\s+")).map(Integer::parseInt).collect(Collectors.toUnmodifiableSet());

    private AdifValues() { }

    /** Stable, read-only options for QSO entry, exported from the same tables as validation. */
    public static Options options() {
        Map<String, List<String>> modes = new TreeMap<>();
        SUBMODES.forEach((mode, submodes) -> modes.put(mode, submodes.stream().sorted().toList()));
        List<BandOption> bands = BANDS.entrySet().stream()
            .sorted(Comparator.comparing(entry -> entry.getValue().lower()))
            .map(entry -> new BandOption(entry.getKey().toLowerCase(Locale.ROOT), decimal(entry.getValue().lower()),
                decimal(entry.getValue().upper())))
            .toList();
        return new Options("3.1.8", Collections.unmodifiableMap(modes), bands,
            PROPAGATION_MODES.stream().sorted().toList(), CONTINENTS.stream().sorted().toList(),
            ARRL_SECTIONS.stream().sorted().toList());
    }

    public record Options(String version, Map<String, List<String>> modes, List<BandOption> bands,
                          List<String> propModes, List<String> continents, List<String> arrlSections) { }

    public record BandOption(String name, String from, String to) { }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** True for a current MODE value usable for new entry. */
    public static boolean isMode(String value) {
        return MODES.contains(normalize(value));
    }

    /** True for a deprecated MODE spelling that ADIF marks import-only. */
    public static boolean isImportOnlyMode(String value) {
        return IMPORT_ONLY_MODES.contains(normalize(value));
    }

    /** True only when the submode is valid for the supplied current mode. */
    public static boolean isSubmode(String mode, String submode) {
        Set<String> values = SUBMODES.get(normalize(mode));
        return values != null && values.contains(normalize(submode));
    }

    /** True when a value appears as a submode under any current mode. */
    public static boolean isSubmode(String submode) {
        String value = normalize(submode);
        return !value.isEmpty() && SUBMODES.values().stream().anyMatch(values -> values.contains(value));
    }

    /** Current submodes for a mode, or an empty set for an unknown mode. */
    public static Set<String> submodesFor(String mode) {
        return SUBMODES.getOrDefault(normalize(mode), Set.of());
    }

    public static boolean isBand(String value) {
        return BANDS.containsKey(normalize(value));
    }

    /** Returns true when the MHz value is inside the official inclusive limits for a band. */
    public static boolean frequencyWithinBand(BigDecimal mhz, String band) {
        BandRange range = BANDS.get(normalize(band));
        return mhz != null && range != null && range.contains(mhz);
    }

    /** Returns the matching bands in ADIF table order. Null frequencies yield no candidates. */
    public static List<String> bandsForFrequency(BigDecimal mhz) {
        if (mhz == null) {
            return List.of();
        }
        return BANDS.entrySet().stream().filter(entry -> entry.getValue().contains(mhz))
            .map(entry -> entry.getKey().toLowerCase(Locale.ROOT)).toList();
    }

    /** A frequency can supply a missing band only when it identifies exactly one table entry. */
    public static String uniqueBandForFrequency(BigDecimal mhz) {
        var matches = bandsForFrequency(mhz);
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    public static boolean isPropMode(String value) {
        return PROPAGATION_MODES.contains(normalize(value));
    }

    public static boolean isCont(String value) {
        return CONTINENTS.contains(normalize(value));
    }

    public static boolean isArrlSect(String value) {
        return ARRL_SECTIONS.contains(normalize(value));
    }

    public static boolean isDxcc(int code) {
        return DXCC_CODES.contains(code);
    }

    public static boolean isDxcc(String value) {
        String code = value == null ? "" : value.trim();
        if (!code.matches("\\d+")) {
            return false;
        }
        try {
            return isDxcc(Integer.parseInt(code));
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static Set<String> names(String values) {
        return Arrays.stream(values.trim().split("\\s+")).map(AdifValues::normalize)
            .collect(Collectors.toUnmodifiableSet());
    }

    private static Map<String, Set<String>> submodes() {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        String values = """
            AM|
            ARDOP|
            ATV|
            CHIP|CHIP64,CHIP128
            CLO|
            CONTESTI|
            CW|PCW
            DIGITALVOICE|C4FM,DMR,DSTAR,FREEDV,M17
            DOMINO|DOM-M,DOM4,DOM5,DOM8,DOM11,DOM16,DOM22,DOM44,DOM88,DOMINOEX,DOMINOF
            DYNAMIC|FREEDATA,VARA HF,VARA SATELLITE,VARA FM 1200,VARA FM 9600
            FAX|
            FM|
            FSK441|
            FSK|SCAMP_FAST,SCAMP_SLOW,SCAMP_VSLOW
            FT8|
            HELL|FMHELL,FSKH105,FSKH245,FSKHELL,HELL80,HELLX5,HELLX9,HFSK,PSKHELL,SLOWHELL
            ISCAT|ISCAT-A,ISCAT-B
            JT4|JT4A,JT4B,JT4C,JT4D,JT4E,JT4F,JT4G
            JT6M|
            JT9|JT9-1,JT9-2,JT9-5,JT9-10,JT9-30,JT9A,JT9B,JT9C,JT9D,JT9E,JT9E FAST,JT9F,JT9F FAST,JT9G,JT9G FAST,JT9H,JT9H FAST
            JT44|
            JT65|JT65A,JT65B,JT65B2,JT65C,JT65C2
            MFSK|FSQCALL,FST4,FST4W,FT2,FT4,JS8,JTMS,JTTY,MFSK4,MFSK8,MFSK11,MFSK16,MFSK22,MFSK31,MFSK32,MFSK64,MFSK64L,MFSK128,MFSK128L,Q65
            MSK144|
            MTONE|SCAMP_OO,SCAMP_OO_SLW
            MT63|
            OFDM|RIBBIT_PIX,RIBBIT_SMS
            OLIVIA|OLIVIA 4/125,OLIVIA 4/250,OLIVIA 8/250,OLIVIA 8/500,OLIVIA 16/500,OLIVIA 16/1000,OLIVIA 32/1000
            OPERA|OPERA-BEACON,OPERA-QSO
            PAC|PAC2,PAC3,PAC4
            PAX|PAX2
            PKT|
            PSK|8PSK125,8PSK125F,8PSK125FL,8PSK250,8PSK250F,8PSK250FL,8PSK500,8PSK500F,8PSK1000,8PSK1000F,8PSK1200F,FSK31,PSK10,PSK31,PSK63,PSK63F,PSK63RC4,PSK63RC5,PSK63RC10,PSK63RC20,PSK63RC32,PSK125,PSK125C12,PSK125R,PSK125RC10,PSK125RC12,PSK125RC16,PSK125RC4,PSK125RC5,PSK250,PSK250C6,PSK250R,PSK250RC2,PSK250RC3,PSK250RC5,PSK250RC6,PSK250RC7,PSK500,PSK500C2,PSK500C4,PSK500R,PSK500RC2,PSK500RC3,PSK500RC4,PSK800C2,PSK800RC2,PSK1000,PSK1000C2,PSK1000R,PSK1000RC2,PSKAM10,PSKAM31,PSKAM50,PSKFEC31,QPSK31,QPSK63,QPSK125,QPSK250,QPSK500,SIM31
            PSK2K|
            Q15|
            QRA64|QRA64A,QRA64B,QRA64C,QRA64D,QRA64E
            ROS|ROS-EME,ROS-HF,ROS-MF
            RTTY|ASCI
            RTTYM|
            SSB|LSB,USB
            SSTV|
            T10|
            THOR|THOR-M,THOR4,THOR5,THOR8,THOR11,THOR16,THOR22,THOR25X4,THOR50X1,THOR50X2,THOR100
            THRB|THRBX,THRBX1,THRBX2,THRBX4,THROB1,THROB2,THROB4
            TOR|AMTORFEC,GTOR,NAVTEX,SITORB
            V4|
            VOI|
            WINMOR|
            WSPR|
            """;
        for (String row : values.split("\\R")) {
            String[] parts = row.split("\\|", -1);
            Set<String> submodes = parts.length == 1 || parts[1].isBlank()
                ? Set.of() : Arrays.stream(parts[1].split(",")).map(AdifValues::normalize)
                    .collect(Collectors.toUnmodifiableSet());
            result.put(normalize(parts[0]), submodes);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, BandRange> bands() {
        Map<String, BandRange> result = new LinkedHashMap<>();
        String values = """
            2190m|0.1357|0.1378
            630m|0.472|0.479
            560m|0.501|0.504
            160m|1.8|2.0
            80m|3.5|4.0
            60m|5.06|5.45
            40m|7.0|7.3
            30m|10.1|10.15
            20m|14.0|14.35
            17m|18.068|18.168
            15m|21.0|21.45
            12m|24.890|24.99
            10m|28.0|29.7
            8m|40|45
            6m|50|54
            5m|54.000001|69.9
            4m|70|71
            2m|144|148
            1.25m|222|225
            70cm|420|450
            33cm|902|928
            23cm|1240|1300
            13cm|2300|2450
            9cm|3300|3500
            6cm|5650|5925
            3cm|10000|10500
            1.25cm|24000|24250
            6mm|47000|47200
            4mm|75500|81000
            2.5mm|119980|123000
            2mm|134000|149000
            1mm|241000|250000
            submm|300000|7500000
            """;
        for (String row : values.split("\\R")) {
            String[] parts = row.split("\\|");
            result.put(normalize(parts[0]), new BandRange(new BigDecimal(parts[1]), new BigDecimal(parts[2])));
        }
        return Collections.unmodifiableMap(result);
    }

    private record BandRange(BigDecimal lower, BigDecimal upper) {
        boolean contains(BigDecimal mhz) {
            return mhz.compareTo(lower) >= 0 && mhz.compareTo(upper) <= 0;
        }
    }
}
