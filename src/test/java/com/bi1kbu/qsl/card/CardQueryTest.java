package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class CardQueryTest {
    @Test
    void optionalExactFiltersAndPageAreParsed() {
        var query = CardQuery.of(" design-a ", " batch-a ", "REWORK", "false", 2, 100);
        assertThat(query.cardDesignId()).isEqualTo("design-a");
        assertThat(query.batchId()).isEqualTo("batch-a");
        assertThat(query.stage()).isEqualTo(Card.Stage.REWORK);
        assertThat(query.released()).isFalse();
        assertThat(query.delivery()).isNull();
        assertThat(query.page()).isEqualTo(2);
        assertThat(query.size()).isEqualTo(100);
        assertThat(CardQuery.of(null, null, "CREATION", "true", 1, 20).released()).isTrue();
        assertThat(CardQuery.of(null, null, "MADE", null, 1, 20).stage()).isEqualTo(Card.Stage.MADE);
        assertThat(CardQuery.page(1, 20).stage()).isNull();
        assertThat(CardQuery.page(1, 20).released()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "made", "PACKED", " CREATION", "MADE "})
    void invalidStageIsBadRequest(String stage) {
        invalid(() -> CardQuery.of(null, null, stage, null, 1, 20));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "TRUE", "0", " true", "false "})
    void invalidReleasedIsBadRequest(String released) {
        invalid(() -> CardQuery.of(null, null, null, released, 1, 20));
    }

    @Test
    void deliveryAcceptsOnlyEstablishedStates() {
        for (var delivery : CardQuery.Delivery.values()) {
            assertThat(CardQuery.of(null, null, null, null, delivery.name(), 1, 20).delivery())
                .isEqualTo(delivery);
        }
        assertThat(CardQuery.of(null, null, null, null, null, 1, 20).delivery()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "unpacked", "PACKED", " UNPACKED", "RECEIVED ", "RETURNED"})
    void invalidDeliveryIsBadRequest(String delivery) {
        invalid(() -> CardQuery.of(null, null, null, null, delivery, 1, 20));
    }

    @Test
    void invalidPageAndOversizedIdentifiersAreBadRequests() {
        invalid(() -> CardQuery.page(0, 20));
        invalid(() -> CardQuery.page(1, 0));
        invalid(() -> CardQuery.page(1, 101));
        invalid(() -> CardQuery.of("a".repeat(129), null, null, null, 1, 20));
        invalid(() -> CardQuery.of(null, "b".repeat(129), null, null, 1, 20));
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
