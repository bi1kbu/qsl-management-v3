package com.bi1kbu.qsl.received;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.attachment.AttachmentMutation;
import java.nio.charset.StandardCharsets;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.security.AuthenticationSecurityWebFilter;

/** Protects all current and historical received-item image references, including soft-deleted items. */
@Component
@Order(200)
public class ReceivedImageGuard implements AuthenticationSecurityWebFilter {
    private final ReactiveExtensionClient client;
    private final ReceivedOperations operations;

    public ReceivedImageGuard(ReactiveExtensionClient client, ReceivedOperations operations) {
        this.client = client;
        this.operations = operations;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        String name = AttachmentMutation.attachmentName(exchange);
        if (name == null || !(HttpMethod.DELETE.equals(method) || HttpMethod.PUT.equals(method)
            || HttpMethod.PATCH.equals(method))) {
            return chain.filter(exchange);
        }
        return operations.run(() -> referenced(name).flatMap(referenced -> {
            if (!referenced) { return chain.filter(exchange); }
            if (HttpMethod.DELETE.equals(method)) { return forbidden(exchange); }
            return client.fetch(Attachment.class, name)
                .switchIfEmpty(Mono.error(new ServerWebInputException("已被收到实物引用的图片附件不能修改")))
                .flatMap(current -> AttachmentMutation.readBody(exchange).flatMap(bytes ->
                    AttachmentMutation.changesFile(current, bytes, exchange.getRequest().getHeaders().getContentType())
                        .flatMap(changesFile -> changesFile ? forbidden(exchange)
                            : chain.filter(AttachmentMutation.replay(exchange, bytes)))));
        }));
    }

    private Mono<Boolean> referenced(String name) {
        var options = ListOptions.builder().andQuery(equal("imageAttachmentNames", name)).build();
        return client.listBy(ReceivedItem.class, options, PageRequestImpl.of(1, 1))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "收到实物图片引用查询未返回结果，无法核对文件保护范围")))
            .map(result -> {
                if (result.getTotal() < 0) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "收到实物图片引用查询返回无效计数，无法核对文件保护范围");
                }
                return result.getTotal() > 0;
            });
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] message = "{\"status\":403,\"message\":\"该图片曾被收到实物引用，不能删除或修改文件信息\"}"
            .getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(message)));
    }
}
