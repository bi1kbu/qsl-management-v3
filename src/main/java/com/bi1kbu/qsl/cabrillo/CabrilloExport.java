package com.bi1kbu.qsl.cabrillo;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifExport;
import com.bi1kbu.qsl.exportlog.ExportModels;
import com.bi1kbu.qsl.qso.AdifValues;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Projects current QSO facts into one explicitly selected Cabrillo exchange layout. */
public final class CabrilloExport {
    private static final String SOURCE_MODE = "APP_QSLMANAGEMENT_CABRILLO_MODE";
    private static final String TRANSMITTER = "APP_QSLMANAGEMENT_CABRILLO_TRANSMITTER";
    private static final Set<String> COMMON = Set.of("QSO_DATE", "TIME_ON", "STATION_CALLSIGN", "CALL",
        "CONTEST_ID", "FREQ", "BAND", "MODE");
    private static final Set<String> RST_FIELDS = Set.of("RST_SENT", "RST_RCVD", "STX_STRING", "SRX_STRING");
    private static final Set<String> GRID_FIELDS = Set.of("MY_GRIDSQUARE", "GRIDSQUARE");
    // These named ADIF data modes have an explicit digital meaning. Voice, image and unknown modes
    // are not inferred from spelling or from the selected contest layout.
    private static final Set<String> DIGITAL_MODES = Set.of(
        "ARDOP", "CHIP", "CLO", "CONTESTI", "DOMINO", "DYNAMIC", "FSK441", "FSK", "FT8",
        "ISCAT", "JT4", "JT6M", "JT9", "JT44", "JT65", "MFSK", "MSK144", "MTONE", "MT63",
        "OFDM", "OLIVIA", "OPERA", "PAC", "PAX", "PKT", "PSK", "PSK2K", "Q15", "QRA64",
        "ROS", "RTTYM", "T10", "THOR", "THRB", "TOR", "V4", "WINMOR", "WSPR");

    private CabrilloExport() { }

    public static AdifExport.Result project(ExportModels.Format format, List<AdifExport.Input> inputs,
            List<ExportModels.Correction> corrections) {
        if (format != ExportModels.Format.CABRILLO_RST && format != ExportModels.Format.CABRILLO_GRID) {
            throw new IllegalArgumentException("A Cabrillo exchange layout is required");
        }
        Set<String> layoutFields = format == ExportModels.Format.CABRILLO_RST ? RST_FIELDS : GRID_FIELDS;
        var requested = new LinkedHashMap<Key, String>();
        for (var correction : corrections) {
            var key = new Key(correction.qsoId(), correction.fieldName().toUpperCase(Locale.ROOT));
            if ((!COMMON.contains(key.field()) && !layoutFields.contains(key.field()))
                    || correction.value() == null || correction.value().isBlank()
                    || requested.putIfAbsent(key, correction.value()) != null) {
                throw new IllegalArgumentException("Unknown, empty or duplicate Cabrillo correction: " + key);
            }
        }
        var issues = new ArrayList<ExportModels.Issue>();
        var rows = new ArrayList<ExportModels.Row>();
        var records = new ArrayList<AdifDocument.Record>();
        var versions = new ArrayList<ExportModels.Version>();
        var seen = new HashSet<String>();
        var contests = new HashSet<String>();
        var stations = new HashSet<String>();
        for (var input : inputs) {
            if (!seen.add(input.qsoId())) throw new IllegalArgumentException("Duplicate QSO in export");
            var row = new Row(input, requested, issues);
            String contest = row.token("CONTEST_ID", CabrilloValues::contest);
            if (contest != null) contests.add(contest);
            String station = row.token("STATION_CALLSIGN", CabrilloValues::callsign);
            if (station != null) stations.add(station);
            row.emit("STATION_CALLSIGN", station);
            row.emit("CALL", row.token("CALL", CabrilloValues::callsign));
            row.date();
            row.time();
            row.frequency();
            row.mode();
            if (format == ExportModels.Format.CABRILLO_RST) {
                row.emit("RST_SENT", row.token("RST_SENT", CabrilloValues::rst));
                row.emit("RST_RCVD", row.token("RST_RCVD", CabrilloValues::rst));
                row.exchange("STX_STRING", "STX");
                row.exchange("SRX_STRING", "SRX");
            } else {
                row.grid("MY_GRIDSQUARE");
                row.grid("GRIDSQUARE");
            }
            String transmitter = row.source.get(TRANSMITTER);
            if (transmitter != null) {
                row.used.add(TRANSMITTER);
                if (transmitter.equals("0") || transmitter.equals("1")) row.emit(TRANSMITTER, transmitter);
                else row.problem(TRANSMITTER, "INVALID_TRANSMITTER", "发射机编号须为 0 或 1", true, false);
            }
            row.source.forEach((name, value) -> {
                if (!row.used.contains(name) && value != null && !value.isEmpty()) {
                    row.problem(name, "CABRILLO_FIELD_OMITTED", "所选 Cabrillo 布局未输出此字段", false, true);
                }
            });
            rows.add(new ExportModels.Row(input.qsoId(), input.fields().call(),
                input.fields().qsoDate() == null ? null : input.fields().qsoDate().toString(), List.copyOf(row.preview)));
            records.add(new AdifDocument.Record(records.size() + 1, row.output, List.of()));
            versions.add(new ExportModels.Version(input.qsoId(), input.version()));
        }
        if (requested.keySet().stream().anyMatch(key -> !seen.contains(key.qsoId()))) {
            throw new IllegalArgumentException("Correction references a QSO outside the export selection");
        }
        if (inputs.isEmpty()) issue(issues, null, null, "EMPTY_EXPORT", "当前范围没有可导出的通联记录", true, false);
        if (contests.size() > 1) issue(issues, null, "CONTEST_ID", "MIXED_CONTESTS",
            "一个 Cabrillo 文件只能包含同一比赛，请收窄范围或核对本次修正", true, false);
        if (stations.size() > 1) issue(issues, null, "STATION_CALLSIGN", "MIXED_STATIONS",
            "一个 Cabrillo 文件须使用同一我方完整呼号，请收窄范围或核对本次修正", true, false);
        var header = new ArrayList<AdifDocument.Field>();
        if (contests.size() == 1) header.add(field("CONTEST", contests.iterator().next()));
        if (stations.size() == 1) header.add(field("CALLSIGN", stations.iterator().next()));
        var preview = new ExportModels.Preview(format, List.copyOf(versions), List.copyOf(rows),
            List.copyOf(issues), issues.stream().noneMatch(ExportModels.Issue::blocking));
        return new AdifExport.Result(preview, new AdifDocument(header, List.of(), records, List.of()));
    }

