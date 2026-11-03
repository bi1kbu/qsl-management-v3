package com.bi1kbu.qsl.importlog;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.backup.BackupMaintenanceFilter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.security.AuthenticationSecurityWebFilter;

/** Runs inside Halo's authenticated security chain, before native attachment authorization. */
@Component
public class ImportOriginalGuard implements AuthenticationSecurityWebFilter {
    private static final String PATH = "/apis/storage.halo.run/v1alpha1/attachments/";
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final QslMaintenance maintenance;
    public ImportOriginalGuard(ReactiveExtensionClient client, AccessControl access, QslMaintenance maintenance) {
        this.client = client; this.access = access; this.maintenance = maintenance;
    }
    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (!(HttpMethod.DELETE.equals(method) || HttpMethod.PUT.equals(method) || HttpMethod.PATCH.equals(method))
            || !path.startsWith(PATH) || path.substring(PATH.length()).contains("/")) {
            return chain.filter(exchange);
        }
        String name = path.substring(PATH.length());
        return client.listBy(ImportBatch.class, ListOptions.builder().andQuery(equal("attachmentName", name)).build(),
            PageRequestImpl.of(1, 1))
            .flatMap(result -> result.getTotal() > 0 ? Mono.just(true) : client.fetch(Attachment.class, name).map(attachment -> {
                var annotations = attachment.getMetadata().getAnnotations();
                return annotations != null && ImportOriginals.SOURCE_ATTACHMENT_MARKER.equals(
                    annotations.get(ImportOriginals.SOURCE_ATTACHMENT_ANNOTATION));
            }).defaultIfEmpty(false)).flatMap(protectedSource -> {
                if (!protectedSource) { return chain.filter(exchange); }
                return BackupMaintenanceFilter.withLease(maintenance, exchange, () -> access.currentActor().flatMap(actor -> {
                    if (actor.superuser()) { return chain.filter(exchange); }
                    var response = exchange.getResponse(); response.setStatusCode(HttpStatus.FORBIDDEN);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    byte[] message = "{\"status\":403,\"message\":\"导入原件仅允许超级管理员修改或删除，批次将保留原件缺失提示\"}"
                        .getBytes(StandardCharsets.UTF_8);
                    return response.writeWith(Mono.just(response.bufferFactory().wrap(message)));
                }));
            });
    }
}
