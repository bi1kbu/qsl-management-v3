package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.security.AccessControl;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class ImportOriginalGuardTest {
    private static final String PATH = "/apis/storage.halo.run/v1alpha1/attachments/source";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ImportOriginalGuard guard = new ImportOriginalGuard(client, access, maintenance);
    private Attachment attachment;

    @BeforeEach
    void fixture() {
        when(client.listBy(eq(ImportBatch.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 0, List.of())));
        attachment = new Attachment();
        attachment.setMetadata(RequestIdentity.metadata("source"));
        attachment.getMetadata().setAnnotations(Map.of(ImportOriginals.SOURCE_ATTACHMENT_ANNOTATION,
            ImportOriginals.SOURCE_ATTACHMENT_MARKER));
        when(client.fetch(Attachment.class, "source")).thenReturn(Mono.just(attachment));
        when(access.currentActor()).thenReturn(Mono.just(new AccessControl.Actor("admin", true, true, true)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PUT", "PATCH", "DELETE"})
    void maintenanceBlocksEvenSuperuserWritesToSourceAttachments(String method) {
        maintenance.begin("backup").block();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.valueOf(method), PATH));
        var called = new AtomicBoolean();

        guard.filter(exchange, next -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
    }

    @Test
    void unrelatedNativeAttachmentWritesKeepWorkingDuringMaintenance() {
        attachment.getMetadata().setAnnotations(Map.of());
        maintenance.begin("backup").block();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.delete(PATH));
        var called = new AtomicBoolean();

        guard.filter(exchange, next -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isTrue();
    }

    @Test
    void backupWaitsForAnAlreadyAdmittedNativeSourceMutation() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.delete(PATH));
        var mutation = Sinks.<Void>one();
        var request = guard.filter(exchange, next -> mutation.asMono()).toFuture();

        var drain = maintenance.begin("backup").toFuture();

        assertThat(drain).isNotDone();
        mutation.tryEmitEmpty();
        assertThat(request).isCompleted();
        assertThat(drain).isCompleted();
    }
}
