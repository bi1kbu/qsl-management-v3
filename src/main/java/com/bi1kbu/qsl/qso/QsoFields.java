package com.bi1kbu.qsl.qso;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.LocalDate;

public record QsoFields(LocalDate qsoDate, String timeOn, String stationCallsign, String call,
                        String mode, String band, BigDecimal freq, String myCity,
                        String myGridsquare, String qth, String address, String gridsquare,
                        String callSubject, String myRig, String myAntenna, String myFeedline,
                        BigDecimal txPwr, String rig, String antenna, String feedline, BigDecimal rxPwr,
                        QsoDetails details,
                        @JsonInclude(JsonInclude.Include.NON_NULL) PowerLevel txLevel,
                        @JsonInclude(JsonInclude.Include.NON_NULL) PowerLevel rxLevel) {
    public enum PowerLevel { H, M, L }

    // Preserve the numeric wire representation and keep device-relative levels out of watt fields.
    public QsoFields(LocalDate qsoDate, String timeOn, String stationCallsign, String call,
                     String mode, String band, BigDecimal freq, String myCity, String myGridsquare,
                     String qth, String address, String gridsquare, String callSubject, String myRig,
                     String myAntenna, String myFeedline, BigDecimal txPwr, String rig, String antenna,
                     String feedline, BigDecimal rxPwr, QsoDetails details) {
        this(qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare,
            qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna,
            feedline, rxPwr, details, null, null);
    }

    public QsoFields(LocalDate qsoDate, String timeOn, String stationCallsign, String call, String mode, String band, BigDecimal freq, String myCity, String myGridsquare, String qth, String address, String gridsquare, String callSubject, String myRig, String myAntenna, String myFeedline, BigDecimal txPwr, String rig, String antenna, String feedline, BigDecimal rxPwr) {
        this(qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr, null);
    }

    public String txPowerText() { return powerText(txPwr, txLevel); }
    public String rxPowerText() { return powerText(rxPwr, rxLevel); }
    private static String powerText(BigDecimal watts, PowerLevel level) {
        if (level != null) return level.name();
        return watts == null ? null : watts.toPlainString();
    }

    public QsoFields {
        if ((txLevel != null && txPwr != null) || (rxLevel != null && rxPwr != null)) {
            throw new IllegalArgumentException("同一方的发射功率不能同时填写瓦数和档位");
        }
        // Frequency is an exact numeric value: JSON storage may remove insignificant zeros.
        // Normalize at the value boundary so request retries do not depend on decimal scale.
        freq = freq == null ? null : freq.stripTrailingZeros();
        txPwr = txPwr == null ? null : txPwr.stripTrailingZeros();
        rxPwr = rxPwr == null ? null : rxPwr.stripTrailingZeros();
    }

    QsoFields withPowerLevels(PowerLevel tx, PowerLevel rx) {
        if (tx == null && rx == null) return this;
        return new QsoFields(qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity,
            myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline,
            tx == null ? txPwr : null, rig, antenna, feedline, rx == null ? rxPwr : null, details,
            tx == null ? txLevel : tx, rx == null ? rxLevel : rx);
    }

    QsoFields withStationCallsign(String station) {
        return new QsoFields(qsoDate, timeOn, station, call, mode, band, freq, myCity, myGridsquare,
            qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna,
            feedline, rxPwr, details, txLevel, rxLevel);
    }

    /** Applies only at new entry and import boundaries, after frequency validation. */
    public QsoFields withDerivedBands() {
        String transmit = band == null ? AdifValues.uniqueBandForFrequency(freq) : band;
        var receive = details == null ? null : details.withDerivedBand();
        if (java.util.Objects.equals(band, transmit) && receive == details) { return this; }
        return new QsoFields(qsoDate, timeOn, stationCallsign, call, mode, transmit, freq, myCity,
            myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr,
            rig, antenna, feedline, rxPwr, receive, txLevel, rxLevel);
    }
}
