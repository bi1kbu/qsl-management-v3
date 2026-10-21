package com.bi1kbu.qsl.api;

import static com.bi1kbu.qsl.api.InputText.grid;
import static com.bi1kbu.qsl.api.InputText.invalid;
import static com.bi1kbu.qsl.api.InputText.optional;
import static com.bi1kbu.qsl.api.InputText.required;

import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.CallsignSubject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;

/** Manual creation and editing share the same fields and minimum completeness rules. */
public final class QsoInput {
    // ADIF 3.1.8, III.B.4 and III.B.10. Import-only values belong to the later import adapter.
    private static final Set<String> MODES = Set.of("AM", "ARDOP", "ATV", "CHIP", "CLO",
        "CONTESTI", "CW", "DIGITALVOICE", "DOMINO", "DYNAMIC", "FAX", "FM", "FSK441", "FSK",
        "FT8", "HELL", "ISCAT", "JT4", "JT6M", "JT9", "JT44", "JT65", "MFSK", "MSK144",
        "MTONE", "MT63", "OFDM", "OLIVIA", "OPERA", "PAC", "PAX", "PKT", "PSK", "PSK2K",
        "Q15", "QRA64", "ROS", "RTTY", "RTTYM", "SSB", "SSTV", "T10", "THOR", "THRB", "TOR",
        "V4", "VOI", "WINMOR", "WSPR");
    private static final Set<String> BANDS = Set.of("2190m", "630m", "560m", "160m", "80m",
        "60m", "40m", "30m", "20m", "17m", "15m", "12m", "10m", "8m", "6m", "5m", "4m",
        "2m", "1.25m", "70cm", "33cm", "23cm", "13cm", "9cm", "6cm", "3cm", "1.25cm",
        "6mm", "4mm", "2.5mm", "2mm", "1mm", "submm");

    private QsoInput() {
    }

    public static QsoFields validate(Fields input) {
        String date = required(input.qsoDate(), "通联日期", 10);
        String time = required(input.timeOn(), "开始时间", 8);
        LocalDate qsoDate;
        try {
            if (!date.matches("\\d{4}-\\d{2}-\\d{2}")) {
                throw new DateTimeParseException("Invalid date format", date, 0);
            }
            qsoDate = LocalDate.parse(date);
            if (qsoDate.getYear() < 1930) {
                throw new DateTimeParseException("ADIF date precedes 1930", date, 0);
            }
            if (!time.matches("\\d{2}:\\d{2}(:\\d{2})?")) {
                throw new DateTimeParseException("Invalid time format", time, 0);
            }
            LocalTime.parse(time);
        } catch (DateTimeParseException error) {
            throw invalid("通联日期或 UTC 开始时间无效");
        }
        String station = required(input.stationCallsign(), "我方实际呼号", 64);
        String call = required(input.call(), "对方呼号", 64);
        String mode = required(input.mode(), "模式", 32).toUpperCase(Locale.ROOT);
        if (!MODES.contains(mode)) {
            throw invalid("模式须为 ADIF 3.1.8 正式 MODE 值；子模式需在后续完整录入中填写");
        }
        String band = optional(input.band(), "波段", 32);
        if (band != null) {
            band = band.toLowerCase(Locale.ROOT);
            if (!BANDS.contains(band)) {
                throw invalid("波段须为 ADIF 3.1.8 BAND 值，例如 20m、2m、70cm");
            }
        }
        String freq = optional(input.freq(), "频率", 32);
        if (band == null && freq == null) {
            throw invalid("波段和频率至少填写一项");
        }
        if (freq != null && (!freq.matches("[0-9]+(\\.[0-9]+)?")
            || new BigDecimal(freq).signum() <= 0)) {
            throw invalid("频率须为大于 0 的 MHz 十进制数");
        }
        String myCity = optional(input.myCity(), "我方地点", 500);
        String myGridsquare = grid(input.myGridsquare(), "我方网格");
        String qth = optional(input.qth(), "对方通联地点", 500);
        String address = optional(input.address(), "对方通信地址", 2000);
        String gridsquare = grid(input.gridsquare(), "对方网格");
        if (myCity == null && myGridsquare == null) {
            throw invalid("我方地点和网格至少填写一项");
        }
        if (qth == null && address == null && gridsquare == null) {
            throw invalid("对方通联地点、通信地址和网格至少填写一项");
        }
        return new QsoFields(qsoDate, time, station, call, mode, band,
            freq == null ? null : new BigDecimal(freq),
            myCity, myGridsquare, qth, address, gridsquare,
            optional(input.callSubject(), "对方档案主体", 64) == null
                ? null : CallsignSubject.resolve(call, input.callSubject()),
            optional(input.myRig(), "我方设备", 500), optional(input.myAntenna(), "我方天线", 500),
            optional(input.myFeedline(), "我方馈线", 500), power(input.txPwr(), "我方发射功率"),
            optional(input.rig(), "对方设备", 500), optional(input.antenna(), "对方天线", 500),
            optional(input.feedline(), "对方馈线", 500), power(input.rxPwr(), "对方发射功率"));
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
