package com.bi1kbu.qsl.teammail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class TeamMailTextTest {
    @Test void unicodeVariablesAreOrderedDeduplicatedAndReplacedOnlyOnce() {
        assertThat(TeamMailText.variables("询址 {{呼号}}", "{{ name_2 }} / {{呼号}}"))
            .containsExactly("呼号", "name_2");
        var rendered = TeamMailText.render("询址 {{呼号}}", "{{ name_2 }} / {{呼号}}",
            Map.of("呼号", "BI1KBU", "name_2", "{{呼号}} $1 \\"));
        assertThat(rendered.subject()).isEqualTo("询址 BI1KBU");
        assertThat(rendered.body()).isEqualTo("{{呼号}} $1 \\ / BI1KBU");
    }

    @Test void emptyBodyAndMaximumLengthsRemainValid() {
        TeamMailText.validateContent("s".repeat(200), "文".repeat(20_000));
        assertThat(TeamMailText.render("subject", "", Map.of()).body()).isEmpty();
        bad(() -> TeamMailText.validateContent("s".repeat(201), "body"));
        bad(() -> TeamMailText.validateContent("subject", "文".repeat(20_001)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", " ", "{{bad-name}}", "{{a", "a}}", "{{}}"})
    void malformedOrUnfilledVariablesFail(String value) {
        if (value.equals("missing")) { bad(() -> TeamMailText.render("{{name}}", "", Map.of())); }
        else if (value.isBlank()) { bad(() -> TeamMailText.render("{{name}}", "", Map.of("name", value))); }
        else { bad(() -> TeamMailText.variables(value, "")); }
    }

    @Test void extraVariablesAndVariableHeaderInjectionFail() {
        bad(() -> TeamMailText.render("hello", "", Map.of("unused", "x")));
        bad(() -> TeamMailText.render("hello {{name}}", "", Map.of("name", "x\r\nBcc: leak@example.test")));
        bad(() -> TeamMailText.validateContent("subject", "bad\u0000body"));
        bad(() -> TeamMailText.validateContent("subject", "bad\uD800"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "no-address", "a@example.test,b@example.test", "Name <a@example.test>",
        "group:a@example.test;", "a@example.test\r\nBcc:b@example.test"})
    void onlyOnePlainMailboxIsAccepted(String value) { bad(() -> TeamMailText.mailbox(value)); }

    @Test void recipientWhitespaceIsTrimmedButAddressCaseIsPreserved() {
        assertThat(TeamMailText.mailbox("  Alice@Example.test  ")).isEqualTo("Alice@Example.test");
    }

    private static void bad(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
