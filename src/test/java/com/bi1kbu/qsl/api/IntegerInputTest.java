package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.StockModels;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;

class IntegerInputTest {
    // Halo 2.23.2 WebFlux uses Jackson 3; its legacy JsonUtils mapper is not the HTTP decoder.
    private static final JacksonJsonDecoder DECODER = new JacksonJsonDecoder();

    @ParameterizedTest
    @ValueSource(longs = {0L, 1L, Long.MIN_VALUE, Long.MAX_VALUE})
    void integerTokensKeepTheirExactValue(long value) {
        var batch = decode(
            "{\"totalQuantity\":" + value + ",\"initialAvailable\":" + value + "}",
            StockModels.CreateBatch.class);
        var change = decode("{\"version\":" + value + "}",
            CardModels.ChangeCard.class);

        assertThat(batch.totalQuantity()).isEqualTo(value);
        assertThat(batch.initialAvailable()).isEqualTo(value);
        assertThat(change.version()).isEqualTo(value);
    }

    @Test
    void nullAndMissingValuesRemainAvailableToRequiredFieldValidation() {
        var explicitNull = decode(
            "{\"totalQuantity\":null,\"initialAvailable\":null}", StockModels.CreateBatch.class);
        var missing = decode("{}", StockModels.CreateBatch.class);
        assertThat(explicitNull.totalQuantity()).isNull();
        assertThat(explicitNull.initialAvailable()).isNull();
        assertThat(missing.totalQuantity()).isNull();
        assertThat(missing.initialAvailable()).isNull();
        assertThat(decode("{\"version\":null}",
            CardModels.ChangeCard.class).version()).isNull();
        assertThat(decode("{}", CardModels.ChangeCard.class).version()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.9", "1.0", "1e2", "\"1\"", "true", "[]", "{}",
        "9223372036854775808", "-9223372036854775809"})
    void fractionalCoercedAndOutOfRangeValuesCannotReachBusinessLogic(String token) {
        for (String field : new String[] {"totalQuantity", "initialAvailable"}) {
            assertThatThrownBy(() -> decode(
                "{\"" + field + "\":" + token + "}", StockModels.CreateBatch.class))
                .isInstanceOf(DecodingException.class);
        }
        assertThatThrownBy(() -> decode(
            "{\"version\":" + token + "}", CardModels.ChangeCard.class))
            .isInstanceOf(DecodingException.class);
    }

    private static <T> T decode(String json, Class<T> type) {
        var buffer = DefaultDataBufferFactory.sharedInstance.wrap(json.getBytes(StandardCharsets.UTF_8));
        return type.cast(DECODER.decode(buffer, ResolvableType.forClass(type),
            MediaType.APPLICATION_JSON, Map.of()));
    }
}
