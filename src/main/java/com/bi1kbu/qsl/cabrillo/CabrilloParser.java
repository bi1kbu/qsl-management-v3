package com.bi1kbu.qsl.cabrillo;

import com.bi1kbu.qsl.adif.AdifDocument;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Converts Cabrillo 2.0/3.0 syntax into ADIF facts without inferring contest exchanges. */
public final class CabrilloParser {
    public static final String APP_PREFIX = "APP_QSLMANAGEMENT_CABRILLO_";

    public AdifDocument parse(byte[] bytes, CabrilloLayout layout) {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(layout, "layout");
        String text;
        try {
            text = StandardCharsets.US_ASCII.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) {
            return new AdifDocument(List.of(), List.of(), List.of(), List.of(issue(
                    "INVALID_CABRILLO_ENCODING", "Cabrillo 文件必须使用 ASCII 编码", null, 0)));
        }

        var headers = new ArrayList<AdifDocument.Field>();
        var rows = new ArrayList<SourceRow>();
        var issues = new ArrayList<AdifDocument.Issue>();
        boolean started = false;
        boolean ended = false;
        boolean first = true;
        String contest = null;
        int lineNumber = 0;
        for (String line : text.split("\\r\\n|\\r|\\n", -1)) {
            lineNumber++;
            if (line.isBlank()) continue;
            int colon = line.indexOf(':');
            String tag = colon < 0 ? "" : line.substring(0, colon).strip().toUpperCase(Locale.ROOT);
            String value = colon < 0 ? "" : line.substring(colon + 1).strip();
            if (first && !tag.equals("START-OF-LOG")) {
                issues.add(issue("INVALID_CABRILLO_STRUCTURE", "首行必须为 START-OF-LOG", null, lineNumber));
            }
            first = false;
            if (ended) {
                issues.add(issue("INVALID_CABRILLO_STRUCTURE", "END-OF-LOG 后不能出现其他内容", tag, lineNumber));
            }
            if (!tag.matches("[A-Z][A-Z0-9-]*")) {
                headers.add(app("UNPARSED_LINE", line, "S"));
                issues.add(issue("INVALID_CABRILLO_LINE", "Cabrillo 行缺少合法的标签和冒号", null, lineNumber));
                continue;
            }
            if (tag.equals("QSO") || tag.equals("X-QSO")) {
                rows.add(new SourceRow(lineNumber, line, value, tag.equals("X-QSO")));
                continue;
            }
            headers.add(new AdifDocument.Field(tag, value, "S", Map.of("rawLine", line)));
            if (!CabrilloValues.printable(value)) {
                issues.add(issue("INVALID_CABRILLO_HEADER", "Cabrillo 头部只能包含可打印的 ASCII 字符", tag, lineNumber));
            }
            switch (tag) {
                case "START-OF-LOG" -> {
                    if (started || ended || !rows.isEmpty()) {
                        issues.add(issue("INVALID_CABRILLO_STRUCTURE", "START-OF-LOG 只能出现在文件开头一次", tag, lineNumber));
                    }
                    started = true;
                    if (!value.equals("2.0") && !value.equals("3.0")) {
                        issues.add(issue("UNSUPPORTED_CABRILLO_VERSION", "仅支持 Cabrillo 2.0 和 3.0", tag, lineNumber));
                    }
                }
                case "END-OF-LOG" -> {
                    ended = true;
                    if (!value.isEmpty()) {
                        issues.add(issue("INVALID_CABRILLO_STRUCTURE", "END-OF-LOG 不能带有内容", tag, lineNumber));
                    }
                }
                case "CONTEST" -> {
                    if (contest != null) {
                        issues.add(issue("DUPLICATE_CABRILLO_CONTEST", "CONTEST 头部只能出现一次", tag, lineNumber));
                    } else {
                        contest = value;
                    }
                    if (!CabrilloValues.contest(value)) {
                        issues.add(issue("INVALID_CABRILLO_CONTEST", "CONTEST 必须为 1 至 32 位大写字母、数字或连字符", tag, lineNumber));
                    }
                }
                default -> { }
            }
        }
        if (!started) issues.add(issue("MISSING_CABRILLO_START", "缺少 START-OF-LOG", null, null));
        if (!ended) issues.add(issue("MISSING_CABRILLO_END", "缺少 END-OF-LOG", null, null));
        var records = new ArrayList<AdifDocument.Record>();
        for (SourceRow row : rows) {
            records.add(record(records.size() + 1, row, layout, contest, issues));
        }
        return new AdifDocument(headers, List.of(), records, issues);
    }