    private static final class Row {
        private final String id;
        private final Map<String, String> original;
        private final Map<String, String> source;
        private final Set<String> used = new HashSet<>();
        private final Set<String> corrected = new HashSet<>();
        private final List<AdifDocument.Field> output = new ArrayList<>();
        private final List<ExportModels.OutputField> preview = new ArrayList<>();
        private final List<ExportModels.Issue> issues;

        private Row(AdifExport.Input input, Map<Key, String> corrections, List<ExportModels.Issue> issues) {
            this.id = input.qsoId();
            this.issues = issues;
            source = AdifExport.sourceFields(input.fields());
            var retainedNames = new HashSet<String>();
            for (var retained : input.retained()) {
                String name = retained.name().toUpperCase(Locale.ROOT);
                if (!retainedNames.add(name)) problem(name, "DUPLICATE_SOURCE_FIELD", "当前保留字段中有同名重复项", true, false);
                // A current mapped fact, including its intentional absence, owns its value.
                if (!com.bi1kbu.qsl.adif.AdifMapper.isMappedField(name)) source.putIfAbsent(name, retained.field().value());
            }
            original = new LinkedHashMap<>(source);
            corrections.forEach((key, value) -> {
                if (key.qsoId().equals(id)) {
                    source.put(key.field(), value);
                    corrected.add(key.field());
                }
            });
        }

        private String read(String name) {
            used.add(name);
            String value = source.get(name);
            preview.add(new ExportModels.OutputField(name, original.get(name), value, true));
            if (value == null || value.isEmpty()) {
                problem(name, "MISSING_CABRILLO_FIELD", "缺少 " + name + "，请补充事实或填写本次修正", true, false);
                return null;
            }
            return value;
        }

        private String token(String name, Predicate<String> valid) {
            String value = read(name);
            if (value == null) return null;
            value = switch (name) {
                case "CONTEST_ID", "STATION_CALLSIGN", "CALL" -> value.toUpperCase(Locale.ROOT);
                default -> value;
            };
            if (!valid.test(value)) {
                problem(name, "INVALID_CABRILLO_FIELD", name + " 不符合所选 Cabrillo 布局，不能包含空白或非 ASCII 字符", true, false);
                return null;
            }
            return value;
        }

