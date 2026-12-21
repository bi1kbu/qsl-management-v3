package com.bi1kbu.qsl.qso;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Field-level merge of validated facts; matching and final combination validation belong to the use case. */
public final class QsoFieldMerge {
    private QsoFieldMerge() {}

    public enum Choice { EXISTING, INCOMING }
    public enum DiffKind { FILL, CONFLICT }
    public record Diff(String field, String before, String incoming, DiffKind kind) {}
    public record Preview(QsoFields fields, List<Diff> differences) {}

    public static Preview preview(QsoFields current, QsoFields incoming) {
        Merge merge = new Merge(Map.of());
        QsoFields fields = merge(current, incoming, merge);
        return new Preview(fields, List.copyOf(merge.differences));
    }

    public static QsoFields fillEmpty(QsoFields current, QsoFields patch) {
        return preview(current, patch).fields();
    }

    public static QsoFields resolve(QsoFields current, QsoFields incoming, Map<String, Choice> choices) {
        Objects.requireNonNull(choices, "choices");
        if (choices.values().stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("Choices cannot be null");
        Merge merge = new Merge(choices);
        QsoFields fields = merge(current, incoming, merge);
        Set<String> conflicts = new LinkedHashSet<>();
        for (Diff diff : merge.differences) if (diff.kind() == DiffKind.CONFLICT) conflicts.add(diff.field());
        if (!conflicts.equals(choices.keySet())) {
            Set<String> missing = new LinkedHashSet<>(conflicts); missing.removeAll(choices.keySet());
            Set<String> extra = new LinkedHashSet<>(choices.keySet()); extra.removeAll(conflicts);
            throw new IllegalArgumentException("Conflict choices mismatch; missing=" + missing + ", extra=" + extra);
        }
        return fields;
    }

    private static QsoFields merge(QsoFields current, QsoFields incoming, Merge merge) {
        // Watts and level are mutually exclusive representations of the same fact.
        var tx = merge.power("txPwr", current, incoming, QsoFields::txPowerText);
        var rx = merge.power("rxPwr", current, incoming, QsoFields::rxPowerText);
        return new QsoFields(
            merge.value("qsoDate", current.qsoDate(), incoming.qsoDate()),
            merge.value("timeOn", current.timeOn(), incoming.timeOn()),
            merge.value("stationCallsign", current.stationCallsign(), incoming.stationCallsign()),
            merge.value("call", current.call(), incoming.call()),
            merge.value("mode", current.mode(), incoming.mode()),
            merge.value("band", current.band(), incoming.band()),
            merge.value("freq", current.freq(), incoming.freq()),
            merge.value("myCity", current.myCity(), incoming.myCity()),
            merge.value("myGridsquare", current.myGridsquare(), incoming.myGridsquare()),
            merge.value("qth", current.qth(), incoming.qth()),
            merge.value("address", current.address(), incoming.address()),
            merge.value("gridsquare", current.gridsquare(), incoming.gridsquare()),
            merge.value("callSubject", current.callSubject(), incoming.callSubject()),
            merge.value("myRig", current.myRig(), incoming.myRig()),
            merge.value("myAntenna", current.myAntenna(), incoming.myAntenna()),
            merge.value("myFeedline", current.myFeedline(), incoming.myFeedline()),
            tx.txPwr(),
            merge.value("rig", current.rig(), incoming.rig()),
            merge.value("antenna", current.antenna(), incoming.antenna()),
            merge.value("feedline", current.feedline(), incoming.feedline()),
            rx.rxPwr(),
            merge.details(current.details(), incoming.details()), tx.txLevel(), rx.rxLevel()
        );
    }

    private static final class Merge {
        private final Map<String, Choice> choices;
        private final List<Diff> differences = new ArrayList<>();
        private Merge(Map<String, Choice> choices) { this.choices = choices; }

        private QsoFields power(String field, QsoFields before, QsoFields after,
                                java.util.function.Function<QsoFields, String> text) {
            String existing = text.apply(before);
            return Objects.equals(existing, value(field, existing, text.apply(after))) ? before : after;
        }

        private <T> T value(String field, T before, T incoming) {
            if (before == null && incoming != null) {
                differences.add(new Diff(field, null, text(incoming), DiffKind.FILL));
                return incoming;
            }
            if (before != null && incoming != null && !Objects.equals(before, incoming)) {
                differences.add(new Diff(field, text(before), text(incoming), DiffKind.CONFLICT));
                return choices.get(field) == Choice.INCOMING ? incoming : before;
            }
            return before == null ? incoming : before;
        }

        private QsoDetails details(QsoDetails before, QsoDetails incoming) {
            if (before == null && incoming == null) return null;
            return new QsoDetails(
                value("operator", before == null ? null : before.operator(), incoming == null ? null : incoming.operator()),
                value("ownerCallsign", before == null ? null : before.ownerCallsign(), incoming == null ? null : incoming.ownerCallsign()),
                value("qsoDateOff", before == null ? null : before.qsoDateOff(), incoming == null ? null : incoming.qsoDateOff()),
                value("timeOff", before == null ? null : before.timeOff(), incoming == null ? null : incoming.timeOff()),
                value("submode", before == null ? null : before.submode(), incoming == null ? null : incoming.submode()),
                value("freqRx", before == null ? null : before.freqRx(), incoming == null ? null : incoming.freqRx()),
                value("bandRx", before == null ? null : before.bandRx(), incoming == null ? null : incoming.bandRx()),
                value("rstSent", before == null ? null : before.rstSent(), incoming == null ? null : incoming.rstSent()),
                value("rstRcvd", before == null ? null : before.rstRcvd(), incoming == null ? null : incoming.rstRcvd()),
                value("name", before == null ? null : before.name(), incoming == null ? null : incoming.name()),
                value("age", before == null ? null : before.age(), incoming == null ? null : incoming.age()),
                value("comment", before == null ? null : before.comment(), incoming == null ? null : incoming.comment()),
                value("notes", before == null ? null : before.notes(), incoming == null ? null : incoming.notes()),
                value("qslmsg", before == null ? null : before.qslmsg(), incoming == null ? null : incoming.qslmsg()),
                value("qslVia", before == null ? null : before.qslVia(), incoming == null ? null : incoming.qslVia()),
                value("propMode", before == null ? null : before.propMode(), incoming == null ? null : incoming.propMode()),
                value("satMode", before == null ? null : before.satMode(), incoming == null ? null : incoming.satMode()),
                value("satName", before == null ? null : before.satName(), incoming == null ? null : incoming.satName()),
                value("contestId", before == null ? null : before.contestId(), incoming == null ? null : incoming.contestId()),
                value("srx", before == null ? null : before.srx(), incoming == null ? null : incoming.srx()),
                value("stx", before == null ? null : before.stx(), incoming == null ? null : incoming.stx()),
                value("arrlSect", before == null ? null : before.arrlSect(), incoming == null ? null : incoming.arrlSect()),
                value("cnty", before == null ? null : before.cnty(), incoming == null ? null : incoming.cnty()),
                value("cont", before == null ? null : before.cont(), incoming == null ? null : incoming.cont()),
                value("cqz", before == null ? null : before.cqz(), incoming == null ? null : incoming.cqz()),
                value("dxcc", before == null ? null : before.dxcc(), incoming == null ? null : incoming.dxcc()),
                value("iota", before == null ? null : before.iota(), incoming == null ? null : incoming.iota()),
                value("ituz", before == null ? null : before.ituz(), incoming == null ? null : incoming.ituz()),
                value("pfx", before == null ? null : before.pfx(), incoming == null ? null : incoming.pfx()),
                value("state", before == null ? null : before.state(), incoming == null ? null : incoming.state()),
                value("tenTen", before == null ? null : before.tenTen(), incoming == null ? null : incoming.tenTen()),
                value("qthIntl", before == null ? null : before.qthIntl(), incoming == null ? null : incoming.qthIntl()),
                value("addressIntl", before == null ? null : before.addressIntl(), incoming == null ? null : incoming.addressIntl()),
                value("myCityIntl", before == null ? null : before.myCityIntl(), incoming == null ? null : incoming.myCityIntl()),
                value("myRigIntl", before == null ? null : before.myRigIntl(), incoming == null ? null : incoming.myRigIntl()),
                value("myAntennaIntl", before == null ? null : before.myAntennaIntl(), incoming == null ? null : incoming.myAntennaIntl()),
                value("rigIntl", before == null ? null : before.rigIntl(), incoming == null ? null : incoming.rigIntl()),
                value("nameIntl", before == null ? null : before.nameIntl(), incoming == null ? null : incoming.nameIntl()),
                value("commentIntl", before == null ? null : before.commentIntl(), incoming == null ? null : incoming.commentIntl()),
                value("notesIntl", before == null ? null : before.notesIntl(), incoming == null ? null : incoming.notesIntl()),
                value("qslmsgIntl", before == null ? null : before.qslmsgIntl(), incoming == null ? null : incoming.qslmsgIntl()),
                value("myAntennaLength", before == null ? null : before.myAntennaLength(), incoming == null ? null : incoming.myAntennaLength()),
                value("myFeedlineLength", before == null ? null : before.myFeedlineLength(), incoming == null ? null : incoming.myFeedlineLength()),
                value("antennaLength", before == null ? null : before.antennaLength(), incoming == null ? null : incoming.antennaLength()),
                value("feedlineLength", before == null ? null : before.feedlineLength(), incoming == null ? null : incoming.feedlineLength())
            );
        }

        private static String text(Object value) {
            return value == null ? null : value instanceof BigDecimal decimal ? decimal.toPlainString() : value.toString();
        }
    }
}
