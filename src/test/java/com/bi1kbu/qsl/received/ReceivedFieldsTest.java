package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ReceivedFieldsTest {
    @Test
    void cardsRequirePartnerCallsignWhileOtherFactsMayRemainUnknown() {
        for (var kind : List.of(ReceivedItem.Kind.QSL, ReceivedItem.Kind.EYEBALL)) {
            for (String call : Arrays.asList(null, " ")) {
                invalid(new ReceivedFields(kind, call, "2026-10-26", null, null));
            }
            assertThat(ReceivedFields.validate(new ReceivedFields(kind, " ja1abc/p ", "2026-10-26", null, " 中文备注 ")))
                .isEqualTo(new ReceivedFields(kind, "JA1ABC/P", "2026-10-26", null, "中文备注"));
        }
        assertThat(ReceivedFields.validate(new ReceivedFields(ReceivedItem.Kind.OTHER, " ", "0001-01-01", " ", null)))
            .isEqualTo(new ReceivedFields(ReceivedItem.Kind.OTHER, null, "0001-01-01", null, null));
        assertThat(ReceivedFields.validate(new ReceivedFields(ReceivedItem.Kind.OTHER, " ja1abc ", "2024-02-29", " 纪念币 ", null)))
            .isEqualTo(new ReceivedFields(ReceivedItem.Kind.OTHER, "JA1ABC", "2024-02-29", "纪念币", null));
    }

    @Test
    void dateIsRequiredAndStrictWithoutInventingAnyTime() {
        invalid(null);
        invalid(new ReceivedFields(null, "JA1ABC", "2026-10-26", null, null));
        for (String date : Arrays.asList(null, " ", "2026-1-01", "2026-02-29", "0000-01-01", "2026-10-26T00:00:00Z")) {
            invalid(new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC", date, null, null));
        }
        var mapper = JsonMapper.builder().build();
        var fields = ReceivedFields.validate(new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-26", null, null));
        assertThat(mapper.writeValueAsString(fields)).doesNotContain("Time", "00:00", "Instant");
    }

    @Test
    void validatesLengthsAndDoesNotStoreSpecificNameForCards() {
        invalid(new ReceivedFields(ReceivedItem.Kind.QSL, "呼".repeat(65), "2026-10-26", null, null));
        invalid(new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC", "2026-10-26", "纪念币", null));
        invalid(new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-26", "名".repeat(501), null));
        invalid(new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-26", null, "注".repeat(2001)));
        var accepted = ReceivedFields.validate(new ReceivedFields(ReceivedItem.Kind.OTHER, "呼".repeat(64),
            "9999-12-31", "名".repeat(500), "注".repeat(2000)));
        assertThat(accepted.name()).hasSize(500);
        assertThat(accepted.note()).hasSize(2000);
    }

    @Test
    void enumJsonRequiresExplicitNamesAndDisplayNumberHasNoUpperDigitLimit() {
        var mapper = JsonMapper.builder().build();
        for (String token : List.of("0", "1", "2", "\"0\"", "true", "\"UNKNOWN\"", "\"qsl\"")) {
            assertThatThrownBy(() -> mapper.readValue("{\"kind\":" + token + "}", ReceivedFields.class))
                .isInstanceOf(tools.jackson.databind.DatabindException.class);
        }
        assertThat(mapper.readValue("{\"kind\":\"QSL\"}", ReceivedFields.class).kind()).isEqualTo(ReceivedItem.Kind.QSL);
        assertThat(ReceivedItem.number(1)).isEqualTo("R-000001");
        assertThat(ReceivedItem.number(1000000)).isEqualTo("R-1000000");
        assertThat(ReceivedItem.number(Long.MAX_VALUE)).isEqualTo("R-9223372036854775807");
        assertThatThrownBy(() -> ReceivedItem.number(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originIsOptionalAndDistinctFromPhysicalTypeButRejectsUnknownValues() {
        for (String source : java.util.List.of("QSO", "ONLINE_EYEBALL", "OFFLINE_EYEBALL")) {
            var fields = new ReceivedFields(ReceivedItem.Kind.EYEBALL, "JA1ABC", "2026-10-26", null, null, source);
            assertThat(ReceivedFields.validate(fields).source()).isEqualTo(source);
        }
        assertThat(ReceivedFields.validate(new ReceivedFields(ReceivedItem.Kind.OTHER, null,
            "2026-10-26", null, null, " ")).source()).isNull();
        for (String source : java.util.List.of("MAIL", "1", "qso")) {
            invalid(new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC", "2026-10-26", null, null, source));
        }
    }

    private static void invalid(ReceivedFields fields) {
        assertThatThrownBy(() -> ReceivedFields.validate(fields)).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
