package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;

class V2MigrationArchiveTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final V2MigrationArchive archive = new V2MigrationArchive(client, audit);
    private final Actor admin = new Actor("admin", true, true, true);

    @Test void ordinaryOperatorsCannotReadEvenCompletedOriginals() {
        var operator = new Actor("operator", false, false, true);
        assertThatThrownBy(() -> archive.list(operator, "job", 1, null).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> archive.read(operator, "job", 0).block()).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(client, audit);
    }

    @Test void incompleteJobsCannotReadOriginalsOrCreateBusinessAudit() {
        var job = new V2MigrationJob();
        job.setState(V2MigrationJob.State.READY);
        when(client.fetch(V2MigrationJob.class, "job")).thenReturn(Mono.just(job));
        assertThatThrownBy(() -> archive.read(admin, "job", 0).block()).hasMessageContaining("迁移完成后");
        verifyNoInteractions(audit);
    }

    @Test void summariesOmitPrivateTextAndExplicitReadRequiresSuccessfulAudit() {
        var raw = new Unstructured(Map.of("apiVersion", V2SourceCatalog.GROUP + "/v1alpha1", "kind", "StationCard",
            "metadata", Map.of("name", "design"), "spec", Map.of("privateNote", "原始资料")));
        var snapshot = V2SourceSnapshot.capture(List.of(raw));
        var source = new V2MigrationSourceRecord();
        source.setMetadata(RequestIdentity.metadata("v2-source-" + RequestIdentity.digest("v2-migration-source", "job") + "-0000000000"));
        source.getMetadata().setAnnotations(Map.of(V2MigrationSources.SNAPSHOT_HASH, snapshot.sha256(), V2MigrationSources.SNAPSHOT_COUNT, "1"));
        source.setSpec(new V2MigrationSourceRecord.Spec("job", 0, snapshot.sources().getFirst()));
        var job = new V2MigrationJob();
        job.setState(V2MigrationJob.State.COMPLETED);
        job.setSource(new V2MigrationSources.Descriptor("job", 1, snapshot.sha256()));
        job.setTargets(new V2MigrationWriter.Descriptor("job", "instance", 0, "a".repeat(64)));
        when(client.fetch(V2MigrationJob.class, "job")).thenReturn(Mono.just(job));
        when(client.listAll(any(), any(), any())).thenReturn(Flux.just(source));
        var summary = archive.list(admin, "job", 1, null).block();
        assertThat(summary.items()).containsExactly(new V2MigrationArchive.Row(0, "StationCard", "design"));
        verifyNoInteractions(audit);
        when(audit.append(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计未完成")));
        assertThatThrownBy(() -> archive.read(admin, "job", 0).block()).hasMessageContaining("审计未完成");
        when(audit.append(any())).thenReturn(Mono.empty());
        var original = archive.read(admin, "job", 0).block();
        assertThat(original.originalJson()).isEqualTo(snapshot.sources().getFirst().originalJson());
        assertThat(original.toString()).doesNotContain("原始资料");
        assertThatThrownBy(() -> archive.read(admin, "job", 1).block()).hasMessageContaining("编号无效");
    }
}
