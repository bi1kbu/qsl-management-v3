package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import com.github.fge.jsonpatch.JsonPatchException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebExchangeDecorator;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.infra.utils.JsonUtils;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.security.AuthenticationSecurityWebFilter;

/** Keeps files used by any card design or card snapshot immutable through Halo's native API. */
@Component
public class CardImageGuard implements AuthenticationSecurityWebFilter {
    private static final String PATH = "/apis/storage.halo.run/v1alpha1/attachments/";
    private static final MediaType JSON_PATCH = MediaType.valueOf("application/json-patch+json");
    private static final ObjectMapper JSON = JsonUtils.mapper();

    private final ReactiveExtensionClient client;
    private final CardOperations operations;

    public CardImageGuard(ReactiveExtensionClient client, CardOperations operations) {
        this.client = client;
        this.operations = operations;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        String name = attachmentName(exchange);
        if (name == null || !(HttpMethod.DELETE.equals(method) || HttpMethod.PUT.equals(method)
            || HttpMethod.PATCH.equals(method))) {
            return chain.filter(exchange);
        }
        return operations.run(() -> referenced(name).flatMap(referenced -> {
            if (!referenced) {
                return chain.filter(exchange);
            }
            if (HttpMethod.DELETE.equals(method)) {
                return forbidden(exchange);
            }
            return client.fetch(Attachment.class, name)
                .switchIfEmpty(Mono.error(new ServerWebInputException("已被卡片引用的图片附件不能修改")))
                .flatMap(current -> inspectBody(exchange, chain, current));
        }));
    }

    private Mono<Void> inspectBody(ServerWebExchange exchange, WebFilterChain chain,
                                   Attachment current) {
        return DataBufferUtils.join(exchange.getRequest().getBody())
            .map(buffer -> {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                DataBufferUtils.release(buffer);
                return bytes;
            })
            .defaultIfEmpty(new byte[0])
            .flatMap(bytes -> {
                if (bytes.length == 0) {
                    return Mono.error(new ServerWebInputException("附件修改请求内容不能为空"));
                }
                return mayChangeFile(current, bytes, exchange.getRequest().getHeaders().getContentType())
                    .flatMap(changesFile -> changesFile ? forbidden(exchange)
                        : chain.filter(replay(exchange, bytes)));
            });
    }

    private Mono<Boolean> mayChangeFile(Attachment current, byte[] bytes, MediaType mediaType) {
        return Mono.fromCallable(() -> {
            JsonNode oldValue = JSON.valueToTree(current);
            JsonNode newValue;
            if (isPut(mediaType)) {
                newValue = JSON.readTree(bytes);
            } else if (isJsonPatch(mediaType)) {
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

    private Mono<Boolean> referenced(String name) {
        var options = ListOptions.builder().andQuery(equal("imageAttachmentNames", name)).build();
        var cardOptions = ListOptions.builder().andQuery(equal("imageAttachmentName", name)).build();
        return Mono.zip(
                client.listBy(CardDesign.class, options, PageRequestImpl.of(1, 1)),
                client.listBy(Card.class, cardOptions, PageRequestImpl.of(1, 1)))
            .map(results -> results.getT1().getTotal() > 0 || results.getT2().getTotal() > 0);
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

    private static boolean isPut(MediaType mediaType) {
        return mediaType != null && MediaType.APPLICATION_JSON.isCompatibleWith(mediaType);
    }

    private static boolean isJsonPatch(MediaType mediaType) {
        return mediaType != null && JSON_PATCH.isCompatibleWith(mediaType);
    }

    private static String attachmentName(ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!path.startsWith(PATH)) {
            return null;
        }
        String name = path.substring(PATH.length());
        return name.isBlank() || name.contains("/") ? null : name;
    }

    private static ServerWebExchange replay(ServerWebExchange exchange, byte[] bytes) {
        var request = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(bytes)));
            }
        };
        return new ServerWebExchangeDecorator(exchange) {
            @Override
            public org.springframework.http.server.reactive.ServerHttpRequest getRequest() {
                return request;
            }
        };
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] message = "{\"status\":403,\"message\":\"该图片曾被卡款或卡片引用，不能删除或修改文件信息\"}"
            .getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(message)));
    }
}
