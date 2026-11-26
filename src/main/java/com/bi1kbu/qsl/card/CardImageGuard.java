package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.attachment.AttachmentMutation;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.send.EqslSendTask;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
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
import run.halo.app.extension.Extension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.security.AuthenticationSecurityWebFilter;

/** Keeps every physical-card and electronic-template image immutable through Halo's native API. */
// Image guards hold their gates through the chain: always acquire Card, then Eqsl, then Received.
@Component
@Order(100)
public class CardImageGuard implements AuthenticationSecurityWebFilter {
    private final ReactiveExtensionClient client;
    private final CardOperations operations;
    private final EqslOperations eqslOperations;

    public CardImageGuard(ReactiveExtensionClient client, CardOperations operations, EqslOperations eqslOperations) {
        this.client = client;
        this.operations = operations;
        this.eqslOperations = eqslOperations;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        String name = AttachmentMutation.attachmentName(exchange);
        if (name == null || !(HttpMethod.DELETE.equals(method) || HttpMethod.PUT.equals(method)
            || HttpMethod.PATCH.equals(method))) {
            return chain.filter(exchange);
        }
        return operations.run(() -> eqslOperations.run(() -> referenced(name).flatMap(referenced -> {
            if (!referenced) {
                return chain.filter(exchange);
            }
            if (HttpMethod.DELETE.equals(method)) {
                return forbidden(exchange);
            }
            return client.fetch(Attachment.class, name)
                .switchIfEmpty(Mono.error(new ServerWebInputException("已被卡片或电子卡模板引用的图片附件不能修改")))
                .flatMap(current -> inspectBody(exchange, chain, current));
        })));
    }

    private Mono<Void> inspectBody(ServerWebExchange exchange, WebFilterChain chain,
                                   Attachment current) {
        return AttachmentMutation.readBody(exchange).flatMap(bytes ->
            AttachmentMutation.changesFile(current, bytes, exchange.getRequest().getHeaders().getContentType())
                .flatMap(changesFile -> changesFile ? forbidden(exchange)
                    : chain.filter(AttachmentMutation.replay(exchange, bytes))));
    }

    private Mono<Boolean> referenced(String name) {
        return Mono.zip(
                hasReferences(CardDesign.class, "imageAttachmentNames", name),
                hasReferences(Card.class, "imageAttachmentName", name),
                hasReferences(EqslTemplate.class, "imageAttachmentNames", name),
                hasReferences(EqslCard.class, "imageAttachmentNames", name),
                hasReferences(EqslSendTask.class, "imageAttachmentNames", name),
                hasReferences(EqslSendAttempt.class, "imageAttachmentNames", name),
                client.fetch(Attachment.class, name).map(EqslImages::marked).defaultIfEmpty(false))
            .map(results -> results.getT1() || results.getT2() || results.getT3() || results.getT4()
                || results.getT5() || results.getT6() || results.getT7());
    }

    private <T extends Extension> Mono<Boolean> hasReferences(Class<T> type, String index, String name) {
        var options = ListOptions.builder().andQuery(equal(index, name)).build();
        return client.listBy(type, options, PageRequestImpl.of(1, 1))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "图片引用查询未返回结果，无法核对文件保护范围")))
            .map(result -> {
                if (result.getTotal() < 0) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "图片引用查询返回无效计数，无法核对文件保护范围");
                }
                return result.getTotal() > 0;
            });
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] message = "{\"status\":403,\"message\":\"该图片曾被卡款、卡片、电子卡模板或发卡任务引用，不能删除或修改文件信息\"}"
            .getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(message)));
    }
}
