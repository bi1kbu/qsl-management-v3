package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A literal placeholder language, with no expression evaluation or access to private QSO fields. */
public final class EqslTemplateText {
    private static final Pattern FIELD = Pattern.compile("\\{\\{\\s*([A-Za-z][A-Za-z0-9]*)\\s*}}");
    public static final List<EqslTemplateModels.Field> FIELDS = List.of(
        field("stationCallsign", "本台呼号", ""), field("call", "对方呼号", ""),
        field("qsoDate", "通联日期", "UTC"), field("timeOn", "开始时间", "UTC"),
        field("band", "波段", ""), field("freq", "频率", "MHz"), field("mode", "模式", ""),
        field("rstSent", "发出报告", ""), field("rstRcvd", "收到报告", ""),
        field("myCity", "本台位置", ""), field("myGridsquare", "本台网格", ""),
        field("qth", "对方位置", ""), field("gridsquare", "对方网格", ""),
        field("myRig", "本台设备", ""), field("myAntenna", "本台天线", ""), field("txPwr", "本台功率", "W"),
        field("rig", "对方设备", ""), field("antenna", "对方天线", ""), field("rxPwr", "对方功率", "W"),
        field("name", "对方姓名", ""), field("qslmsg", "卡片附言", ""), field("operator", "操作员", ""));
    private static final Set<String> ALLOWED = FIELDS.stream().map(EqslTemplateModels.Field::id)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());

    private EqslTemplateText() { }

    public static void validate(String content) { replace(content, Map.of()); }

    public static String replace(String content, Map<String, String> values) {
        if (content == null || content.length() > EqslPngRenderer.MAX_TEXT_LENGTH) {
            throw InputText.invalid("文本内容须提供，且不能超过 4000 个 UTF-16 字符");
        }
        // Reject malformed input before persistence can replace an unpaired surrogate during UTF-8 encoding.
        for (int offset = 0; offset < content.length();) {
            int point = content.codePointAt(offset);
            if (point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE) {
                throw InputText.invalid("模板文字包含不完整的 Unicode 字符");
            }
            offset += Character.charCount(point);
        }
        var result = new StringBuilder();
        Matcher matcher = FIELD.matcher(content);
        int start = 0;
        while (matcher.find()) {
            literal(content.substring(start, matcher.start()));
            if (!ALLOWED.contains(matcher.group(1))) { throw InputText.invalid("电子卡模板包含不支持的通联字段"); }
            result.append(content, start, matcher.start()).append(values.getOrDefault(matcher.group(1), ""));
            if (result.length() > EqslPngRenderer.MAX_TEXT_LENGTH) { throw InputText.invalid("替换后的文本内容超过 4000 个 UTF-16 字符"); }
            start = matcher.end();
        }
        literal(content.substring(start));
        result.append(content, start, content.length());
        if (result.length() > EqslPngRenderer.MAX_TEXT_LENGTH) { throw InputText.invalid("替换后的文本内容超过 4000 个 UTF-16 字符"); }
        return result.toString();
    }

    private static void literal(String value) {
        if (value.contains("{{") || value.contains("}}")) { throw InputText.invalid("字段占位符须使用 {{field}} 格式"); }
    }

    public static Map<String, String> values(ApiModels.QsoView qso) {
        var result = new HashMap<String, String>();
        put(result, "stationCallsign", qso.stationCallsign()); put(result, "call", qso.call());
        put(result, "qsoDate", qso.qsoDate()); put(result, "timeOn", qso.timeOn());
        put(result, "band", qso.band()); put(result, "freq", qso.freq()); put(result, "mode", qso.mode());
        put(result, "myCity", qso.myCity()); put(result, "myGridsquare", qso.myGridsquare());
        put(result, "qth", qso.qth()); put(result, "gridsquare", qso.gridsquare());
        put(result, "myRig", qso.myRig()); put(result, "myAntenna", qso.myAntenna()); put(result, "txPwr", qso.txPwr());
        put(result, "rig", qso.rig()); put(result, "antenna", qso.antenna()); put(result, "rxPwr", qso.rxPwr());
        var details = qso.details();
        put(result, "rstSent", details == null ? null : details.rstSent());
        put(result, "rstRcvd", details == null ? null : details.rstRcvd());
        put(result, "name", details == null ? null : details.name());
        put(result, "qslmsg", details == null ? null : details.qslmsg());
        put(result, "operator", details == null ? null : details.operator());
        return Map.copyOf(result);
    }

    /** Reports only placeholders used by this text, without exposing unrelated QSO fields. */
    public static List<String> missingFields(String content, Map<String, String> values) {
        validate(content);
        var missing = new java.util.LinkedHashSet<String>();
        Matcher matcher = FIELD.matcher(content);
        while (matcher.find()) {
            String field = matcher.group(1);
            if (values.getOrDefault(field, "").isBlank()) { missing.add(field); }
        }
        return List.copyOf(missing);
    }

    private static void put(Map<String, String> values, String key, String value) { values.put(key, value == null ? "" : value); }
    private static EqslTemplateModels.Field field(String id, String label, String unit) {
        return new EqslTemplateModels.Field(id, label, unit);
    }
}
