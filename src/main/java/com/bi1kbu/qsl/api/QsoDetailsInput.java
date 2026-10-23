package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.qso.QsoDetails;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** Manual-entry boundary for optional facts; file import has its own incomplete-history contract. */
public final class QsoDetailsInput {
    private QsoDetailsInput() { }

    public static QsoDetails validate(QsoDetails.Input i, LocalDate startDate, String startTime, String mode) {
        if (i == null) { return null; }
        var value = new QsoDetails(
            text(i.operator(), "操作员呼号", 64),
            text(i.ownerCallsign(), "台站所有者呼号", 64),
            date(i.qsoDateOff()),
            time(i.timeOff(), "结束时间"),
            upper(i.submode(), "子模式", 32),
            decimal(i.freqRx(), "接收频率", false),
            band(i.bandRx()),
            text(i.rstSent(), "发出信号报告", 64),
            text(i.rstRcvd(), "收到信号报告", 64),
            InputText.optional(i.name(), "对方姓名", 500),
            decimal(i.age(), "对方年龄", true),
            InputText.optional(i.comment(), "通联说明", 2000),
            InputText.optional(i.notes(), "我方笔记", 10000),
            InputText.optional(i.qslmsg(), "制卡附言", 4000),
            InputText.optional(i.qslVia(), "QSL 路由", 500),
            upper(i.propMode(), "传播模式", 32),
            text(i.satMode(), "卫星模式", 64),
            InputText.optional(i.satName(), "卫星名称", 128),
            text(i.contestId(), "竞赛标识", 128),
            integer(i.srx(), "接收序号", false),
            integer(i.stx(), "发送序号", false),
            upper(i.arrlSect(), "ARRL 分区", 16),
            text(i.cnty(), "次级行政区", 128),
            upper(i.cont(), "洲", 2),
            ranged(i.cqz(), "CQ 分区", 1, 40),
            ranged(i.dxcc(), "DXCC 代码", 0, 9999),
            upper(i.iota(), "IOTA 标识", 6),
            ranged(i.ituz(), "ITU 分区", 1, 90),
            text(i.pfx(), "呼号前缀", 64),
            text(i.state(), "一级行政区", 64),
            integer(i.tenTen(), "Ten-Ten 编号", true),
            InputText.optional(i.qthIntl(), "qth 国际来源", 2000),
            InputText.optional(i.addressIntl(), "address 国际来源", 4000),
            InputText.optional(i.myCityIntl(), "myCity 国际来源", 2000),
            InputText.optional(i.myRigIntl(), "myRig 国际来源", 2000),
            InputText.optional(i.myAntennaIntl(), "myAntenna 国际来源", 2000),
            InputText.optional(i.rigIntl(), "rig 国际来源", 2000),
            InputText.optional(i.nameIntl(), "name 国际来源", 2000),
            InputText.optional(i.commentIntl(), "comment 国际来源", 2000),
            InputText.optional(i.notesIntl(), "notes 国际来源", 10000),
            InputText.optional(i.qslmsgIntl(), "qslmsg 国际来源", 4000),
            decimal(i.myAntennaLength(), "我方天线长度（米）", false),
            decimal(i.myFeedlineLength(), "我方馈线长度（米）", false),
            decimal(i.antennaLength(), "对方天线长度（米）", false),
            decimal(i.feedlineLength(), "对方馈线长度（米）", false));
        if (value.submode() != null) {
            boolean validSubmode = mode != null && AdifValues.isMode(mode)
                ? AdifValues.isSubmode(mode, value.submode())
                : AdifValues.isSubmode(value.submode());
            if (!validSubmode) {
                throw InputText.invalid("子模式与当前 MODE 不匹配，或不是 ADIF 3.1.8 正式子模式");
            }
        }
        if (value.propMode() != null && !AdifValues.isPropMode(value.propMode())) {
            throw InputText.invalid("传播模式须为 ADIF 3.1.8 正式值");
        }
        if (value.arrlSect() != null && !AdifValues.isArrlSect(value.arrlSect())) {
            throw InputText.invalid("ARRL 分区须为 ADIF 3.1.8 正式值");
        }
        if (value.cont() != null && !AdifValues.isCont(value.cont())) {
            throw InputText.invalid("洲须为 NA、SA、EU、AF、OC、AS 或 AN");
        }
        if (value.dxcc() != null && !AdifValues.isDxcc(value.dxcc())) {
            throw InputText.invalid("DXCC 代码不在 ADIF 3.1.8 表中");
        }
        if (value.age() != null && value.age().compareTo(new BigDecimal("120")) > 0) {
            throw InputText.invalid("对方年龄须在 0～120 岁之间");
        }
        if (value.iota() != null && !value.iota().matches("(AF|AN|AS|EU|NA|OC|SA)-[0-9]{3}")) {
            throw InputText.invalid("IOTA 标识须为洲代码和三位编号，例如 AS-123");
        }
        if (value.qsoDateOff() != null && startDate != null) {
            if (value.qsoDateOff().isBefore(startDate)) {
                throw InputText.invalid("结束日期不能早于开始日期");
            }
            if (value.qsoDateOff().equals(startDate) && value.timeOff() != null && startTime != null) {
                // Minute precision denotes an interval: do not invent seconds when comparing.
                var endLatest = LocalTime.parse(value.timeOff());
                if (value.timeOff().length() == 5) { endLatest = endLatest.plusSeconds(59); }
                if (endLatest.isBefore(LocalTime.parse(startTime))) {
                    throw InputText.invalid("结束时刻不能早于开始时刻；跨日请核对结束日期");
                }
            }
        }
        return value.values().values().stream().allMatch(java.util.Objects::isNull) ? null : value;
    }

