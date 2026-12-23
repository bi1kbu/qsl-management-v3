package com.bi1kbu.qsl.printing;

import static com.bi1kbu.qsl.api.InputText.invalid;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 限制请求体大小后解析，带底图的模板可能超过 WebFlux 默认缓冲区。 */
final class PrintUpload {
    static final int MAX_DOCUMENT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_REQUEST_BYTES = MAX_DOCUMENT_BYTES + 4096;
    private static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private PrintUpload() { }

    record Create(String requestId, PrintDocument document) { }
    record Update(long version, PrintDocument document) { }

    static Mono<Create> create(ServerRequest request, PrintConfiguration.Kind kind) {
        return body(request, MAX_REQUEST_BYTES).map(root -> {
            PrintDocument.object(root, "新增请求", "requestId", "printerModel", "content");
            return new Create(PrintDocument.text(root, "requestId"), document(root, kind));
        });
    }

    static Mono<Update> update(ServerRequest request, PrintConfiguration.Kind kind) {
        return body(request, MAX_REQUEST_BYTES).map(root -> {
            PrintDocument.object(root, "更新请求", "version", "printerModel", "content");
            return new Update(version(root, "version"), document(root, kind));
        });
    }

    static Mono<Long> version(ServerRequest request) {
        return body(request, 4096).map(root -> {
            PrintDocument.object(root, "操作请求", "version");
            return version(root, "version");
        });
    }

    static long version(JsonNode root, String field) {
        var version = root.path(field);
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
            throw invalid("须提供有效的当前版本 " + field);
        }
        return version.longValue();
    }

    private static PrintDocument document(JsonNode root, PrintConfiguration.Kind kind) {
        var model = root.get("printerModel");
        if (model != null && !model.isTextual()) { throw invalid("打印机名称（型号）须为文字"); }
        return kind.parse(root.path("content"), model == null ? null : model.textValue());
    }

    static Mono<JsonNode> body(ServerRequest request, int limit) {
        if (request.headers().contentType().filter(MediaType.APPLICATION_JSON::isCompatibleWith).isEmpty()) {
            return Mono.error(new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "请提交 JSON 请求"));
        }
        if (request.headers().contentLength().orElse(0) > limit) { return Mono.error(tooLarge(limit)); }
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), limit)
            .onErrorMap(DataBufferLimitException.class, error -> tooLarge(limit))
            .switchIfEmpty(Mono.error(invalid("缺少打印配置请求")))
            .map(buffer -> {
                try {
                    if (buffer.readableByteCount() > limit) { throw tooLarge(limit); }
                    var bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    return bytes;
                } finally {
                    DataBufferUtils.release(buffer);
                }
            })
            .publishOn(Schedulers.boundedElastic())
            .map(bytes -> {
                try {
                    return parseJson(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString());
                } catch (CharacterCodingException ex) {
                    throw invalid("请使用 UTF-8 编码的 JSON");
                }
            });
    }

    static JsonNode parseJson(String text) {
        try {
            var root = JSON.readTree(text);
            if (root == null || !root.isObject()) { throw invalid("打印配置须为 JSON 对象"); }
            return root;
        } catch (JsonProcessingException ex) {
            throw invalid("打印配置不是有效的 JSON，或包含重复字段");
        }
    }

    static void requireSize(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_DOCUMENT_BYTES) { throw tooLarge(); }
        // 备份中整份 JSON 会再次转义。单对象上限 16 MiB，预留元数据和待补审计空间。
        int stored = bytes.length;
        for (byte value : bytes) {
            if (value == '"' || value == '\\') { stored++; }
        }
        if (stored > 16 * 1024 * 1024 - 65536) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "打印配置转义后过大，请精简内容");
        }
    }

    private static ResponseStatusException tooLarge(int limit) {
        return limit == MAX_REQUEST_BYTES ? tooLarge()
            : new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "请求不能超过 " + limit + " 字节");
    }

    static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "请求过大，打印配置文档不能超过 8 MiB");
    }
}