    private AdifDocument.Record record(int number, SourceRow row, CabrilloLayout layout,
            String contest, List<AdifDocument.Issue> fileIssues) {
        var fields = new ArrayList<AdifDocument.Field>();
        var issues = new ArrayList<AdifDocument.Issue>();
        if (!fileIssues.isEmpty()) {
            // File diagnostics remain in the batch header; avoid multiplying them by every QSO.
            issues.add(issue("INVALID_CABRILLO_DOCUMENT", "文件结构或头部存在错误，请先核对文件级诊断", null, null));
        }
        fields.add(app("QSO", row.raw(), "S"));
        fields.add(app("LAYOUT", layout.name(), "S"));
        if (row.excluded()) {
            issues.add(issue("EXCLUDED_CABRILLO_QSO", "X-QSO 是已排除的通联，仅保留原文，不导入", "X-QSO", row.line()));
        }
        if (!CabrilloValues.printable(row.raw())) {
            issues.add(issue("INVALID_CABRILLO_QSO", "QSO 行包含非法控制字符", "QSO", row.line()));
        }
        String[] tokens = row.value().isEmpty() ? new String[0] : row.value().split("[ \\t]+");
        int required = layout == CabrilloLayout.RST_EXCHANGE ? 10 : 8;
        if (tokens.length != required && tokens.length != required + 1) {
            issues.add(issue("INVALID_CABRILLO_COLUMNS", "所选布局需要 " + required
                    + " 列，另可带一列 0/1 发射机编号；不支持多项交换", "QSO", row.line()));
            return new AdifDocument.Record(number, fields, issues);
        }
        if (tokens.length == required + 1) {
            fields.add(app("TRANSMITTER", tokens[required], "S"));
            check(tokens[required].matches("[01]"), "TRANSMITTER", "发射机编号只能为 0 或 1", row, issues);
        }
        String frequency = tokens[0].toUpperCase(Locale.ROOT);
        fields.add(app("FREQ", tokens[0], "S"));
        if (CabrilloValues.BANDS.containsKey(frequency)) {
            fields.add(field("BAND", CabrilloValues.BANDS.get(frequency)));
        } else if (CabrilloValues.frequency(frequency)) {
            fields.add(field("FREQ", new BigDecimal(frequency).movePointLeft(3).stripTrailingZeros().toPlainString()));
        } else {
            check(false, "FREQ", "频率必须为 HF 整数 kHz 或 Cabrillo VHF/UHF 频段代码", row, issues);
        }
        String mode = tokens[1].toUpperCase(Locale.ROOT);
        fields.add(app("MODE", tokens[1], "S"));
        check(CabrilloValues.MODES.contains(mode), "MODE", "模式只能为 CW、PH、FM、RY 或 DG", row, issues);
        switch (mode) {
            case "CW", "FM" -> fields.add(field("MODE", mode));
            case "RY" -> fields.add(field("MODE", "RTTY"));
            // PH and DG do not identify a specific ADIF mode. Preserve the Cabrillo code only.
            default -> { }
        }
        check(CabrilloValues.date(tokens[2]), "QSO_DATE", "日期必须为有效的 UTC yyyy-mm-dd", row, issues);
        check(CabrilloValues.time(tokens[3]), "TIME_ON", "时间必须为有效的 UTC HHmm", row, issues);
        fields.add(field("QSO_DATE", tokens[2].replace("-", "")));
        fields.add(field("TIME_ON", tokens[3]));
        addCall(fields, issues, "STATION_CALLSIGN", tokens[4], row);
        if (layout == CabrilloLayout.RST_EXCHANGE) {
            check(CabrilloValues.rst(tokens[5]), "RST_SENT", "发送报告必须为有效的 RS 或 RST 报告", row, issues);
            check(CabrilloValues.rst(tokens[8]), "RST_RCVD", "接收报告必须为有效的 RS 或 RST 报告", row, issues);
            fields.add(field("RST_SENT", tokens[5]));
            check(CabrilloValues.exchange(tokens[6]), "STX_STRING", "发送交换必须为不超过 64 字符的单项 ASCII 值", row, issues);
            fields.add(field("STX_STRING", tokens[6]));
            addCall(fields, issues, "CALL", tokens[7], row);
            fields.add(field("RST_RCVD", tokens[8]));
            check(CabrilloValues.exchange(tokens[9]), "SRX_STRING", "接收交换必须为不超过 64 字符的单项 ASCII 值", row, issues);
            fields.add(field("SRX_STRING", tokens[9]));
        } else {
            String sent = tokens[5].toUpperCase(Locale.ROOT);
            String received = tokens[7].toUpperCase(Locale.ROOT);
            check(CabrilloValues.grid(sent), "MY_GRIDSQUARE", "发送网格必须为有效的 4、6、8、10 或 12 位网格", row, issues);
            check(CabrilloValues.grid(received), "GRIDSQUARE", "接收网格必须为有效的 4、6、8、10 或 12 位网格", row, issues);
            fields.add(field("STX_STRING", tokens[5]));
            addGrid(fields, "MY_GRIDSQUARE", sent);
            addCall(fields, issues, "CALL", tokens[6], row);
            fields.add(field("SRX_STRING", tokens[7]));
            addGrid(fields, "GRIDSQUARE", received);
        }
        if (contest != null && !contest.isEmpty()) fields.add(field("CONTEST_ID", contest));
        return new AdifDocument.Record(number, fields, issues);
    }

    private void addGrid(List<AdifDocument.Field> fields, String name, String value) {
        fields.add(field(name, value.substring(0, Math.min(value.length(), 8))));
        if (value.length() > 8) fields.add(field(name + "_EXT", value.substring(8)));
    }

    private void addCall(List<AdifDocument.Field> fields, List<AdifDocument.Issue> issues,
            String name, String value, SourceRow row) {
        String normalized = value.toUpperCase(Locale.ROOT);
        check(CabrilloValues.callsign(normalized), name, "呼号须为不超过 20 字符的字母数字段，可用 / 分隔", row, issues);
        fields.add(field(name, normalized));
    }

    private void check(boolean valid, String field, String message, SourceRow row, List<AdifDocument.Issue> issues) {
        if (!valid) issues.add(issue("INVALID_CABRILLO_VALUE", message, field, row.line()));
    }

    private static AdifDocument.Field field(String name, String value) {
        return new AdifDocument.Field(name, value, null, Map.of());
    }

    private static AdifDocument.Field app(String suffix, String value, String type) {
        return new AdifDocument.Field(APP_PREFIX + suffix, value, type,
                Map.of("PROGRAMID", "QSLMANAGEMENT", "FIELDNAME", "CABRILLO_" + suffix));
    }

    private static AdifDocument.Issue issue(String code, String message, String field, Integer line) {
        return new AdifDocument.Issue(code, line == null ? message : "第 " + line + " 行：" + message, field, null);
    }

    private record SourceRow(int line, String raw, String value, boolean excluded) { }
}
