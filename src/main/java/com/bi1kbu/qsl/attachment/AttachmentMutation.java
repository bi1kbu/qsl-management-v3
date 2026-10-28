package com.bi1kbu.qsl.attachment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebExchangeDecorator;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.infra.utils.JsonUtils;

/** Native attachment request handling shared by guards with distinct reference owners. */
public final class AttachmentMutation {
    private static final String PATH = "/apis/storage.halo.run/v1alpha1/attachments/";
    private static final MediaType JSON_PATCH = MediaType.valueOf("application/json-patch+json");
    private static final ObjectMapper JSON = JsonUtils.mapper();

    private AttachmentMutation() { }

    public static String attachmentName(ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!path.startsWith(PATH)) { return null; }
        String name = path.substring(PATH.length());
        return name.isBlank() || name.contains("/") ? null : name;
    }

    public static Mono<byte[]> readBody(ServerWebExchange exchange) {
        return DataBufferUtils.join(exchange.getRequest().getBody())
            .map(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                DataBufferUtils.release(buffer);
                return bytes;
            }).defaultIfEmpty(new byte[0]).flatMap(bytes -> bytes.length == 0
                ? Mono.error(new ServerWebInputException("附件修改请求内容不能为空")) : Mono.just(bytes));
    }

    public static Mono<Boolean> changesFile(Attachment current, byte[] bytes, MediaType mediaType) {
        return Mono.fromCallable(() -> {
            JsonNode oldValue = JSON.valueToTree(current);
            JsonNode newValue;
            if (mediaType != null && MediaType.APPLICATION_JSON.isCompatibleWith(mediaType)) {
                newValue = JSON.readTree(bytes);
            } else if (mediaType != null && JSON_PATCH.isCompatibleWith(mediaType)) {
                newValue = JsonPatch.fromJson(JSON.readTree(bytes)).apply(oldValue);
            } else {
                throw new ServerWebInputException("不支持的附件修改格式");
            }
            return fileReferenceChanged(oldValue, newValue);
        }).onErrorMap(JsonProcessingException.class,
            error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件修改内容不是有效JSON", error))
            .onErrorMap(JsonPatchException.class,
                error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "附件JSON Patch无法应用", error));
    }

    private static boolean fileReferenceChanged(JsonNode oldValue, JsonNode newValue) {
        return !same(oldValue, newValue, "/metadata/name")
            || !same(oldValue, newValue, "/metadata/deletionTimestamp")
            // Storage policies may keep backend-specific object keys in annotations.
            || !same(oldValue, newValue, "/metadata/annotations")
            || !same(oldValue, newValue, "/spec/policyName")
            || !same(oldValue, newValue, "/spec/mediaType")
            || !same(oldValue, newValue, "/status/permalink");
    }

    private static boolean same(JsonNode left, JsonNode right, String pointer) {
        return java.util.Objects.equals(normalize(left.at(pointer)), normalize(right.at(pointer)));
    }

    private static JsonNode normalize(JsonNode value) {
        return value.isMissingNode() || value.isNull() ? null : value;
    }

    public static ServerWebExchange replay(ServerWebExchange exchange, byte[] bytes) {
        var request = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
            }
        };
        return new ServerWebExchangeDecorator(exchange) {
            @Override
            public org.springframework.http.server.reactive.ServerHttpRequest getRequest() { return request; }
        };
    }
}
