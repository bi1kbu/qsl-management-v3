package com.bi1kbu.qsl.cabrillo;

import com.bi1kbu.qsl.adif.AdifDocument;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Serializes projected Cabrillo tokens; selection and correction policy belongs to the export use case. */
public final class CabrilloWriter {
    public byte[] write(AdifDocument document, CabrilloLayout layout) {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(layout, "layout");
        if (!document.issues().isEmpty()) throw invalid("文件包含解析错误");
        if (document.records().isEmpty()) throw invalid("至少需要一条通联");
        var result = new StringBuilder("START-OF-LOG: 3.0\r\n");
        for (AdifDocument.Field header : document.headerFields()) {
            if (!header.name().matches("[A-Z][A-Z0-9-]*")
                    || Set.of("START-OF-LOG", "END-OF-LOG", "QSO", "X-QSO").contains(header.name())) {
                throw invalid("非法头部标签：" + header.name());
            }
            if (header.value() == null || !CabrilloValues.printable(header.value())) {
                throw invalid("头部必须为单行 ASCII：" + header.name());
            }
            if (header.name().equals("CONTEST") && !CabrilloValues.contest(header.value())) {
                throw invalid("CONTEST 必须为 1 至 32 位大写字母、数字或连字符");
            }
            if (header.name().equals("CALLSIGN") && !CabrilloValues.callsign(header.value())) {
                throw invalid("CALLSIGN 不是合法的 Cabrillo 呼号");
            }
            result.append(header.name()).append(": ").append(header.value()).append("\r\n");
        }
        for (AdifDocument.Record record : document.records()) {
            if (!record.issues().isEmpty()) throw invalid("通联 " + record.number() + " 包含解析错误");
            Map<String, String> fields = new LinkedHashMap<>();
            for (AdifDocument.Field field : record.fields()) {
                if (fields.putIfAbsent(field.name(), field.value()) != null) {
                    throw invalid("通联字段重复：" + field.name());
                }
            }
            String frequency = required(fields, "FREQ");
            String mode = required(fields, "MODE");
            if (!CabrilloValues.frequency(frequency)) throw invalid("FREQ 必须已转换为 Cabrillo 频率或频段代码");
            if (!CabrilloValues.MODES.contains(mode)) throw invalid("MODE 必须已转换为 Cabrillo 模式代码");
            String date = required(fields, "QSO_DATE");
            if (!date.matches("[0-9]{8}")) throw invalid("QSO_DATE 必须为 yyyyMMdd");
            date = date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6);
            if (!CabrilloValues.date(date)) throw invalid("QSO_DATE 不是有效日期");
            String time = required(fields, "TIME_ON");
            if (!CabrilloValues.time(time)) throw invalid("TIME_ON 必须为有效的 HHmm");
            var tokens = new ArrayList<String>();
            tokens.add(frequency);
            tokens.add(mode);
            tokens.add(date);
            tokens.add(time);
            tokens.add(callsign(fields, "STATION_CALLSIGN"));
            if (layout == CabrilloLayout.RST_EXCHANGE) {
                tokens.add(rst(fields, "RST_SENT"));
                tokens.add(exchange(fields, "STX_STRING"));
                tokens.add(callsign(fields, "CALL"));
                tokens.add(rst(fields, "RST_RCVD"));
                tokens.add(exchange(fields, "SRX_STRING"));
            } else {
                tokens.add(grid(fields, "MY_GRIDSQUARE"));
                tokens.add(callsign(fields, "CALL"));
                tokens.add(grid(fields, "GRIDSQUARE"));
            }
            String transmitter = fields.get(CabrilloParser.APP_PREFIX + "TRANSMITTER");
            if (transmitter != null) {
                if (!transmitter.matches("[01]")) throw invalid("发射机编号只能为 0 或 1");
                tokens.add(transmitter);
            }
            result.append("QSO: ").append(String.join(" ", tokens)).append("\r\n");
        }
        return result.append("END-OF-LOG:\r\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static String required(Map<String, String> fields, String name) {
        String value = fields.get(name);
        if (value == null || !CabrilloValues.token(value)) throw invalid(name + " 必须为单项 ASCII 值");
        return value;
    }

    private static String callsign(Map<String, String> fields, String name) {
        String value = required(fields, name);
        if (!CabrilloValues.callsign(value)) throw invalid(name + " 不是合法的 Cabrillo 呼号");
        return value;
    }

    private static String rst(Map<String, String> fields, String name) {
        String value = required(fields, name);
        if (!CabrilloValues.rst(value)) throw invalid(name + " 必须为有效的 RS 或 RST 报告");
        return value;
    }

    private static String grid(Map<String, String> fields, String name) {
        String value = required(fields, name);
        if (!CabrilloValues.grid(value)) throw invalid(name + " 不是合法的网格");
        return value;
    }

    private static String exchange(Map<String, String> fields, String name) {
        String value = required(fields, name);
        if (!CabrilloValues.exchange(value)) throw invalid(name + " 必须为不超过 64 字符的单项 ASCII 值");
        return value;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("Cabrillo：" + message);
    }
}
