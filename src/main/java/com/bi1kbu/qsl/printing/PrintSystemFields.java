package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.api.InputText.invalid;
import static com.bi1kbu.qsl.printing.PrintDocument.array;
import static com.bi1kbu.qsl.printing.PrintDocument.text;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 与 qsl-print 3d72b4a 的 system_fields.py 对齐。通联序号只参与键校验，不在模板中展开。 */
final class PrintSystemFields {
    private static final Set<String> FIELDS = Set.of(
        "card.cardId", "card.type", "card.designName", "card.cardDesignId", "card.createdAt", "card.stage",
        "eyeball.call", "eyeball.stationCallsign", "eyeball.exchangeDate", "eyeball.exchangeTime",
        "eyeball.location", "eyeball.message", "eyeball.myCity", "eyeball.myCityIntl", "eyeball.activityName",
        "eyeball.occasion",
        "recipient.recipient", "recipient.postalCode", "recipient.phone", "recipient.addressLine1",
        "recipient.addressLine2", "recipient.country",
        "sender.recipient", "sender.postalCode", "sender.phone", "sender.addressLine1", "sender.addressLine2",
        "sender.country", "sender.callsign", "sender.recipientEn", "sender.postalCodeEn", "sender.phoneEn",
        "sender.addressLine1En", "sender.addressLine2En", "sender.countryEn",
        "parcel.parcelId", "parcel.route", "parcel.bureauName", "parcel.recipientCallsigns", "parcel.createdAt");
    private static final Pattern QSO_KEY = Pattern.compile("qsos\\[(?:0|[1-9][0-9]{0,5})\\]\\.([a-zA-Z]+)");
    private static final Set<String> QSO_FIELDS = Set.of(
        "call", "qsoDate", "timeOn", "stationLocation", "freq", "mode", "rstSent", "rstRcvd", "band", "submode",
        "qsoDateOff", "timeOff", "freqRx", "bandRx", "propMode", "satMode", "satName", "activityName", "qslmsg",
        "qslmsgIntl", "qslVia", "contestId", "srx", "stx", "stationCallsign", "operator", "ownerCallsign",
        "myGridsquare", "myCity", "myCityIntl", "myRig", "myRigIntl", "myAntenna", "myAntennaIntl", "txPwr",
        "myFeedline", "myAntennaLength", "myFeedlineLength", "name", "nameIntl", "qth", "qthIntl", "gridsquare",
        "rig", "rigIntl", "antenna", "feedline", "antennaLength", "feedlineLength", "rxPwr", "arrlSect", "cnty",
        "cont", "cqz", "dxcc", "iota", "ituz", "pfx", "state", "tenTen");
    private static final Set<String> SOURCES = Set.of("myGridsquare", "myCity", "myCityIntl");

    private PrintSystemFields() { }

    static void validate(JsonNode field, Set<String> systemKeys) {
        if (field.has("systemKey")) {
            String key = text(field, "systemKey");
            if (!FIELDS.contains(key)) {
                var qso = QSO_KEY.matcher(key);
                if (!qso.matches() || !QSO_FIELDS.contains(qso.group(1))) { throw invalid("模板系统字段不支持"); }
            }
            if (!systemKeys.add(key)) { throw invalid("模板系统字段重复，请复用同一字段"); }
            if (key.endsWith(".stationLocation") != field.has("qthPriority")) {
                throw invalid("系统字段中仅发射地址需要设置取值优先级");
            }
        }
        if (field.has("qthPriority")) {
            var priority = array(field, "qthPriority");
            if (priority.isEmpty()) { throw invalid("发射地址须指定至少一个来源"); }
            var seen = new HashSet<String>();
            for (var source : priority) {
                if (!source.isTextual() || !SOURCES.contains(source.textValue())) { throw invalid("发射地址来源不支持"); }
                if (!seen.add(source.textValue())) { throw invalid("发射地址来源重复"); }
            }
        }
    }
}
