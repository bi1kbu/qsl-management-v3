package com.bi1kbu.qsl.papermail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class PaperMailTextTest {
    @ParameterizedTest @ValueSource(strings = {"a@example.test,b@example.test", "Display <a@example.test>",
        "group:a@example.test;", "a@example.test\r\nBcc:b@example.test", "a@example.test\u0000", "@example.test", "a@"})
    void onlyOneBareMailboxCanBeConfirmed(String email) {
        assertThatThrownBy(() -> PaperMailEvent.normalizeEmail(email)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test void emailNormalizationRetainsConfirmedCaseAndAllowsAbsentBeforeEventCreation() {
        assertThat(PaperMailEvent.normalizeEmail(" Alice@Example.test ")).isEqualTo("Alice@Example.test");
        assertThat(PaperMailEvent.normalizeEmail(" ")).isNull();
        assertThatThrownBy(() -> event(null)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @ParameterizedTest @ValueSource(strings = {"0", "1", "true", "\"manual\"", "\"UNKNOWN\""})
    void incomingPoliciesDoNotCoerceOrdinalsOrUnknownNames(String token) {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThatThrownBy(() -> mapper.readValue("{\"version\":0,\"produced\":" + token + "}", PaperMailModels.SettingsInput.class))
            .isInstanceOf(tools.jackson.databind.DatabindException.class);
    }

    @ParameterizedTest @ValueSource(strings = {"0", "true", "\"produced\"", "\"OTHER\""})
    void incomingScenesRequireSupportedStrings(String token) {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThatThrownBy(() -> mapper.readValue("{\"scene\":" + token + "}", PaperMailModels.TestInput.class))
            .isInstanceOf(tools.jackson.databind.DatabindException.class);
    }

    @Test void producedTextDoesNotInventDispatchOrReceiptFacts() {
        var text = PaperMailText.render(event("alice@example.test"), null, false);
        assertThat(text.body()).contains("已完成制卡").doesNotContain("另行安排交付", "已完成投递", "确认链接");
        assertThat(text.receiptUrl()).isNull();
    }

    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {" ", "R-000001\ninternal"})
    void receivedEventsRequireTheirOwnSingleLinePublicNumber(String number) {
        assertThatThrownBy(() -> new PaperMailEvent("received-event", "scope", PaperMailEvent.Scene.RECEIVED,
            "received-internal", "BI1KBU", "JA1ABC", List.of(), "alice@example.test", Instant.EPOCH,
            null, number, null, PaperMailEvent.currentSession()))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test void outgoingCardNumbersAndReceivedItemNumbersCannotBeMixed() {
        assertThatThrownBy(() -> new PaperMailEvent("received-event", "scope", PaperMailEvent.Scene.RECEIVED,
            "received-internal", "BI1KBU", "JA1ABC", List.of("card"), "alice@example.test", Instant.EPOCH,
            null, "R-000001", null, PaperMailEvent.currentSession()))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> new PaperMailEvent("produced-event", "scope", PaperMailEvent.Scene.PRODUCED,
            "card", "BI1KBU", "JA1ABC", List.of("card"), "alice@example.test", Instant.EPOCH,
            null, "R-000001", null, PaperMailEvent.currentSession()))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    private static PaperMailEvent event(String email) {
        return new PaperMailEvent("event", "scope", PaperMailEvent.Scene.PRODUCED, "card", "BI1KBU", "JA1ABC",
            List.of("card"), email, Instant.parse("2026-12-06T00:00:00Z"), null, null, null, PaperMailEvent.currentSession());
    }
}
