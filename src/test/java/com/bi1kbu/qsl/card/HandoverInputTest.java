package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;

class HandoverInputTest {
    private static final JacksonJsonDecoder DECODER = new JacksonJsonDecoder();

    @ParameterizedTest
    @EnumSource(Card.HandoverStatus.class)
    void acceptsExplicitFactNames(Card.HandoverStatus status) {
        assertThat(decode("{\"version\":1,\"status\":\"" + status.name() + "\"}").status()).isEqualTo(status);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "2", "-1", "0.0", "true", "[]", "{}",
        "\"0\"", "\"\"", "\" UNKNOWN\"", "\"unknown\""})
    void rejectsCoercionOfNumbersOrOtherTypesIntoDeliveryFacts(String value) {
        assertThatThrownBy(() -> decode("{\"version\":1,\"status\":" + value + "}"))
            .isInstanceOf(DecodingException.class);
    }

    @Test
    void missingStatusIsNotSilentlyNotHandedOver() {
        assertThat(decode("{\"version\":1}").status()).isNull();
    }

    private static CardModels.ChangeHandover decode(String json) {
        return (CardModels.ChangeHandover) DECODER.decode(
            DefaultDataBufferFactory.sharedInstance.wrap(json.getBytes(StandardCharsets.UTF_8)),
            ResolvableType.forClass(CardModels.ChangeHandover.class), MediaType.APPLICATION_JSON, Map.of());
    }
}
