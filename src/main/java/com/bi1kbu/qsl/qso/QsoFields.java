package com.bi1kbu.qsl.qso;

import java.math.BigDecimal;
import java.time.LocalDate;

public record QsoFields(LocalDate qsoDate, String timeOn, String stationCallsign, String call,
                        String mode, String band, BigDecimal freq, String myCity,
                        String myGridsquare, String qth, String address, String gridsquare,
                        String callSubject, String myRig, String myAntenna, String myFeedline,
                        BigDecimal txPwr, String rig, String antenna, String feedline, BigDecimal rxPwr,
                        QsoDetails details) {
    public QsoFields(LocalDate qsoDate, String timeOn, String stationCallsign, String call, String mode, String band, BigDecimal freq, String myCity, String myGridsquare, String qth, String address, String gridsquare, String callSubject, String myRig, String myAntenna, String myFeedline, BigDecimal txPwr, String rig, String antenna, String feedline, BigDecimal rxPwr) {
        this(qsoDate, timeOn, stationCallsign, call, mode, band, freq, myCity, myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna, feedline, rxPwr, null);
    }

    public QsoFields {
        // Frequency is an exact numeric value: JSON storage may remove insignificant zeros.
        // Normalize at the value boundary so request retries do not depend on decimal scale.
        freq = freq == null ? null : freq.stripTrailingZeros();
        txPwr = txPwr == null ? null : txPwr.stripTrailingZeros();
        rxPwr = rxPwr == null ? null : rxPwr.stripTrailingZeros();
    }

    QsoFields withStationCallsign(String station) {
        return new QsoFields(qsoDate, timeOn, station, call, mode, band, freq, myCity, myGridsquare,
            qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr, rig, antenna,
            feedline, rxPwr, details);
    }

    /** Applies only at new entry and import boundaries, after frequency validation. */
    public QsoFields withDerivedBands() {
        String transmit = band == null ? AdifValues.uniqueBandForFrequency(freq) : band;
        var receive = details == null ? null : details.withDerivedBand();
        if (java.util.Objects.equals(band, transmit) && receive == details) { return this; }
        return new QsoFields(qsoDate, timeOn, stationCallsign, call, mode, transmit, freq, myCity,
            myGridsquare, qth, address, gridsquare, callSubject, myRig, myAntenna, myFeedline, txPwr,
            rig, antenna, feedline, rxPwr, receive);
    }
}
