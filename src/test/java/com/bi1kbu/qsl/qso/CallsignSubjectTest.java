package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class CallsignSubjectTest {
    @ParameterizedTest
    @ValueSource(strings = {"BG4ABC", " bg4abc ", "bg4abc/p", "BG4ABC/M", "BG4ABC/MM", "BG4ABC/AM", "BG4ABC/QRP"})
    void suggestsAndResolvesOnlySimpleCallsigns(String call) {
        assertThat(CallsignSubject.suggestion(call)).isEqualTo("BG4ABC");
        assertThat(CallsignSubject.resolve(call, null)).isEqualTo("BG4ABC");
        assertThat(CallsignSubject.resolve(call, " bg4abc ")).isEqualTo("BG4ABC");
        assertThatThrownBy(() -> CallsignSubject.resolve(call, "BG5XYZ"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("须与完整呼号的主体一致");
    }

    @ParameterizedTest
    @ValueSource(strings = {"JA1/BG4ABC", "BG4ABC/1", "JA1/BG4ABC/P", "BG4ABC/QRP/P"})
    void complexCallsRequireAnExplicitCompleteSegment(String call) {
        assertThat(CallsignSubject.suggestion(call)).isNull();
        assertThatThrownBy(() -> CallsignSubject.resolve(call, null))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("人工指定");
        assertThat(CallsignSubject.resolve(call, "bg4abc")).isEqualTo("BG4ABC");
        assertThatThrownBy(() -> CallsignSubject.resolve(call, "BG4AB"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("完整一段");
    }

    @ParameterizedTest
    @ValueSource(strings = {"BG4-ABC", "BG4 ABC", "BG4ABC/P", "ABC", "123", "呼号1", "BG4ABC_"})
    void rejectsSubjectsOutsideTheAgreedAlphanumericRule(String subject) {
        assertThatThrownBy(() -> CallsignSubject.resolve("JA1/BG4ABC/P", subject))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("英文字母和数字");
    }

    @Test
    void queryAndMixedSearchNormalizeKnownSuffixesWithoutGuessingComplexSubjects() {
        assertThat(CallsignSubject.query(" bg4abc/mm ")).isEqualTo("BG4ABC");
        assertThat(CallsignSubject.query(" bg4 ")).isEqualTo("BG4");
        assertThat(CallsignSubject.query(" ")).isNull();
        assertThatThrownBy(() -> CallsignSubject.query("EA8/BG4ABC/P"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("呼号主体");
        assertThatThrownBy(() -> CallsignSubject.query("BG4ABC\nX"))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(CallsignSubject.searchTerm("bg4abc/p")).isEqualTo("BG4ABC");
        assertThat(CallsignSubject.searchTerm(" r-000042 ")).isEqualTo("R-000042");
        assertThat(CallsignSubject.searchTerm("EA8/BG4ABC/P")).isEqualTo("EA8/BG4ABC/P");
        assertThat(CallsignSubject.searchTerm("x".repeat(253))).hasSize(253);
    }

    @Test
    void doesNotGuessRegistrationCountryOrHistoricalIdentity() {
        assertThat(CallsignSubject.resolve(" A1 ", null)).isEqualTo("A1");
        assertThat(CallsignSubject.suggestion(null)).isNull();
        assertThat(CallsignSubject.suggestion("ABC")).isNull();
        assertThat(CallsignSubject.suggestion("123")).isNull();
        assertThat(CallsignSubject.suggestion("BG4ABC//P")).isNull();
        assertThatThrownBy(() -> CallsignSubject.resolve("BG4ABC", "X".repeat(65)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("超过 64");
    }
}