        private void date() {
            String value = read("QSO_DATE");
            if (value == null) return;
            try {
                if (!value.matches("[0-9]{8}")) throw new DateTimeException("date precision");
                if (LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE).getYear() < 1) throw new DateTimeException("year");
                emit("QSO_DATE", value);
            } catch (DateTimeException invalid) {
                problem("QSO_DATE", "INVALID_CABRILLO_DATE", "日期须为有效 UTC 日期 YYYYMMDD", true, false);
            }
        }

        private void time() {
            String value = read("TIME_ON");
            if (value == null) return;
            try {
                if (!value.matches("[0-9]{4}([0-9]{2})?")) throw new DateTimeException("time precision");
                LocalTime.of(Integer.parseInt(value.substring(0, 2)), Integer.parseInt(value.substring(2, 4)),
                    value.length() == 6 ? Integer.parseInt(value.substring(4)) : 0);
                if (value.length() == 6) problem("TIME_ON", "SECONDS_OMITTED", "Cabrillo 时间只保留 UTC 时分，本次未输出秒", false, true);
                emit("TIME_ON", value.substring(0, 4));
            } catch (DateTimeException invalid) {
                problem("TIME_ON", "INVALID_CABRILLO_TIME", "时间须为有效 UTC 时间 HHmm 或 HHmmss", true, false);
            }
        }

        private void frequency() {
            String raw = source.get("FREQ");
            String band = source.get("BAND");
            used.add("FREQ");
            used.add("BAND");
            preview.add(new ExportModels.OutputField("FREQ", original.get("FREQ"), raw, true));
            preview.add(new ExportModels.OutputField("BAND", original.get("BAND"), band, true));
            String bandToken = bandToken(band);
            if (raw == null || raw.isEmpty()) {
                if (bandToken != null) emit("FREQ", bandToken);
                else problem("FREQ", "MISSING_CABRILLO_FREQUENCY", "缺少实际频率且波段没有对应的 Cabrillo 代码；FREQ 修正单位为 MHz", true, false);
                return;
            }
            final BigDecimal mhz;
            try {
                if (!raw.matches("[0-9]+(?:\\.[0-9]+)?")) throw new NumberFormatException("plain decimal required");
                mhz = new BigDecimal(raw);
                if (mhz.signum() <= 0) throw new NumberFormatException("positive required");
            } catch (NumberFormatException invalid) {
                problem("FREQ", "INVALID_CABRILLO_FREQUENCY", "FREQ 须为正数，单位为 MHz", true, false);
                return;
            }
            if (band != null && !AdifValues.frequencyWithinBand(mhz, band)) {
                problem("BAND", "FREQUENCY_BAND_CONFLICT", "实际频率与已填波段不一致，请核对当前资料或本次修正", true, false);
                return;
            }
            if (mhz.compareTo(BigDecimal.valueOf(50)) >= 0) {
                if (bandToken == null && band == null) {
                    String derived = AdifValues.uniqueBandForFrequency(mhz);
                    bandToken = bandToken(derived);
                }
                if (bandToken == null) problem("FREQ", "UNSUPPORTED_CABRILLO_BAND", "实际频率没有对应的已支持 Cabrillo 波段代码", true, false);
                else {
                    emit("FREQ", bandToken);
                    problem("FREQ", "FREQUENCY_PRECISION_OMITTED", "此波段按 Cabrillo 波段代码 " + bandToken + " 输出，不保留实际频率", false, true);
                }
                return;
            }
            try {
                String khz = mhz.movePointRight(3).toBigIntegerExact().toString();
                String markerBand = CabrilloValues.BANDS.get(khz);
                if (!CabrilloValues.frequency(khz)) {
                    problem("FREQ", "UNSUPPORTED_CABRILLO_FREQUENCY", "频率不符合已支持的 Cabrillo kHz 范围", true, false);
                } else if (markerBand != null && !AdifValues.frequencyWithinBand(mhz, markerBand)) {
                    problem("FREQ", "AMBIGUOUS_CABRILLO_FREQUENCY", "此 kHz 数值与 Cabrillo VHF 波段代码重合，无法无歧义输出", true, false);
                } else {
                    emit("FREQ", khz);
                    if (markerBand != null) problem("FREQ", "FREQUENCY_PRECISION_OMITTED",
                        "实际频率与 Cabrillo 波段标记 " + khz + " 相同，文件无法区别实际频率与仅知波段", false, true);
                }
            } catch (ArithmeticException invalid) {
                problem("FREQ", "SUB_KHZ_PRECISION", "Cabrillo HF 频率须为整数 kHz，请用 MHz 单位填写本次修正；不会自动舍入", true, false);
            }
        }

