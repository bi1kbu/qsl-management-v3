package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.TableOrder;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Original source inspection is explicit and restricted to a completed migration's administrator. */
@Component
public class V2MigrationArchive {
    private static final int PAGE_SIZE = 20;
    private final ReactiveExtensionClient client;
    private final V2MigrationSources sources;
    private final AuditWriter audit;

    public V2MigrationArchive(ReactiveExtensionClient client, AuditWriter audit) {
        this.client = client;
        this.sources = new V2MigrationSources(client);
        this.audit = audit;
    }

    public record Row(int ordinal, String kind, String name) { }
    public record Page(int page, int total, List<String> kinds, List<Row> items) { }
    public record Original(int ordinal, String kind, String name, String originalJson) {
        @Override public String toString() { return "Original[private migration source]"; }
    }

    public Mono<Page> list(Actor actor, String id, int page, String kind) {
        return list(actor, id, page, kind, "ASC");
    }

    public Mono<Page> list(Actor actor, String id, int page, String kind, String order) {
        boolean ascending = TableOrder.direction(order == null ? "ASC" : order).isAscending();
        return completed(actor, id).flatMap(job -> sources.read(job.getSource())).map(snapshot -> {
            if (page < 1) { throw badRequest("页码须大于零"); }
            var entries = snapshot.sources();
            var kinds = entries.stream().map(value -> value.identity().kind()).distinct().sorted().toList();
            if (kind != null && !kind.isBlank() && !kinds.contains(kind)) { throw badRequest("资料类型不存在"); }
            var rows = IntStream.range(0, entries.size())
                .map(index -> ascending ? index : entries.size() - index - 1)
                .filter(index -> kind == null || kind.isBlank()
                    || kind.equals(entries.get(index).identity().kind()))
                .mapToObj(index -> new Row(index, entries.get(index).identity().kind(), entries.get(index).identity().name()))
                .toList();
            return new Page(page, rows.size(), kinds,
                rows.stream().skip((long) (page - 1) * PAGE_SIZE).limit(PAGE_SIZE).toList());
        });
    }

    public Mono<Original> read(Actor actor, String id, int ordinal) {
        return completed(actor, id).flatMap(job -> sources.read(job.getSource()).flatMap(snapshot -> {
            if (ordinal < 0 || ordinal >= snapshot.sources().size()) { throw badRequest("原资料编号无效"); }
            var entry = snapshot.sources().get(ordinal);
            var result = new Original(ordinal, entry.identity().kind(), entry.identity().name(), entry.originalJson());
            var event = new AuditEvent(UUID.randomUUID().toString(), Instant.now(), actor.username(),
                job.getTargets().callsignId(), "V2MigrationJob", id, "READ_SOURCE",
                List.of(new AuditEvent.Change("sourceOrdinal", null, Integer.toString(ordinal)),
                    new AuditEvent.Change("sourceKind", null, entry.identity().kind())));
            return audit.append(event).thenReturn(result);
        }));
    }

    private Mono<V2MigrationJob> completed(Actor actor, String id) {
        return Mono.defer(() -> {
            if (actor == null || !actor.superuser()) {
                return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超级管理员可查看迁移原资料"));
            }
            return client.fetch(V2MigrationJob.class, id)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "迁移任务不存在")))
                .map(job -> {
                    if (job.getState() != V2MigrationJob.State.COMPLETED || job.getSource() == null
                        || job.getTargets() == null || !id.equals(job.getSource().taskId())) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "迁移完成后可查阅原资料");
                    }
                    return job;
                });
        });
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
