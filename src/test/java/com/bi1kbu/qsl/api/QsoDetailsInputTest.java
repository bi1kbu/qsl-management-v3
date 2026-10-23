package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.qso.QsoDetails;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class QsoDetailsInputTest {
    @Test
    void preservesUnicodeOriginalForStandardTextFacts() {
        var input = JsonUtils.jsonToObject(JsonUtils.objectToJson(Map.of(
            "qslVia", "  经由北京中转台  ",
            "satName", "  天宫空间站  "
        )), QsoDetails.Input.class);

        var details = QsoDetailsInput.validate(input, LocalDate.parse("2026-10-20"), "12:00", "SSB");

        assertThat(details.qslVia()).isEqualTo("经由北京中转台");
        assertThat(details.satName()).isEqualTo("天宫空间站");
    }

    @Test
    void preservesExactPositiveDecimalLengthsInMeters() {
        var input = JsonUtils.jsonToObject(JsonUtils.objectToJson(Map.of(
            "myAntennaLength", "12.0000000000000000001",
            "myFeedlineLength", "0.125",
            "antennaLength", "3.50",
            "feedlineLength", "42"
        )), QsoDetails.Input.class);

        var details = QsoDetailsInput.validate(input, LocalDate.parse("2026-10-20"), "12:00", "SSB");

        assertThat(details.myAntennaLength()).isEqualByComparingTo("12.0000000000000000001");
        assertThat(details.myFeedlineLength()).isEqualByComparingTo("0.125");
        assertThat(details.antennaLength()).isEqualByComparingTo("3.5");
        assertThat(details.feedlineLength()).isEqualByComparingTo("42");
        assertThat(details.values())
            .containsEntry("myAntennaLength", "12.0000000000000000001")
            .containsEntry("myFeedlineLength", "0.125")
            .containsEntry("antennaLength", "3.5")
            .containsEntry("feedlineLength", "42");

        String atLimit = "0." + "0".repeat(29) + "1";
        var boundary = input(Map.of("myAntennaLength", atLimit));
        assertThat(QsoDetailsInput.validate(
            boundary, LocalDate.parse("2026-10-20"), "12:00", "SSB").myAntennaLength())
            .isEqualByComparingTo(atLimit);
    }

    @Test
    void allowsUnknownButRequiresPositiveDecimalLengthsWithinInputLimit() {
        var unknownInput = JsonUtils.jsonToObject("{}", QsoDetails.Input.class);
        var unknown = QsoDetailsInput.validate(unknownInput, LocalDate.parse("2026-10-20"), "12:00", "SSB");
        assertThat(unknown).isNull();

        for (String value : new String[] {"0", "-1", "1e2", "123456789012345678901234567890123"}) {
            var input = JsonUtils.jsonToObject(JsonUtils.objectToJson(Map.of("myFeedlineLength", value)),
                QsoDetails.Input.class);
            assertThatThrownBy(() -> QsoDetailsInput.validate(input, LocalDate.parse("2026-10-20"), "12:00", "SSB"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
    }

    @Test
    void acceptsModeSpecificSubmodeAndRejectsMismatchedPair() {
        var valid = input(Map.of("submode", "usb"));
        var details = QsoDetailsInput.validate(valid, LocalDate.parse("2026-10-20"), "12:00", "ssb");
        assertThat(details.submode()).isEqualTo("USB");

        var invalid = input(Map.of("submode", "FT8"));
        assertThatThrownBy(() -> QsoDetailsInput.validate(
            invalid, LocalDate.parse("2026-10-20"), "12:00", "SSB"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
            .hasMessageContaining("子模式与当前 MODE 不匹配");
    }

    @Test
    void validatesExplicitEndDateAndMinutePrecisionWithoutRejectingAdifImplicitNextDay() {
        var sameDayMinute = input(Map.of("qsoDateOff", "2026-10-20", "timeOff", "23:59"));
        assertThat(QsoDetailsInput.validate(
            sameDayMinute, LocalDate.parse("2026-10-20"), "23:59:30", "SSB").timeOff()).isEqualTo("23:59");

        var nextDay = input(Map.of("qsoDateOff", "2026-10-21", "timeOff", "00:01"));
        assertThat(QsoDetailsInput.validate(
            nextDay, LocalDate.parse("2026-10-20"), "23:59:30", "SSB").qsoDateOff())
            .isEqualTo(LocalDate.parse("2026-10-21"));

        var implicitNextDay = input(Map.of("timeOff", "00:01"));
        assertThat(QsoDetailsInput.validate(
            implicitNextDay, LocalDate.parse("2026-10-20"), "23:59:30", "SSB").timeOff())
            .isEqualTo("00:01");

        var earlierSameDay = input(Map.of("qsoDateOff", "2026-10-20", "timeOff", "23:58"));
        assertThatThrownBy(() -> QsoDetailsInput.validate(
            earlierSameDay, LocalDate.parse("2026-10-20"), "23:59:30", "SSB"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
            .hasMessageContaining("结束时刻不能早于开始时刻");
    }

    @Test
    void preservesLargeSerialIntegersAndTreatsBlankAsUnknown() {
        String serial = "12345678901234567890123456789012";
        var detailsInput = input(Map.of("srx", serial, "operator", "  "));
        var details = QsoDetailsInput.validate(detailsInput, LocalDate.parse("2026-10-20"), "12:00", "SSB");

        assertThat(details.srx().toString()).isEqualTo(serial);
        assertThat(details.operator()).isNull();

        var serialZero = input(Map.of("srx", "0"));
        assertThat(QsoDetailsInput.validate(serialZero, LocalDate.parse("2026-10-20"), "12:00", "SSB").srx())
            .isZero();

        var tenTenZero = input(Map.of("tenTen", "0"));
        assertThatThrownBy(() -> QsoDetailsInput.validate(
            tenTenZero, LocalDate.parse("2026-10-20"), "12:00", "SSB"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

        var tooLong = input(Map.of("srx", serial + "3"));
        assertThatThrownBy(() -> QsoDetailsInput.validate(
            tooLong, LocalDate.parse("2026-10-20"), "12:00", "SSB"))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    private static QsoDetails.Input input(Map<String, String> values) {
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(values), QsoDetails.Input.class);
    }
}
