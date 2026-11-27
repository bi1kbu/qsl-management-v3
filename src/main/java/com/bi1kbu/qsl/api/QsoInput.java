package com.bi1kbu.qsl.api;

import static com.bi1kbu.qsl.api.InputText.grid;
import static com.bi1kbu.qsl.api.InputText.invalid;
import static com.bi1kbu.qsl.api.InputText.optional;
import static com.bi1kbu.qsl.api.InputText.required;

import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.AdifValues;
import com.bi1kbu.qsl.qso.CallsignSubject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Validates filled facts and normal-entry completeness for QSO and card content. */
public final class QsoInput {
    private QsoInput() {
    }

    /** Reuses boundary validation for a candidate assembled from existing and imported facts. */
    public static Fields from(QsoFields value) {
        return new Fields() {
            @Override public String qsoDate() { return value.qsoDate() == null ? null : value.qsoDate().toString(); }
            @Override public String timeOn() { return value.timeOn(); }
            @Override public String stationCallsign() { return value.stationCallsign(); }
            @Override public String call() { return value.call(); }
            @Override public String mode() { return value.mode(); }
            @Override public String band() { return value.band(); }
            @Override public String freq() { return value.freq() == null ? null : value.freq().toPlainString(); }
            @Override public String myCity() { return value.myCity(); }
            @Override public String myGridsquare() { return value.myGridsquare(); }
            @Override public String qth() { return value.qth(); }
            @Override public String address() { return value.address(); }
            @Override public String gridsquare() { return value.gridsquare(); }
            @Override public String callSubject() { return value.callSubject(); }
            @Override public String myRig() { return value.myRig(); }
            @Override public String myAntenna() { return value.myAntenna(); }
            @Override public String myFeedline() { return value.myFeedline(); }
            @Override public String txPwr() { return value.txPwr() == null ? null : value.txPwr().toPlainString(); }
            @Override public String rig() { return value.rig(); }
            @Override public String antenna() { return value.antenna(); }
            @Override public String feedline() { return value.feedline(); }
            @Override public String rxPwr() { return value.rxPwr() == null ? null : value.rxPwr().toPlainString(); }
            @Override public QsoDetails.Input details() { return QsoDetails.Input.from(value.details()); }
        };
    }

    public static QsoFields validate(Fields input) {
        return validateEntry(input, true);
    }

    public static QsoFields validateContestEntry(Fields input) {
        return validateEntry(input, false);
    }

    private static QsoFields validateEntry(Fields input, boolean requireLocations) {
        String date = required(input.qsoDate(), "通联日期", 10);
        LocalDate qsoDate = date(date);
        String time = time(required(input.timeOn(), "开始时间", 8));
        String station = required(input.stationCallsign(), "我方实际呼号", 64);
        String call = required(input.call(), "对方呼号", 64);
        String mode = required(input.mode(), "模式", 32).toUpperCase(Locale.ROOT);
        if (!AdifValues.isMode(mode)) {
            throw invalid("模式须为 ADIF 3.1.8 正式 MODE 值");
        }
        QsoFields fields = validateFilledFields(input, qsoDate, time, station, call, mode);
        var missing = missingRequiredFields(fields, requireLocations);
        if (!missing.isEmpty()) {
            throw invalid("以下资料不能为空：" + String.join("；", missing));
        }
        return fields;
    }

    /** Validates filled fields while preserving unknown facts and historical import-only modes. */
    public static QsoFields validateHistorical(Fields input) {
        LocalDate qsoDate = optionalDate(input.qsoDate());
        String time = optionalTime(input.timeOn());
        String station = optional(input.stationCallsign(), "我方实际呼号", 64);
        String call = optional(input.call(), "对方呼号", 64);
        String mode = optional(input.mode(), "模式", 32);
        if (mode != null) {
            mode = mode.toUpperCase(Locale.ROOT);
            if (!AdifValues.isMode(mode) && !AdifValues.isImportOnlyMode(mode)) {
                throw invalid("模式须为 ADIF 3.1.8 正式 MODE 值或历史导入专用值");
            }
        }
        return validateFilledFields(input, qsoDate, time, station, call, mode);
    }

    /** Manual edits may retain an existing import-only mode, but cannot introduce another one. */
    public static QsoFields validateEdit(Fields input, QsoFields previous) {
        var fields = validateHistorical(input);
        if (fields.mode() != null && !AdifValues.isMode(fields.mode())
            && !fields.mode().equals(previous.mode())) {
            throw invalid("新填或更改模式须使用 ADIF 3.1.8 正式 MODE 值；历史导入专用值只能保留当前已有值");
        }
        return fields;
    }

