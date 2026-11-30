package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.api.InputText;
import java.util.Objects;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.web.reactive.function.server.ServerRequest;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

/** Editable template JSON excludes record identity, revisions and runtime data. */
public final class EqslTemplateJson {
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
        .withCoercionConfig(LogicalType.Textual, config -> config
            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
        .build();

    private EqslTemplateJson() { }

    public static Mono<String> body(ServerRequest request) {
        return request.bodyToMono(String.class)
            .onErrorMap(DataBufferLimitException.class, error -> InputText.invalid("模板 JSON 超过大小上限"))
            .switchIfEmpty(Mono.error(InputText.invalid("请输入模板 JSON")));
    }

    public static <T> T read(String text, Class<T> type) {
        try {
            T result = JSON.readValue(text, type);
            if (result == null) { throw InputText.invalid("模板 JSON 须为对象"); }
            return result;
        } catch (JacksonException error) {
            throw InputText.invalid("模板 JSON 格式无效，请检查语法、字段名称、类型及重复字段");
        }
    }

    public static String name(String value) {
        if (value == null) { throw InputText.invalid("须提供模板名称字段 name"); }
        return Objects.toString(InputText.optional(value, "模板名称", 128), "");
    }
}
