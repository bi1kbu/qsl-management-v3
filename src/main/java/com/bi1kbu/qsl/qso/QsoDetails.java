package com.bi1kbu.qsl.qso;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/** Optional ADIF facts; international source representations are independent, never generated copies. */
public record QsoDetails(String operator,
                         String ownerCallsign,
                         LocalDate qsoDateOff,
                         String timeOff,
                         String submode,
                         BigDecimal freqRx,
                         String bandRx,
                         String rstSent,
                         String rstRcvd,
                         String name,
                         BigDecimal age,
                         String comment,
                         String notes,
                         String qslmsg,
                         String qslVia,
                         String propMode,
                         String satMode,
                         String satName,
                         String contestId,
                         BigInteger srx,
                         BigInteger stx,
                         String arrlSect,
                         String cnty,
                         String cont,
                         Integer cqz,
                         Integer dxcc,
                         String iota,
                         Integer ituz,
                         String pfx,
                         String state,
                         BigInteger tenTen,
                         String qthIntl,
                         String addressIntl,
                         String myCityIntl,
                         String myRigIntl,
                         String myAntennaIntl,
                         String rigIntl,
                         String nameIntl,
                         String commentIntl,
                         String notesIntl,
                         String qslmsgIntl,
                         BigDecimal myAntennaLength,
                         BigDecimal myFeedlineLength,
                         BigDecimal antennaLength,
                         BigDecimal feedlineLength) {
    public QsoDetails {
        freqRx = freqRx == null ? null : freqRx.stripTrailingZeros();
        age = age == null ? null : age.stripTrailingZeros();
        myAntennaLength = myAntennaLength == null ? null : myAntennaLength.stripTrailingZeros();
        myFeedlineLength = myFeedlineLength == null ? null : myFeedlineLength.stripTrailingZeros();
        antennaLength = antennaLength == null ? null : antennaLength.stripTrailingZeros();
        feedlineLength = feedlineLength == null ? null : feedlineLength.stripTrailingZeros();
    }

    QsoDetails withDerivedBand() {
        if (bandRx != null) { return this; }
        String band = AdifValues.uniqueBandForFrequency(freqRx);
        if (band == null) { return this; }
        return new QsoDetails(operator, ownerCallsign, qsoDateOff, timeOff, submode, freqRx, band,
            rstSent, rstRcvd, name, age, comment, notes, qslmsg, qslVia, propMode, satMode, satName,
            contestId, srx, stx, arrlSect, cnty, cont, cqz, dxcc, iota, ituz, pfx, state, tenTen,
            qthIntl, addressIntl, myCityIntl, myRigIntl, myAntennaIntl, rigIntl, nameIntl,
            commentIntl, notesIntl, qslmsgIntl, myAntennaLength, myFeedlineLength, antennaLength,
            feedlineLength);
    }

    public Map<String, String> values() {
        var result = new LinkedHashMap<String, String>();
        result.put("operator", operator);
        result.put("ownerCallsign", ownerCallsign);
        result.put("qsoDateOff", qsoDateOff == null ? null : qsoDateOff.toString());
        result.put("timeOff", timeOff);
        result.put("submode", submode);
        result.put("freqRx", freqRx == null ? null : freqRx.toPlainString());
        result.put("bandRx", bandRx);
        result.put("rstSent", rstSent);
        result.put("rstRcvd", rstRcvd);
        result.put("name", name);
        result.put("age", age == null ? null : age.toPlainString());
        result.put("comment", comment);
        result.put("notes", notes);
        result.put("qslmsg", qslmsg);
        result.put("qslVia", qslVia);
        result.put("propMode", propMode);
        result.put("satMode", satMode);
        result.put("satName", satName);
        result.put("contestId", contestId);
        result.put("srx", srx == null ? null : srx.toString());
        result.put("stx", stx == null ? null : stx.toString());
        result.put("arrlSect", arrlSect);
        result.put("cnty", cnty);
        result.put("cont", cont);
        result.put("cqz", cqz == null ? null : cqz.toString());
        result.put("dxcc", dxcc == null ? null : dxcc.toString());
        result.put("iota", iota);
        result.put("ituz", ituz == null ? null : ituz.toString());
        result.put("pfx", pfx);
        result.put("state", state);
        result.put("tenTen", tenTen == null ? null : tenTen.toString());
        result.put("qthIntl", qthIntl);
        result.put("addressIntl", addressIntl);
        result.put("myCityIntl", myCityIntl);
        result.put("myRigIntl", myRigIntl);
        result.put("myAntennaIntl", myAntennaIntl);
        result.put("rigIntl", rigIntl);
        result.put("nameIntl", nameIntl);
        result.put("commentIntl", commentIntl);
        result.put("notesIntl", notesIntl);
        result.put("qslmsgIntl", qslmsgIntl);
        result.put("myAntennaLength", myAntennaLength == null ? null : myAntennaLength.toPlainString());
        result.put("myFeedlineLength", myFeedlineLength == null ? null : myFeedlineLength.toPlainString());
        result.put("antennaLength", antennaLength == null ? null : antennaLength.toPlainString());
        result.put("feedlineLength", feedlineLength == null ? null : feedlineLength.toPlainString());
        return result;
    }

    /** Decimal and integer values cross the browser boundary as strings to preserve their precision. */
    public record Input(String operator,
                        String ownerCallsign,
                        String qsoDateOff,
                        String timeOff,
                        String submode,
                        String freqRx,
                        String bandRx,
                        String rstSent,
                        String rstRcvd,
                        String name,
                        String age,
                        String comment,
                        String notes,
                        String qslmsg,
                        String qslVia,
                        String propMode,
                        String satMode,
                        String satName,
                        String contestId,
                        String srx,
                        String stx,
                        String arrlSect,
                        String cnty,
                        String cont,
                        String cqz,
                        String dxcc,
                        String iota,
                        String ituz,
                        String pfx,
                        String state,
                        String tenTen,
                        String qthIntl,
                        String addressIntl,
                        String myCityIntl,
                        String myRigIntl,
                        String myAntennaIntl,
                        String rigIntl,
                        String nameIntl,
                        String commentIntl,
                        String notesIntl,
                        String qslmsgIntl,
                        String myAntennaLength,
                        String myFeedlineLength,
                        String antennaLength,
                        String feedlineLength) {
        public static Input from(QsoDetails value) {
            if (value == null) { return null; }
            return new Input(value.operator(),
                value.ownerCallsign(),
                value.qsoDateOff() == null ? null : value.qsoDateOff().toString(),
                value.timeOff(),
                value.submode(),
                value.freqRx() == null ? null : value.freqRx().toPlainString(),
                value.bandRx(),
                value.rstSent(),
                value.rstRcvd(),
                value.name(),
                value.age() == null ? null : value.age().toPlainString(),
                value.comment(),
                value.notes(),
                value.qslmsg(),
                value.qslVia(),
                value.propMode(),
                value.satMode(),
                value.satName(),
                value.contestId(),
                value.srx() == null ? null : value.srx().toString(),
                value.stx() == null ? null : value.stx().toString(),
                value.arrlSect(),
                value.cnty(),
                value.cont(),
                value.cqz() == null ? null : value.cqz().toString(),
                value.dxcc() == null ? null : value.dxcc().toString(),
                value.iota(),
                value.ituz() == null ? null : value.ituz().toString(),
                value.pfx(),
                value.state(),
                value.tenTen() == null ? null : value.tenTen().toString(),
                value.qthIntl(),
                value.addressIntl(),
                value.myCityIntl(),
                value.myRigIntl(),
                value.myAntennaIntl(),
                value.rigIntl(),
                value.nameIntl(),
                value.commentIntl(),
                value.notesIntl(),
                value.qslmsgIntl(),
                value.myAntennaLength() == null ? null : value.myAntennaLength().toPlainString(),
                value.myFeedlineLength() == null ? null : value.myFeedlineLength().toPlainString(),
                value.antennaLength() == null ? null : value.antennaLength().toPlainString(),
                value.feedlineLength() == null ? null : value.feedlineLength().toPlainString());
        }
    }
}
