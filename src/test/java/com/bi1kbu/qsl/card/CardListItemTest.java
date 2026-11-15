package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CardListItemTest {
    @Test
    void qslShowsDistinctFullCallsAndActivitiesInSnapshotOrder() {
        var card = card(
            qso("1", "BI1Z/P", "bg1z/p", "z", null),
            qso("2", "BI1A", "BG1A", "a", "外场"),
            qso("3", "BI1Z/p", "BG1Z/P", "z", "外场"),
            qso("4", "BI1Z", "BG1Z", "older", null));

        var item = CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED);

        assertThat(item.qsoCount()).isEqualTo(4);
        assertThat(item.identity().calls()).containsExactly("bg1z/p", "BG1A", "BG1Z");
        assertThat(item.identity().stationCallsigns()).containsExactly("BI1Z/P", "BI1A", "BI1Z");
        assertThat(item.identity().activities()).containsExactly(
            new CardModels.CardActivity("z", "外场"), new CardModels.CardActivity("a", "外场"),
            new CardModels.CardActivity("older", null));
        assertThat(item.identity().occasion()).isNull();
        assertThat(item.identity().qso()).isNull();
        assertThat(item.identity().qsoDateRange()).isEqualTo(new CardModels.QsoDateRange(null, null, 0));
        assertThat(item.identity().exchange()).isNull();
    }

    @Test
    void missingHistoricalCallsignsStayUnknown() {
        var card = card(qso("1", null, "  ", "older", null));

        var identity = CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED).identity();

        assertThat(identity.calls()).isEmpty();
        assertThat(identity.stationCallsigns()).isEmpty();
        assertThat(identity.activities()).containsExactly(new CardModels.CardActivity("older", null));
        assertThat(identity.qso()).isEqualTo(new CardModels.SingleQso(null, null, null, null));
        assertThat(identity.qsoDateRange()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"23:50", "23:50:00", "23:50:46"})
    void singleQsoUsesRecordedStartPrecisionBandAndMode(String time) {
        var card = card(contact("single", LocalDate.of(2026, 11, 5), time, "40m", "CW"));

        var identity = CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED).identity();

        assertThat(identity.qso()).isEqualTo(new CardModels.SingleQso("2026-11-05", time, "40m", "CW"));
        assertThat(identity.qsoDateRange()).isNull();
        assertThat(identity.exchange()).isNull();
    }

    @Test
    void multipleQsosUseEarliestAndLatestRecordedDatesAndCountEveryDatedContact() {
        var early = LocalDate.of(2026, 10, 30);
        var late = LocalDate.of(2026, 11, 5);
        var card = card(contact("late", late, null, null, null),
            contact("unknown", null, "23:50:00", null, null),
            contact("early", early, null, null, null),
            contact("also-early", early, null, null, null));

        var item = CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED);

        assertThat(item.qsoCount()).isEqualTo(4);
        assertThat(item.identity().qsoDateRange())
            .isEqualTo(new CardModels.QsoDateRange("2026-10-30", "2026-11-05", 3));
        assertThat(item.identity().qso()).isNull();
        assertThat(item.identity().exchange()).isNull();
    }

    @Test
    void eyeballCardsUseTheirOwnFullCallsAndOnlyTheRecordedOccasion() {
        var fields = new EyeballFields("BI1A/P", "BG1B/M", "2026-11-01", "12:00", "城市广场", null);
        var card = card();
        card.setEyeball(new Card.EyeballSnapshot("online", fields));

        var online = CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED);
        assertThat(online.identity().calls()).containsExactly("BG1B/M");
        assertThat(online.identity().stationCallsigns()).containsExactly("BI1A/P");
        assertThat(online.identity().activities()).isEmpty();
        assertThat(online.identity().occasion()).isNull();
        assertThat(online.identity().exchange()).isEqualTo(new CardModels.ExchangeTime("2026-11-01", "12:00"));
        assertThat(online.identity().qso()).isNull();
        assertThat(online.identity().qsoDateRange()).isNull();

        var offlineFields = new EyeballFields("BI1A/P", "BG1B/M", "2026-11-03", "12:00:10", null, null);
        card.setEyeball(new Card.EyeballSnapshot(null, offlineFields, EyeballExchange.Kind.OFFLINE, "周末聚会"));
        var offline = CardModels.CardListItem.from(card, CardQuery.Delivery.OFFLINE_PENDING);
        assertThat(offline.identity().calls()).containsExactly("BG1B/M");
        assertThat(offline.identity().stationCallsigns()).containsExactly("BI1A/P");
        assertThat(offline.identity().activities()).isEmpty();
        assertThat(offline.identity().occasion()).isEqualTo("周末聚会");
        assertThat(offline.identity().exchange()).isEqualTo(new CardModels.ExchangeTime("2026-11-03", "12:00:10"));
        assertThat(offline.identity().qso()).isNull();
        assertThat(offline.identity().qsoDateRange()).isNull();
    }

    private static Card card(Card.QsoSnapshot... snapshots) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("card"));
        card.setSpec(new Card.Spec("instance", "design", "测试", List.of(snapshots),
            Card.Stage.CREATION, false, false, null, null, "operator", Instant.EPOCH,
            "operator", Instant.EPOCH));
        return card;
    }

    private static Card.QsoSnapshot qso(String id, String station, String call, String activityId,
                                        String activityName) {
        var fields = new QsoFields(null, null, station, call, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null);
        return new Card.QsoSnapshot(id, activityId, fields, activityName);
    }

    private static Card.QsoSnapshot contact(String id, LocalDate date, String time, String band, String mode) {
        var fields = new QsoFields(date, time, "BI1A", "BG1A", mode, band, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null);
        return new Card.QsoSnapshot(id, "activity", fields, null);
    }
}
