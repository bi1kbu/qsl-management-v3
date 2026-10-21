package com.bi1kbu.qsl.audit;

import static run.halo.app.extension.index.query.Queries.between;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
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

    private Mono<RangePage> readRange(AuditQuery query, String scope) {
        var options = ListOptions.builder().andQuery(between("spec.date", query.from().toString(), true,
            query.to().toString(), true)).build();
        return Mono.defer(() -> {
            var result = new RangeResult(query);
            // Halo listAll batches complete documents. Resolve only indexed names, then load one day at a time.
            return client.listAllNames(DailyAudit.class, options, Sort.by(Sort.Order.desc("spec.date"),
                    Sort.Order.desc("metadata.name")))
                .concatMap(name -> client.get(DailyAudit.class, name), 1)
                .doOnNext(day -> day.getSpec().entries().stream()
                    .filter(event -> query.matches(event, scope))
                    .sorted(Comparator.comparing(AuditEvent::occurredAt).thenComparing(AuditEvent::id).reversed())
                    .forEach(result::accept))
                .then(Mono.fromSupplier(result::page));
        });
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
        return client.fetch(DailyAudit.class, AuditWriter.dayName(date))
            .map(day -> day.getSpec().entries())
            .defaultIfEmpty(List.of())
            .map(entries -> {
                var scoped = entries.stream()
                    .filter(event -> callsignId == null || callsignId.equals(event.callsignId()))
                    .filter(event -> objectId == null || objectId.equals(event.objectId()))
                    .sorted(Comparator.comparing(AuditEvent::occurredAt).thenComparing(AuditEvent::id))
                    .toList();
                // Filter before pagination and totals: a shared daily document is not an access scope.
                int from = (int) Math.min((long) (page - 1) * size, scoped.size());
                int to = (int) Math.min((long) from + size, scoped.size());
                return new Page(date, AuditWriter.ZONE.getId(), scoped.subList(from, to), page, size, scoped.size());
            });
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看此范围的审计");
    }

    public record Page(LocalDate date, String zone, List<AuditEvent> items, int page, int size,
                       long total) {
    }

    public record RangePage(LocalDate from, LocalDate to, String zone, List<AuditEvent> items,
                            int page, int size, long total) {
    }
}