        private void mode() {
            String mode = source.get("MODE");
            if (mode == null || mode.isEmpty()) {
                String raw = source.get(SOURCE_MODE);
                String normalized = raw == null ? null : raw.toUpperCase(Locale.ROOT);
                if ("PH".equals(normalized) || "DG".equals(normalized)) {
                    used.add(SOURCE_MODE);
                    used.add("MODE");
                    preview.add(new ExportModels.OutputField("MODE", raw, raw, true));
                    emit("MODE", normalized);
                    return;
                }
            }
            mode = read("MODE");
            if (mode == null) return;
            String upper = mode.toUpperCase(Locale.ROOT);
            String wire = switch (upper) {
                case "CW", "FM", "PH", "DG", "RY" -> upper;
                case "SSB", "AM" -> "PH";
                case "RTTY" -> "RY";
                default -> DIGITAL_MODES.contains(upper) ? "DG" : null;
            };
            if (wire == null) problem("MODE", "UNSUPPORTED_CABRILLO_MODE", "没有已确认的 Cabrillo 模式映射，请核对后填写 CW／PH／FM／RY／DG 本次修正", true, false);
            else {
                emit("MODE", wire);
                if (wire.equals("PH") && !upper.equals("PH") || wire.equals("DG") && !upper.equals("DG")) {
                    problem("MODE", "MODE_DETAIL_OMITTED", "模式 " + mode + " 按 " + wire + " 输出，不保留具体模式名称", false, true);
                }
            }
        }

        private void exchange(String name, String numeric) {
            if (!source.containsKey(name) && source.containsKey(numeric)) {
                source.put(name, source.get(numeric));
                used.add(numeric);
            }
            emit(name, token(name, CabrilloValues::exchange));
        }

        private void grid(String name) {
            String value = read(name);
            if (value == null) return;
            value = value.toUpperCase(Locale.ROOT);
            String extensionName = name + "_EXT";
            String extension = source.get(extensionName);
            if (extension != null && !extension.isEmpty()) {
                used.add(extensionName);
                preview.add(new ExportModels.OutputField(extensionName, original.get(extensionName), extension, false));
                if (corrected.contains(name)) {
                    problem(extensionName, "GRID_EXTENSION_OMITTED", "本次完整网格修正覆盖旧扩展，本次未另行拼接该扩展", false, true);
                } else {
                    String originalGrid = source.get(name.equals("MY_GRIDSQUARE") ? "STX_STRING" : "SRX_STRING");
                    String complete = value + extension.toUpperCase(Locale.ROOT);
                    // The QSO editor owns the current grid; an old retained suffix alone cannot prove
                    // it still belongs to a changed location. Only an unchanged GRID source is enough.
                    if (value.length() != 8 || !"GRID".equals(source.get("APP_QSLMANAGEMENT_CABRILLO_LAYOUT"))
                            || originalGrid == null || !complete.equalsIgnoreCase(originalGrid)
                            || !CabrilloValues.grid(complete)) {
                        problem(name, "GRID_EXTENSION_REVIEW_REQUIRED",
                            "无法确认保留的网格扩展仍属于当前地点，请核对后在 " + name + " 填写本次完整网格修正", true, false);
                        return;
                    }
                    value = complete;
                }
            }
            if (!CabrilloValues.grid(value)) {
                problem(name, "INVALID_CABRILLO_GRID", "网格须为有效 Maidenhead 网格，至少四位", true, false);
                return;
            }
            emit(name, value);
        }

        private void emit(String name, String value) { if (value != null) output.add(field(name, value)); }
        private void problem(String field, String code, String message, boolean blocking, boolean omitted) {
            issue(issues, id, field, code, message, blocking, omitted);
        }
    }

    private static AdifDocument.Field field(String name, String value) {
        return new AdifDocument.Field(name, value, null, Map.of());
    }

    private static String bandToken(String band) {
        if (band == null) return null;
        return CabrilloValues.BANDS.entrySet().stream().filter(entry -> entry.getValue().equalsIgnoreCase(band))
            .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private static void issue(List<ExportModels.Issue> issues, String qsoId, String field, String code,
            String message, boolean blocking, boolean omitted) {
        issues.add(new ExportModels.Issue(qsoId, field, code, message, blocking, omitted));
    }

    private record Key(String qsoId, String field) { }
}