    static String band(String raw) {
        String value = InputText.optional(raw, "接收波段", 32);
        if (value == null) { return null; }
        if (!AdifValues.isBand(value)) { throw InputText.invalid("接收波段须为 ADIF 3.1.8 BAND 值"); }
        return value.toLowerCase(Locale.ROOT);
    }

    public static BigDecimal decimal(String raw, String label, boolean zeroAllowed) {
        String value = InputText.optional(raw, label, 32);
        if (value == null) { return null; }
        if (!value.matches("[0-9]+(\\.[0-9]+)?")) {
            throw InputText.invalid(label + "须为十进制数，不使用科学计数法");
        }
        var result = new BigDecimal(value);
        if (!zeroAllowed && result.signum() <= 0) { throw InputText.invalid(label + "须大于 0"); }
        return result.stripTrailingZeros();
    }

    private static BigInteger integer(String raw, String label, boolean positive) {
        String value = InputText.optional(raw, label, 32);
        if (value == null) { return null; }
        if (!value.matches("[0-9]+")) { throw InputText.invalid(label + "须为整数"); }
        var result = new BigInteger(value);
        if (positive && result.signum() == 0) { throw InputText.invalid(label + "须大于 0"); }
        return result;
    }

    private static Integer ranged(String raw, String label, int min, int max) {
        var value = integer(raw, label, false);
        if (value == null) { return null; }
        if (value.compareTo(BigInteger.valueOf(min)) < 0 || value.compareTo(BigInteger.valueOf(max)) > 0) {
            throw InputText.invalid(label + "须为 " + min + "～" + max + " 的整数");
        }
        return value.intValueExact();
    }

    private static LocalDate date(String raw) {
        String value = InputText.optional(raw, "结束日期", 10);
        if (value == null) { return null; }
        try {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) { throw InputText.invalid("结束日期格式无效"); }
            var result = LocalDate.parse(value);
            if (result.getYear() < 1930) { throw InputText.invalid("结束日期不能早于 1930 年"); }
            return result;
        } catch (DateTimeParseException error) { throw InputText.invalid("结束日期无效"); }
    }

    private static String time(String raw, String label) {
        String value = InputText.optional(raw, label, 8);
        if (value == null) { return null; }
        try {
            if (!value.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) { throw InputText.invalid(label + "格式无效"); }
            LocalTime.parse(value);
            return value;
        } catch (DateTimeParseException error) { throw InputText.invalid(label + "无效"); }
    }

    private static String upper(String raw, String label, int length) {
        String value = text(raw, label, length);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String text(String raw, String label, int length) {
        String value = InputText.optional(raw, label, length);
        if (value != null && !value.matches("[\\x20-\\x7E]+")) {
            throw InputText.invalid(label + "须使用 ADIF 标准 ASCII 文本");
        }
        return value;
    }
}
