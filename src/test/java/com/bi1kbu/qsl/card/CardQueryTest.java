package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.QsoFields;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class CardQueryTest {
    @Test
    void optionalExactFiltersAndPageAreParsed() {
        var query = CardQuery.of(" design-a ", "MADE", "false", 2, 100);
        assertThat(query.cardDesignId()).isEqualTo("design-a");
        assertThat(query.stage()).isEqualTo(Card.Stage.MADE);
        assertThat(query.released()).isFalse();
        assertThat(query.delivery()).isNull();
        assertThat(query.page()).isEqualTo(2);
        assertThat(query.size()).isEqualTo(100);
        assertThat(CardQuery.of(null, "CREATION", "true", 1, 20).released()).isTrue();
        assertThat(CardQuery.of(null, "MADE", null, 1, 20).stage()).isEqualTo(Card.Stage.MADE);
        assertThat(CardQuery.page(1, 20).stage()).isNull();
        assertThat(CardQuery.page(1, 20).released()).isNull();
    }

    @Test
    void keywordIsOptionalTrimmedAndBounded() {
        assertThat(CardQuery.of(null, null, null, null, 1, 20, null, null, "  ").keyword()).isNull();
        var limit = "x".repeat(253);
        assertThat(CardQuery.of(null, null, null, null, 1, 20, null, null, " " + limit + " ").keyword())
            .isEqualTo(limit);
        invalid(() -> CardQuery.of(null, null, null, null, 1, 20, null, null, limit + "x"));
        invalid(() -> CardQuery.of(null, null, null, null, 1, 20, null, null, "A\0B"));
    }

    @Test
    void keywordIndexesBothSubjectsWithoutIndexingUnknownOrRewritingOriginalCalls() {
        var card = new Card();
        card.setSpec(new Card.Spec("instance", "design", "设计",
            List.of(snapshot("first", "BI1FIRST/P", "BG1FIRST", null),
                snapshot("next", "BI1NEXT", "F/BG1NEXT/Q", "BG1NEXT"),
                snapshot("historical", null, "F/BG1UNKNOWN/P", null)), Card.Stage.CREATION, false, false,
            null, null, null, null, null, null));
        assertThat(CardQuery.snapshotCallSubjectSearch(card)).isEqualTo("BG1FIRST\0BG1NEXT\0BI1FIRST\0BI1NEXT");
        assertThat(ReceivedCardLinks.searchableSubjects(card)).isEqualTo("BG1FIRST\0BG1NEXT");
        assertThat(ReceivedCardLinks.calls(card)).contains("F/BG1NEXT/Q", "F/BG1UNKNOWN/P");
        card.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields("BI1EYE/P", "BG1EYE",
            "2026-11-05", "12:00", null, null)));
        assertThat(CardQuery.snapshotCallSubjectSearch(card)).isEqualTo("BG1EYE\0BI1EYE");
        assertThat(ReceivedCardLinks.searchableSubjects(card)).isEqualTo("BG1EYE");
    }

    private static Card.QsoSnapshot snapshot(String id, String station, String call, String subject) {
        return new Card.QsoSnapshot(id, null, new QsoFields(null, null, station, call, null, null, null,
            null, null, null, null, null, subject, null, null, null, null, null, null, null, null), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "made", "PACKED", " CREATION", "MADE "})
    void invalidStageIsBadRequest(String stage) {
        invalid(() -> CardQuery.of(null, stage, null, 1, 20));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "TRUE", "0", " true", "false "})
    void invalidReleasedIsBadRequest(String released) {
        invalid(() -> CardQuery.of(null, null, released, 1, 20));
    }

    @Test
    void deliveryAcceptsOnlyEstablishedStates() {
        for (var delivery : CardQuery.Delivery.values()) {
            assertThat(CardQuery.of(null, null, null, delivery.name(), 1, 20).delivery())
                .isEqualTo(delivery);
        }
        assertThat(CardQuery.of(null, null, null, null, 1, 20).delivery()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unpacked", "PACKED", " UNPACKED", "RECEIVED ", "RETURNED"})
    void invalidDeliveryIsBadRequest(String delivery) {
        invalid(() -> CardQuery.of(null, null, null, delivery, 1, 20));
    }

    @Test
    void invalidPageAndOversizedIdentifiersAreBadRequests() {
        invalid(() -> CardQuery.page(0, 20));
        invalid(() -> CardQuery.page(1, 0));
        invalid(() -> CardQuery.page(1, 101));
        invalid(() -> CardQuery.of("a".repeat(129), null, null, 1, 20));
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
