package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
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
        return callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> read(date, callsignId, objectId, page, size)));
    }

    public Mono<Page> forSite(Actor actor, String date, String objectId, int page, int size) {
        return actor.superuser() ? Mono.defer(() -> read(date, null, objectId, page, size))
            : Mono.error(forbidden());
    }

    private Mono<Page> read(String dateText, String callsignId, String objectId, int page, int size) {
        LocalDate date = parseDate(dateText);
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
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

    private static LocalDate parseDate(String text) {
        try {
            if (text == null || !text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw InputText.invalid("日期须为 YYYY-MM-DD");
            }
            return LocalDate.parse(text);
        } catch (DateTimeParseException error) {
            throw InputText.invalid("日期无效");
        }
    }

    private static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看此范围的审计");
    }

    public record Page(LocalDate date, String zone, List<AuditEvent> items, int page, int size,
                       long total) {
    }
}