    private static QsoFields validateFilledFields(Fields input, LocalDate qsoDate, String time,
                                                   String station, String call, String mode) {
        String band = optional(input.band(), "波段", 32);
        if (band != null) {
            band = band.toLowerCase(Locale.ROOT);
            if (!AdifValues.isBand(band)) {
                throw invalid("波段须为 ADIF 3.1.8 BAND 值，例如 20m、2m、70cm");
            }
        }
        String freq = optional(input.freq(), "频率", 32);
        if (freq != null && (!freq.matches("[0-9]+(\\.[0-9]+)?")
            || new BigDecimal(freq).signum() <= 0)) {
            throw invalid("频率须为大于 0 的 MHz 十进制数");
        }
        var details = QsoDetailsInput.validate(input.details(), qsoDate, time, mode);
        String myCity = optional(input.myCity(), "我方地点", 500);
        String myGridsquare = grid(input.myGridsquare(), "我方网格");
        String qth = optional(input.qth(), "对方通联地点", 500);
        String address = optional(input.address(), "对方通信地址", 2000);
        String gridsquare = grid(input.gridsquare(), "对方网格");
        String callSubject = optional(input.callSubject(), "对方档案主体", 64);
        if (callSubject != null && call == null) {
            throw invalid("填写对方档案主体前必须提供实际完整呼号");
        }
        return new QsoFields(qsoDate, time, station, call, mode, band,
            freq == null ? null : new BigDecimal(freq),
            myCity, myGridsquare, qth, address, gridsquare,
            callSubject == null ? null : CallsignSubject.resolve(call, callSubject),
            optional(input.myRig(), "我方设备", 500), optional(input.myAntenna(), "我方天线", 500),
            optional(input.myFeedline(), "我方馈线", 500), power(input.txPwr(), "我方发射功率"),
            optional(input.rig(), "对方设备", 500), optional(input.antenna(), "对方天线", 500),
            optional(input.feedline(), "对方馈线", 500), power(input.rxPwr(), "对方发射功率"),
            details);
    }

    public static List<String> missingRequiredFields(QsoFields fields) {
        return missingRequiredFields(fields, true);
    }

    private static List<String> missingRequiredFields(QsoFields fields, boolean requireLocations) {
        var missing = new ArrayList<String>();
        if (fields.qsoDate() == null) { missing.add("通联日期"); }
        if (fields.timeOn() == null) { missing.add("开始时间"); }
        if (fields.stationCallsign() == null) { missing.add("我方实际呼号"); }
        if (fields.call() == null) { missing.add("对方呼号"); }
        if (fields.mode() == null) { missing.add("模式"); }
        if (fields.band() == null && fields.freq() == null) {
            missing.add("波段和频率（至少一项）");
        }
        if (requireLocations && fields.myCity() == null && fields.myGridsquare() == null
            && (fields.details() == null || fields.details().myCityIntl() == null)) {
            missing.add("我方地点和网格（至少一项）");
        }
        if (requireLocations && fields.qth() == null && fields.address() == null && fields.gridsquare() == null
            && (fields.details() == null
                || fields.details().qthIntl() == null && fields.details().addressIntl() == null)) {
            missing.add("对方通联地点、通信地址和网格（至少一项）");
        }
        return List.copyOf(missing);
    }

    public static void requireIncompleteConfirmation(QsoFields fields, Boolean confirmed) {
        var missing = missingRequiredFields(fields);
        if (!missing.isEmpty() && !Boolean.TRUE.equals(confirmed)) {
            throw invalid("以下资料缺项，保存前须再次确认：" + String.join("；", missing));
        }
    }

    public static void requireRegularLocations(QsoFields fields) {
        if (fields.qth() == null && fields.gridsquare() == null
            && (fields.details() == null || fields.details().qthIntl() == null)) {
            throw invalid("对方位置须填写通联地点或网格中的至少一项");
        }
    }

    private static LocalDate date(String value) {
        try {
            if (!value.matches("\\d{4}-\\d{2}-\\d{2}")) {
                throw new DateTimeParseException("Invalid date format", value, 0);
            }
            LocalDate result = LocalDate.parse(value);
            if (result.getYear() < 1930) {
                throw new DateTimeParseException("ADIF date precedes 1930", value, 0);
            }
            return result;
        } catch (DateTimeParseException error) {
            throw invalid("通联日期或 UTC 开始时间无效");
        }
    }

    private static LocalDate optionalDate(String raw) {
        String value = optional(raw, "通联日期", 10);
        return value == null ? null : date(value);
    }

    private static String time(String value) {
        try {
            if (!value.matches("\\d{2}:\\d{2}(:\\d{2})?")) {
                throw new DateTimeParseException("Invalid time format", value, 0);
            }
            LocalTime.parse(value);
            return value;
        } catch (DateTimeParseException error) {
            throw invalid("通联日期或 UTC 开始时间无效");
        }
    }

    private static String optionalTime(String raw) {
        String value = optional(raw, "开始时间", 8);
        return value == null ? null : time(value);
    }

    public static void requireFrequencyConfirmation(QsoFields fields, Boolean confirmed) {
        boolean transmit = frequencyConflict(fields.freq(), fields.band());
        boolean receive = fields.details() != null
            && frequencyConflict(fields.details().freqRx(), fields.details().bandRx());
        if (!Boolean.TRUE.equals(confirmed) && (transmit || receive)) {
            throw invalid("频率与波段不一致，请核对并明确确认保留两项原值后再保存");
        }
    }

    public static boolean frequencyConflict(BigDecimal frequency, String band) {
        return frequency != null && band != null && !AdifValues.frequencyWithinBand(frequency, band);
    }

    private static BigDecimal power(String value, String label) {
        String text = optional(value, label, 32);
        if (text == null) {
            return null;
        }
        if (!text.matches("[0-9]+(\\.[0-9]+)?")) {
            throw invalid(label + "须为非负 W 十进制数");
        }
        return new BigDecimal(text);
    }

    public interface Fields {
        default QsoDetails.Input details() { return null; }
        default Boolean confirmFrequencyConflict() { return false; }
        String qsoDate();
        String timeOn();
        String stationCallsign();
        String call();
        String mode();
        String band();
        String freq();
        String myCity();
        String myGridsquare();
        String qth();
        String address();
        String gridsquare();
        String callSubject();
        String myRig();
        String myAntenna();
        String myFeedline();
        String txPwr();
        String rig();
        String antenna();
        String feedline();
        String rxPwr();
    }
}
