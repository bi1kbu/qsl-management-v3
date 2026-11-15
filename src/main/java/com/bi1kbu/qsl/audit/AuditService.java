package com.bi1kbu.qsl.audit;

import static run.halo.app.extension.index.query.Queries.between;
import static run.halo.app.extension.index.query.QueryFactory.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.LocalDate;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import run.halo.app.infra.utils.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class AuditService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;

    public AuditService(ReactiveExtensionClient client, CallsignService callsigns) {
        this.client = client;
        this.callsigns = callsigns;
    }

    public Mono<Page> forInstance(Actor actor, String callsignId, String date, String objectId,
                                  int page, int size) {
        if (!actor.superuser() && !actor.callsignAdmin()) {
            return Mono.error(forbidden());
        }
        return callsigns.requireAuditAccess(actor, callsignId)
            .then(Mono.defer(() -> read(date, callsignId, objectId, page, size)));
    }

    public Mono<Page> forSite(Actor actor, String date, String objectId, int page, int size) {
        return actor.superuser() ? Mono.defer(() -> read(date, null, objectId, page, size))
            : Mono.error(forbidden());
    }

    public Mono<RangePage> forInstance(Actor actor, String callsignId, AuditQuery query) {
        if (!actor.superuser() && !actor.callsignAdmin()) {
            return Mono.error(forbidden());
        }
        return callsigns.requireAuditAccess(actor, callsignId).then(Mono.defer(() -> {
            if (query.callsignId() != null) {
                return Mono.error(InputText.invalid("实例审计不接受额外的实例筛选"));
            }
            return readRange(query, callsignId);
        }));
    }

    public Mono<RangePage> forSite(Actor actor, AuditQuery query) {
        return actor.superuser() ? Mono.defer(() -> readRange(query, query.callsignId()))
            : Mono.error(forbidden());
    }

    public Mono<SummaryPage> summaries(Actor actor, String callsignId, AuditViewQuery request) {
        var query = request.filters();
        Mono<Void> permission;
        String scope;
        if (callsignId == null) {
            permission = actor.superuser() ? Mono.empty() : Mono.error(forbidden());
            scope = query.callsignId();
        } else {
            permission = (!actor.superuser() && !actor.callsignAdmin()) ? Mono.error(forbidden())
                : callsigns.requireAuditAccess(actor, callsignId).then(Mono.defer(() -> query.callsignId() == null
                    ? Mono.empty() : Mono.error(InputText.invalid("实例审计不接受额外的实例筛选"))));
            scope = callsignId;
        }
        return permission.then(Mono.defer(() -> {
            var result = new SummaryResult(request, scope);
            boolean ascending = request.order() == AuditViewQuery.Order.ASC;
            return readDays(query, ascending).doOnNext(day -> {
                int size = day.getSpec().entries().size();
                for (int step = 0; step < size; step++) {
                    result.accept(day, ascending ? step : size - step - 1);
                }
            }).then(Mono.fromSupplier(result::page));
        }));
    }

    private static final class SummaryResult {
        private static final int MAX_LOCAL_ITEMS = 2000;
        private static final int MAX_LOCAL_BYTES = 1024 * 1024;
        private final AuditViewQuery request;
        private final AuditQuery base;
        private final String scope;
        private final long offset;
        private final List<AuditEntrySummary> pageItems = new ArrayList<>();
        private List<AuditEntrySummary> localItems = new ArrayList<>();
        private int localBytes = 2; // The JSON array brackets; the response envelope is separate.
        private long total;

        private SummaryResult(AuditViewQuery request, String scope) {
            this.request = request;
            this.base = request.scope();
            this.scope = scope;
            this.offset = (long) (request.filters().page() - 1) * request.filters().size();
        }

        private void accept(DailyAudit day, int index) {
            var event = day.getSpec().entries().get(index);
            if (!base.matches(event, scope)) { return; }
            boolean matches = request.filters().matches(event, scope);
            boolean onPage = matches && total >= offset && pageItems.size() < request.filters().size();
            AuditEntrySummary item = localItems != null || onPage ? AuditEntrySummary.from(day, index) : null;
            if (localItems != null) {
                int bytes = JsonUtils.objectToJson(item).getBytes(StandardCharsets.UTF_8).length
                    + (localItems.isEmpty() ? 0 : 1);
                if (localItems.size() == MAX_LOCAL_ITEMS || localBytes + bytes > MAX_LOCAL_BYTES) {
                    localItems = null; // Never expose a truncated collection as a complete range.
                } else {
                    localItems.add(item);
                    localBytes += bytes;
                }
            }
            if (onPage) { pageItems.add(item); }
            if (matches) { total = Math.incrementExact(total); }
        }

        private SummaryPage page() {
            var query = request.filters();
            Instant loadedAt = Instant.now();
            if (localItems != null) {
                var complete = new SummaryPage(query.from(), query.to(), AuditWriter.ZONE.getId(),
                    List.copyOf(localItems), query.page(), query.size(), total, loadedAt, true, request.order());
                // Include metadata in the transfer limit, not just the collected array.
                if (JsonUtils.objectToJson(complete).getBytes(StandardCharsets.UTF_8).length <= MAX_LOCAL_BYTES) {
                    return complete;
                }
            }
            return new SummaryPage(query.from(), query.to(), AuditWriter.ZONE.getId(),
                List.copyOf(pageItems), query.page(), query.size(), total, loadedAt, false, request.order());
        }
    }

    public Mono<AuditEvent> detail(Actor actor, String callsignId, String shardName, int entryIndex, String eventId) {
        Mono<Void> permission = callsignId == null
            ? (actor.superuser() ? Mono.empty() : Mono.error(forbidden()))
            : ((!actor.superuser() && !actor.callsignAdmin()) ? Mono.error(forbidden())
                : callsigns.requireAuditAccess(actor, callsignId).then());
        return permission.then(Mono.defer(() -> {
            String shard = InputText.required(shardName, "审计分片", 253);
            String id = InputText.required(eventId, "审计事件编号", 2048);
            if (entryIndex < 0) { return Mono.error(InputText.invalid("须提供有效的审计条目位置")); }
            return client.fetch(DailyAudit.class, shard)
                .filter(day -> day.getMetadata().getDeletionTimestamp() == null)
                .filter(day -> entryIndex < day.getSpec().entries().size())
                .map(day -> day.getSpec().entries().get(entryIndex))
                .filter(event -> id.equals(event.id())
                    && (callsignId == null || callsignId.equals(event.callsignId())))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "此审计详情已不在当前可读范围，可能已按保留策略清理，请刷新列表")));
        }));
    }

    private Mono<RangePage> readRange(AuditQuery query, String scope) {
        return Mono.defer(() -> {
            var result = new RangeResult(query);
            return readDays(query, false)
                .doOnNext(day -> day.getSpec().entries().reversed().stream()
                    .filter(event -> query.matches(event, scope))
                    .forEach(result::accept))
                .then(Mono.fromSupplier(result::page));
        });
    }

    private Flux<DailyAudit> readDays(AuditQuery query, boolean ascending) {
        // Scalar occurrence bounds locate shards even when an old operation was appended later.
        var options = ListOptions.builder()
            .andQuery(between("occurrenceFrom", "0000-01-01", true, query.to().toString(), true))
            .andQuery(between("occurrenceTo", query.from().toString(), true, "9999-12-31", true)).build();
        var direction = ascending ? Sort.Direction.ASC : Sort.Direction.DESC;
        return client.listAllNames(DailyAudit.class, options, Sort.by(direction, "spec.date", "metadata.name"))
            .buffer(16)
            .concatMap(names -> {
                var batch = ListOptions.builder().andQuery(in("metadata.name", names)).build();
                // An IN query need not retain input order. Keep the indexed append order explicitly.
                return client.listAll(DailyAudit.class, batch, Sort.unsorted())
                    .collectMap(day -> day.getMetadata().getName())
                    .flatMapMany(found -> Flux.fromIterable(names).filter(found::containsKey).map(found::get));
            }, 1)
            .filter(day -> day.getMetadata().getDeletionTimestamp() == null);
    }

    private static final class RangeResult {
        private final AuditQuery query;
        private final long offset;
        private final List<AuditEvent> items = new ArrayList<>();
        private long total;

        private RangeResult(AuditQuery query) {
            this.query = query;
            offset = (long) (query.page() - 1) * query.size();
        }

        private void accept(AuditEvent event) {
            if (total >= offset && items.size() < query.size()) {
                items.add(event);
            }
            total = Math.incrementExact(total);
        }

        private RangePage page() {
            return new RangePage(query.from(), query.to(), AuditWriter.ZONE.getId(), List.copyOf(items),
                query.page(), query.size(), total);
        }
    }

    private Mono<Page> read(String dateText, String callsignId, String objectId, int page, int size) {
        LocalDate date = AuditQuery.date(dateText);
        AuditQuery.validatePage(page, size);
        var query = new AuditQuery(date, date, null, null, null, null, objectId, page, size, null);
        return readRange(query, callsignId).map(result -> new Page(date, result.zone(), result.items(),
            result.page(), result.size(), result.total()));
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看此范围的审计");
    }

    public record SummaryPage(LocalDate from, LocalDate to, String zone, List<AuditEntrySummary> items,
                              int page, int size, long total, Instant loadedAt, boolean complete, AuditViewQuery.Order order) { }

    public record Page(LocalDate date, String zone, List<AuditEvent> items, int page, int size,
                       long total) {
    }

    public record RangePage(LocalDate from, LocalDate to, String zone, List<AuditEvent> items,
                            int page, int size, long total) {
    }
}
